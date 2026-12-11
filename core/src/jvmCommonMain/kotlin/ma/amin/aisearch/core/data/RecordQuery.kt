package ma.amin.aisearch.core.data

import ma.amin.aisearch.core.db.Db

/**
 * Which column a condition, a sort or a group looks at. Columns are matched across files by their recognised [field]
 * ("N° Compteur" and "رقم العداد" are both the meter column) or by their folded header text [nameKey]. Both null = any column.
 */
data class ColumnRef(val field: MeterField? = null, val nameKey: String? = null, val label: String = "") {
  val isAny: Boolean
    get() = this.field == null && nameKey.isNullOrEmpty()

  /** The same column whatever label it was named with. */
  override fun equals(other: Any?): Boolean =
    other is ColumnRef && other.field == field && (field != null || other.nameKey.orEmpty() == nameKey.orEmpty())

  override fun hashCode(): Int = field?.hashCode() ?: nameKey.orEmpty().hashCode()

  companion object {
    val ANY = ColumnRef()
    fun of(field: MeterField) = ColumnRef(field = field)
    fun named(name: String) = ColumnRef(nameKey = MeterText.key(name), label = name)
  }
}

enum class CondOp {
  EQUALS, NOT_EQUALS, CONTAINS, NOT_CONTAINS, STARTS_WITH, ENDS_WITH,
  GREATER, GREATER_OR_EQUAL, LESS, LESS_OR_EQUAL, BETWEEN,
  EMPTY, NOT_EMPTY,
  /** Any of [Condition.values] (equal, after folding). */
  ANY_OF,
  /** Contains any of [Condition.values] (each one's words). */
  CONTAINS_ANY,
}

data class Condition(
  val column: ColumnRef,
  val op: CondOp,
  val value: String = "",
  val value2: String = "",
  val values: List<String> = emptyList(),
)

data class SortSpec(val column: ColumnRef, val descending: Boolean = false)

data class RecordFilter(val conditions: List<Condition> = emptyList(), val importIds: Set<Long> = emptySet())

data class RecordPage(val rows: List<MeterRowRecord>, val total: Int, val offset: Int)

/** One column as the person sees it: the same header (or field) across files counts once. */
data class ColumnInfo(
  val name: String,
  val nameKey: String,
  val field: MeterField?,
  /** Share of sampled values that are numbers (0..1). */
  val numericShare: Double = 0.0,
) {
  val ref: ColumnRef
    get() = if (this.field != null) ColumnRef(field = this.field, label = name) else ColumnRef(nameKey = nameKey, label = name)
}

data class GroupCount(val value: String, val count: Int)

data class GroupReport(val column: ColumnRef, val groups: List<GroupCount>, val totalGroups: Int, val totalRows: Int)

enum class AggregateFn { SUM, AVG, MIN, MAX }

data class AggregateResult(val fn: AggregateFn, val column: ColumnRef, val value: Double?, val counted: Int)

/**
 * Structured queries over imported records: any number of conditions (AND), sorting by any column, counting, grouping,
 * numeric aggregates and duplicates by any column. Works on every imported file at once or on chosen ones, whatever their
 * columns are called. Header and title rows are never results.
 */
class RecordQueryEngine(private val db: Db, private val store: MeterWorkbookStore) {
  companion object {
    private const val MAX_KEY = "􏿿"
    private const val NUMERIC_VALUE = "(c.value GLOB '*[0-9]*' AND c.value NOT GLOB '*[A-Za-z]*' AND c.value NOT GLOB '*[ء-ي]*')"
    private const val NUMBER_OF_C =
      "CAST(REPLACE(REPLACE(REPLACE(c.value, ' ', ''), char(160), ''), ',', '.') AS REAL)"
  }

  /** Columns of the chosen files (all when empty), each once, in the order they first appear. */
  fun columns(importIds: Set<Long> = emptySet()): List<ColumnInfo> {
    store.ensureSchema()
    val args = ArrayList<Any?>()
    val sql = StringBuilder(
      """
      SELECT k.name, k.name_key, k.field, MIN(s.import_id * 1000000 + s.ordinal * 10000 + k.column_index) AS first
      FROM meter_columns k JOIN meter_sheets s ON s.id = k.sheet_id
      WHERE k.name_key <> ''
      """.trimIndent(),
    )
    if (importIds.isNotEmpty()) {
      sql.append(" AND s.import_id IN (").append(importIds.joinToString(",") { "?" }).append(")")
      args.addAll(importIds)
    }
    sql.append(" GROUP BY COALESCE(k.field, 'col:' || k.name_key) ORDER BY first")
    val out = ArrayList<ColumnInfo>()
    db.query(sql.toString(), *args.toTypedArray()) {
      val field = if (it.isNull(2)) null else MeterField.fromKey(it.getText(2))
      out += ColumnInfo(it.getText(0), it.getText(1), field)
    }
    return out.map { it.copy(numericShare = numericShare(it.ref, importIds)) }
  }

  /** Rows matching [filter], in [sort] order (file order when none), [limit] of them from [offset], with the total. */
  fun page(filter: RecordFilter, sort: List<SortSpec> = emptyList(), offset: Int = 0, limit: Int = 100): RecordPage {
    store.ensureSchema()
    val total = count(filter)
    val ids = ids(filter, sort, offset, limit.coerceIn(1, 5000))
    return RecordPage(store.rows(ids), total, offset)
  }

  fun count(filter: RecordFilter): Int {
    store.ensureSchema()
    val (where, args) = where(filter)
    return db.long("SELECT COUNT(*) FROM meter_rows r JOIN meter_sheets s ON s.id = r.sheet_id WHERE $where", *args.toTypedArray())
      ?.toInt() ?: 0
  }

  /** Ids of matching rows, in order. [limit] < 0 means all of them (for exports). */
  fun ids(filter: RecordFilter, sort: List<SortSpec> = emptyList(), offset: Int = 0, limit: Int = -1): List<Long> {
    store.ensureSchema()
    val (where, whereArgs) = where(filter)
    val args = ArrayList(whereArgs)
    val order = StringBuilder()
    for (s in sort) {
      val numeric = numericShare(s.column, filter.importIds) >= 0.8
      // Each use of the value subquery binds its own column argument.
      val isNull = valueOf(s.column, args)
      val value = valueOf(s.column, args)
      if (numeric) {
        // Blank cells last whichever the direction.
        order.append("($isNull IS NULL), CAST(REPLACE(REPLACE(REPLACE($value, ' ', ''), char(160), ''), ',', '.') AS REAL)")
      } else {
        order.append("($isNull IS NULL), $value COLLATE NOCASE")
      }
      if (s.descending) order.append(" DESC")
      order.append(", ")
    }
    order.append("r.id")
    val sql = "SELECT r.id FROM meter_rows r JOIN meter_sheets s ON s.id = r.sheet_id WHERE $where ORDER BY $order LIMIT ? OFFSET ?"
    val out = ArrayList<Long>()
    args += limit.toLong()
    args += offset.coerceAtLeast(0).toLong()
    db.query(sql, *args.toTypedArray()) { out += it.getLong(0) }
    return out
  }

  /** How many matching rows have each value of [column] (most common first). */
  fun groups(column: ColumnRef, filter: RecordFilter = RecordFilter(), limit: Int = 200): GroupReport {
    store.ensureSchema()
    val (base, allArgs) = columnCells(column, filter)
    val totalGroups = db.long("SELECT COUNT(DISTINCT c.value_key) $base", *allArgs.toTypedArray())?.toInt() ?: 0
    val totalRows = db.long("SELECT COUNT(DISTINCT r.id) $base", *allArgs.toTypedArray())?.toInt() ?: 0
    val groups = ArrayList<GroupCount>()
    db.query(
      "SELECT MIN(c.value), COUNT(DISTINCT r.id) AS n $base GROUP BY c.value_key ORDER BY n DESC, MIN(c.value) LIMIT ?",
      *(allArgs + limit.coerceIn(1, 10_000)).toTypedArray(),
    ) { groups += GroupCount(it.getText(0), it.getLong(1).toInt()) }
    return GroupReport(column, groups, totalGroups, totalRows)
  }

  fun aggregate(fn: AggregateFn, column: ColumnRef, filter: RecordFilter = RecordFilter()): AggregateResult {
    store.ensureSchema()
    val (base, allArgs) = columnCells(column, filter)
    val sqlFn = when (fn) { AggregateFn.SUM -> "SUM"; AggregateFn.AVG -> "AVG"; AggregateFn.MIN -> "MIN"; AggregateFn.MAX -> "MAX" }
    var value: Double? = null
    var counted = 0
    db.query(
      """
      SELECT $sqlFn($NUMBER_OF_C), COUNT(*) $base AND $NUMERIC_VALUE
      """.trimIndent(),
      *allArgs.toTypedArray(),
    ) {
      value = if (it.isNull(0)) null else it.getDouble(0)
      counted = it.getLong(1).toInt()
    }
    return AggregateResult(fn, column, value, counted)
  }

  /** Values of [column] held by more than one matching row, with the rows (up to [maxRowsPerGroup]) of each. */
  fun duplicates(column: ColumnRef, filter: RecordFilter = RecordFilter(), maxGroups: Int = 100, maxRowsPerGroup: Int = 20): DuplicateResult {
    store.ensureSchema()
    val (cells, allArgs) = columnCells(column, filter)
    val base = "$cells GROUP BY c.value_key HAVING COUNT(DISTINCT r.id) > 1"
    val total = db.long("SELECT COUNT(*) FROM (SELECT c.value_key $base)", *allArgs.toTypedArray())?.toInt() ?: 0
    val totalRows = db.long("SELECT COALESCE(SUM(n), 0) FROM (SELECT COUNT(DISTINCT r.id) AS n $base)", *allArgs.toTypedArray())?.toInt() ?: 0
    val keys = ArrayList<Pair<String, Int>>()
    db.query("SELECT c.value_key, COUNT(DISTINCT r.id) AS n $base ORDER BY n DESC, c.value_key LIMIT ?", *(allArgs + maxGroups.coerceIn(1, 5000)).toTypedArray()) {
      keys += it.getText(0) to it.getLong(1).toInt()
    }
    val groups = keys.map { (key, n) ->
      val rowFilter = filter.copy(conditions = filter.conditions + Condition(column, CondOp.EQUALS, key))
      val records = store.rows(ids(rowFilter, limit = maxRowsPerGroup.coerceIn(2, 500)))
      val shown = records.firstNotNullOfOrNull { r -> valueIn(r, column) } ?: key
      DuplicateGroup(shown, n, records, conflictsIn(records, column))
    }
    return DuplicateResult(column, total, totalRows, groups)
  }

  /** The value of [column] in [record], if it has one. */
  fun valueIn(record: MeterRowRecord, column: ColumnRef): String? = record.cells.firstOrNull { cell ->
    cell.value.isNotBlank() && when {
      column.field != null -> cell.field == column.field
      !column.nameKey.isNullOrEmpty() -> MeterText.key(cell.columnName) == column.nameKey
      else -> true
    }
  }?.value

  // --- SQL building ---

  /**
   * `FROM ... WHERE ...` over the non-blank cells of [column] in the rows matching [filter]. Starts from the column (one entry
   * per sheet) and reaches each row's cell through its primary key, instead of scanning every cell of every row.
   */
  private fun columnCells(column: ColumnRef, filter: RecordFilter): Pair<String, List<Any?>> {
    val args = ArrayList<Any?>()
    val columnSql = columnSql(column, args, "k")
    val (where, whereArgs) = where(filter)
    args.addAll(whereArgs)
    val sql = if (columnSql != null) {
      "FROM meter_columns k CROSS JOIN meter_rows r ON r.sheet_id = k.sheet_id " +
        "CROSS JOIN meter_cells c ON c.row_id = r.id AND c.column_index = k.column_index " +
        "JOIN meter_sheets s ON s.id = r.sheet_id WHERE $columnSql AND $where AND c.value_key <> ''"
    } else {
      "FROM meter_rows r JOIN meter_sheets s ON s.id = r.sheet_id JOIN meter_cells c ON c.row_id = r.id " +
        "JOIN meter_columns k ON k.sheet_id = r.sheet_id AND k.column_index = c.column_index WHERE $where AND c.value_key <> ''"
    }
    return sql to args
  }

  private fun where(filter: RecordFilter): Pair<String, List<Any?>> {
    val args = ArrayList<Any?>()
    val sql = StringBuilder("r.kind = 0")
    if (filter.importIds.isNotEmpty()) {
      sql.append(" AND s.import_id IN (").append(filter.importIds.joinToString(",") { "?" }).append(")")
      args.addAll(filter.importIds)
    }
    // Indexed, selective conditions first: SQLite evaluates the AND terms in order for each candidate row.
    val ordered = filter.conditions.sortedBy { selectivityRank(it) }
    for (c in ordered) {
      val term = conditionSql(c, args) ?: continue
      sql.append(" AND ").append(term)
    }
    return sql.toString() to args
  }

  private fun selectivityRank(c: Condition): Int = when (c.op) {
    CondOp.EQUALS, CondOp.ANY_OF -> 0
    CondOp.STARTS_WITH -> 1
    CondOp.CONTAINS -> if (MeterText.key(c.value).any { it.isLetter() }) 2 else 4
    else -> 5
  }

  private fun conditionSql(c: Condition, args: MutableList<Any?>): String? {
    val key = MeterText.key(c.value)
    return when (c.op) {
      CondOp.EQUALS -> {
        if (key.isEmpty()) return null
        rowsWithCell(c.column, args) { a ->
          val variants = MeterText.numberVariants(key)
          a.addAll(variants)
          "c.value_key IN (" + variants.joinToString(",") { "?" } + ")"
        }
      }
      CondOp.ANY_OF -> {
        val keys = c.values.map(MeterText::key).filter { it.isNotEmpty() }.flatMap { MeterText.numberVariants(it) }.distinct()
        if (keys.isEmpty()) return null
        rowsWithCell(c.column, args) { a ->
          a.addAll(keys)
          "c.value_key IN (" + keys.joinToString(",") { "?" } + ")"
        }
      }
      CondOp.NOT_EQUALS -> {
        if (key.isEmpty()) return null
        "NOT " + rowsWithCell(c.column, args) { a ->
          val variants = MeterText.numberVariants(key)
          a.addAll(variants)
          "c.value_key IN (" + variants.joinToString(",") { "?" } + ")"
        }
      }
      CondOp.STARTS_WITH -> {
        if (key.isEmpty()) return null
        rowsWithCell(c.column, args) { a ->
          a += key
          a += key + MAX_KEY
          "c.value_key >= ? AND c.value_key < ?"
        }
      }
      CondOp.ENDS_WITH -> {
        if (key.isEmpty()) return null
        existsCell(c.column, args) { a -> a += "%$key"; "c.value_key LIKE ?" }
      }
      CondOp.CONTAINS -> containsSql(c.column, c.value, args) ?: return null
      CondOp.CONTAINS_ANY -> {
        val parts = c.values.mapNotNull { v -> containsSql(c.column, v, args) }
        if (parts.isEmpty()) return null
        "(" + parts.joinToString(" OR ") + ")"
      }
      CondOp.NOT_CONTAINS -> "NOT " + (containsSql(c.column, c.value, args) ?: return null)
      CondOp.GREATER, CondOp.GREATER_OR_EQUAL, CondOp.LESS, CondOp.LESS_OR_EQUAL -> {
        val n = MeterText.number(c.value) ?: return null
        val op = when (c.op) { CondOp.GREATER -> ">"; CondOp.GREATER_OR_EQUAL -> ">="; CondOp.LESS -> "<"; else -> "<=" }
        existsCell(c.column, args) { a -> a += n; "$NUMERIC_VALUE AND $NUMBER_OF_C $op ?" }
      }
      CondOp.BETWEEN -> {
        val lo = MeterText.number(c.value) ?: return null
        val hi = MeterText.number(c.value2) ?: return null
        existsCell(c.column, args) { a -> a += minOf(lo, hi); a += maxOf(lo, hi); "$NUMERIC_VALUE AND $NUMBER_OF_C BETWEEN ? AND ?" }
      }
      CondOp.NOT_EMPTY -> existsCell(c.column, args) { "c.value_key <> ''" }
      CondOp.EMPTY -> "NOT " + existsCell(c.column, args) { "c.value_key <> ''" }
    }
  }

  /** Words (letters) use the word index; numbers and fragments scan the folded values. Every word must be present. */
  private fun containsSql(column: ColumnRef, text: String, args: MutableList<Any?>): String? {
    val words = MeterText.tokens(text)
    if (words.isEmpty()) return null
    val letters = words.filter { w -> w.any { it.isLetter() } }
    val parts = ArrayList<String>()
    if (letters.isNotEmpty()) {
      parts += "r.id IN (SELECT rowid FROM meter_rows_fts WHERE meter_rows_fts MATCH ?)"
      args += letters.joinToString(" ") { "\"" + it.replace("\"", "") + "\"*" }
    }
    if (!column.isAny || letters.size != words.size) {
      // The chosen column (or, for numbers, some column) must hold each word itself.
      for (w in words) {
        parts += existsCell(column, args) { a -> a += "%" + MeterText.key(w) + "%"; "c.value_key LIKE ?" }
      }
    }
    return "(" + parts.joinToString(" AND ") + ")"
  }

  /** `r.id IN (rows having a cell in [column] that satisfies the predicate)`: good when the predicate uses the value index. */
  private fun rowsWithCell(column: ColumnRef, args: MutableList<Any?>, predicate: (MutableList<Any?>) -> String): String {
    val local = ArrayList<Any?>()
    val p = predicate(local)
    val columnArgs = ArrayList<Any?>()
    val columnSql = columnSql(column, columnArgs, "k2")
    val sql = if (columnSql == null) {
      "r.id IN (SELECT c.row_id FROM meter_cells c WHERE $p)"
    } else {
      "r.id IN (SELECT c.row_id FROM meter_cells c JOIN meter_rows r2 ON r2.id = c.row_id " +
        "JOIN meter_columns k2 ON k2.sheet_id = r2.sheet_id AND k2.column_index = c.column_index WHERE $p AND $columnSql)"
    }
    args.addAll(local)
    args.addAll(columnArgs)
    return sql
  }

  /** `EXISTS (a cell of this row in [column] that satisfies the predicate)`: checked row by row. */
  private fun existsCell(column: ColumnRef, args: MutableList<Any?>, predicate: (MutableList<Any?>) -> String): String {
    val columnArgs = ArrayList<Any?>()
    val columnSql = columnSql(column, columnArgs, "k2")
    val local = ArrayList<Any?>()
    val p = predicate(local)
    args.addAll(columnArgs)
    args.addAll(local)
    return if (columnSql == null) {
      "EXISTS (SELECT 1 FROM meter_cells c WHERE c.row_id = r.id AND $p)"
    } else {
      "EXISTS (SELECT 1 FROM meter_cells c JOIN meter_columns k2 ON k2.sheet_id = r.sheet_id AND k2.column_index = c.column_index " +
        "WHERE c.row_id = r.id AND $columnSql AND $p)"
    }
  }

  /** The SQL for "this row's value in [column]" (first non-blank), for sorting. */
  private fun valueOf(column: ColumnRef, args: MutableList<Any?>): String {
    val columnArgs = ArrayList<Any?>()
    val columnSql = columnSql(column, columnArgs, "k3") ?: "1"
    args.addAll(columnArgs)
    return "(SELECT c3.value FROM meter_cells c3 JOIN meter_columns k3 ON k3.sheet_id = r.sheet_id AND k3.column_index = c3.column_index " +
      "WHERE c3.row_id = r.id AND $columnSql AND c3.value_key <> '' ORDER BY c3.column_index LIMIT 1)"
  }

  private fun columnSql(column: ColumnRef, args: MutableList<Any?>, alias: String): String? = when {
    column.field != null -> { args += column.field.key; "$alias.field = ?" }
    !column.nameKey.isNullOrEmpty() -> { args += column.nameKey; "$alias.name_key = ?" }
    else -> null
  }

  private fun numericShare(column: ColumnRef, importIds: Set<Long>): Double {
    if (column.isAny) return 0.0
    val args = ArrayList<Any?>()
    val columnSql = columnSql(column, args, "k") ?: return 0.0
    val sql = StringBuilder(
      "SELECT c.value FROM meter_columns k JOIN meter_sheets s ON s.id = k.sheet_id " +
        "JOIN meter_rows r ON r.sheet_id = k.sheet_id AND r.kind = 0 " +
        "JOIN meter_cells c ON c.row_id = r.id AND c.column_index = k.column_index WHERE $columnSql",
    )
    if (importIds.isNotEmpty()) {
      sql.append(" AND s.import_id IN (").append(importIds.joinToString(",") { "?" }).append(")")
      args.addAll(importIds)
    }
    sql.append(" LIMIT 200")
    var n = 0
    var numeric = 0
    db.query(sql.toString(), *args.toTypedArray()) {
      n++
      if (MeterText.number(it.getText(0)) != null) numeric++
    }
    return if (n == 0) 0.0 else numeric.toDouble() / n
  }

  private fun conflictsIn(records: List<MeterRowRecord>, except: ColumnRef): List<String> {
    if (records.size < 2) return emptyList()
    val byColumn = LinkedHashMap<String, Pair<String, MutableSet<String>>>()
    for (r in records) for (cell in r.cells) {
      if (except.field != null && cell.field == except.field) continue
      val nameKey = MeterText.key(cell.columnName)
      if (!except.nameKey.isNullOrEmpty() && nameKey == except.nameKey) continue
      val id = cell.field?.key ?: "col:$nameKey"
      byColumn.getOrPut(id) { cell.columnName to HashSet() }.second += MeterText.key(cell.value)
    }
    return byColumn.values.filter { it.second.size > 1 }.map { it.first }
  }
}

data class DuplicateGroup(val value: String, val count: Int, val rows: List<MeterRowRecord>, val differingColumns: List<String>)

data class DuplicateResult(val column: ColumnRef, val totalGroups: Int, val totalRows: Int, val groups: List<DuplicateGroup>)
