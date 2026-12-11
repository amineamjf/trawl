package ma.amin.aisearch.core.data

import ma.amin.aisearch.core.xlsx.CsvReader
import ma.amin.aisearch.core.xlsx.SharedStringTable
import ma.amin.aisearch.core.xlsx.StructuredXlsxReader
import ma.amin.aisearch.core.xlsx.StructuredXlsxRow
import ma.amin.aisearch.core.db.Db
import java.io.File
import org.xmlpull.v1.XmlPullParser

/** Result of importing one workbook. Partial means a safety limit stopped the read; it is not a complete dataset. */
data class MeterImportResult(
  val importId: Long,
  val sourceName: String,
  val sheetCount: Int,
  val rowCount: Int,
  val cellCount: Int,
  val complete: Boolean,
  /** Per sheet: the detected header row (null when none was found and columns are named by letter). */
  val headerRows: Map<String, Int?> = emptyMap(),
)

/** One imported workbook, as listed for the person. */
data class MeterImportInfo(
  val id: Long,
  val sourceName: String,
  val sourceSize: Long,
  val importedAtMs: Long,
  val complete: Boolean,
  val sheetCount: Int,
  val rowCount: Int,
  val cellCount: Int,
)

/** A matching cell together with its original workbook location. */
data class MeterCellMatch(
  val sourceName: String,
  val sheetName: String,
  val rowNumber: Int,
  val cellAddress: String,
  val columnName: String,
  val value: String,
)

data class MeterRowCell(
  val columnIndex: Int,
  val columnName: String,
  val cellAddress: String,
  val value: String,
  /** The standard field this column was recognised as, if any. */
  val field: MeterField? = null,
)

data class MeterRowRecord(
  val sourceName: String,
  val sheetName: String,
  val rowNumber: Int,
  val cells: List<MeterRowCell>,
  val rowId: Long = 0,
  val importId: Long = 0,
) {
  /** The value of the first column recognised as [field], or null. */
  fun valueOf(field: MeterField): String? = cells.firstOrNull { it.field == field && it.value.isNotBlank() }?.value
}

enum class MeterMatchMode { EXACT, PREFIX, CONTAINS }

data class MeterQuery(
  val text: String,
  /** Search only columns recognised as this field (any file, whatever it calls the column). */
  val field: MeterField? = null,
  /** Or: search only columns whose header is this text (compared like values: case, spaces and digits folded). */
  val columnName: String? = null,
  val mode: MeterMatchMode = MeterMatchMode.EXACT,
  /** Restrict to these imported files; empty means all. */
  val importIds: Set<Long> = emptySet(),
  val limit: Int = 200,
)

data class MeterSearchResult(val rows: List<MeterRowRecord>, val truncated: Boolean)

data class MeterDuplicateGroup(
  val value: String,
  val rows: List<MeterRowRecord>,
  /** Fields whose values differ between the rows of this group (a conflict, not just a repeat). */
  val conflicts: List<MeterField>,
)

data class MeterDuplicateReport(val field: MeterField, val totalGroups: Int, val groups: List<MeterDuplicateGroup>)

data class MeterChange(val value: String, val before: MeterRowRecord, val after: MeterRowRecord, val fields: List<MeterField>)

data class MeterCompareReport(
  val field: MeterField,
  val onlyInFirst: Int,
  val onlyInSecond: Int,
  val changed: Int,
  val unchanged: Int,
  val onlyInFirstSamples: List<MeterRowRecord>,
  val onlyInSecondSamples: List<MeterRowRecord>,
  val changedSamples: List<MeterChange>,
)

/**
 * Local structured storage for meter workbooks.
 *
 * The caller supplies a connection-backed [Db]. The source XLSX is opened read-only; imported values are copied into separate
 * SQLite tables. One import is one transaction: if it is cancelled or the app dies, the database is left exactly as before
 * (including any earlier copy of the same source). Importing the same sourceKey replaces only that source's previous copy.
 */
class MeterWorkbookStore(private val db: Db) {
  companion object {
    const val SCHEMA_VERSION = 2
    /** Rows read before deciding which one is the header (titles and blank lines often come first). */
    const val HEADER_SCAN_ROWS = 30
    const val ROW_DATA = 0
    const val ROW_HEADER = 1
    /** Title lines above the header: kept, but not records. */
    const val ROW_PREAMBLE = 2
    /** Shared strings kept in memory before the rest goes to a temporary table. */
    private const val SHARED_STRINGS_IN_MEMORY_CHARS = 4_000_000L
    private const val MAX_KEY = "􏿿"
  }

  fun ensureSchema() {
    val version = db.long("PRAGMA user_version") ?: 0
    if (version == SCHEMA_VERSION.toLong()) return
    // Version 1 (the first draft of this feature) stored column names per cell and assumed row 1 was the header. Its tables are
    // only copies of workbooks the person still has, so they are dropped and the files are imported again.
    for (table in listOf("meter_cells", "meter_rows", "meter_sheets", "meter_columns", "meter_imports")) {
      db.exec("DROP TABLE IF EXISTS $table")
    }
    db.exec("DROP TABLE IF EXISTS meter_rows_fts")
    db.exec(
      """
      CREATE TABLE meter_imports(
        id INTEGER PRIMARY KEY,
        source_key TEXT NOT NULL UNIQUE,
        source_name TEXT NOT NULL,
        source_size INTEGER NOT NULL,
        imported_at_ms INTEGER NOT NULL,
        status TEXT NOT NULL,
        sheet_count INTEGER NOT NULL DEFAULT 0,
        row_count INTEGER NOT NULL DEFAULT 0,
        cell_count INTEGER NOT NULL DEFAULT 0,
        first_row_id INTEGER,
        last_row_id INTEGER
      )
      """.trimIndent(),
    )
    db.exec(
      """
      CREATE TABLE meter_sheets(
        id INTEGER PRIMARY KEY,
        import_id INTEGER NOT NULL,
        name TEXT NOT NULL,
        ordinal INTEGER NOT NULL,
        header_row INTEGER,
        UNIQUE(import_id, ordinal)
      )
      """.trimIndent(),
    )
    db.exec(
      """
      CREATE TABLE meter_columns(
        sheet_id INTEGER NOT NULL,
        column_index INTEGER NOT NULL,
        name TEXT NOT NULL,
        name_key TEXT NOT NULL,
        field TEXT,
        PRIMARY KEY(sheet_id, column_index)
      ) WITHOUT ROWID
      """.trimIndent(),
    )
    db.exec(
      """
      CREATE TABLE meter_rows(
        id INTEGER PRIMARY KEY,
        sheet_id INTEGER NOT NULL,
        row_number INTEGER NOT NULL,
        kind INTEGER NOT NULL DEFAULT 0
      )
      """.trimIndent(),
    )
    db.exec(
      """
      CREATE TABLE meter_cells(
        row_id INTEGER NOT NULL,
        column_index INTEGER NOT NULL,
        cell_type TEXT,
        value TEXT NOT NULL,
        value_key TEXT NOT NULL,
        formula TEXT,
        PRIMARY KEY(row_id, column_index)
      ) WITHOUT ROWID
      """.trimIndent(),
    )
    // Words of each row's text cells (names, addresses, types), for "contains" searches without scanning every cell.
    try {
      // Contentless (SQLite 3.43+): the words are indexed but not stored a second time.
      db.exec(
        "CREATE VIRTUAL TABLE meter_rows_fts USING fts5(body, content='', contentless_delete=1, tokenize='unicode61 remove_diacritics 2')",
      )
    } catch (e: Exception) {
      db.exec("CREATE VIRTUAL TABLE meter_rows_fts USING fts5(body, tokenize='unicode61 remove_diacritics 2')")
    }
    db.exec("CREATE INDEX meter_cells_key ON meter_cells(value_key)")
    db.exec("CREATE INDEX meter_columns_field ON meter_columns(field, sheet_id, column_index)")
    db.exec("CREATE INDEX meter_columns_name ON meter_columns(name_key)")
    db.exec("PRAGMA user_version = $SCHEMA_VERSION")
  }

  /**
   * Imports a workbook row-by-row. It does not hold the complete workbook in memory: rows are written as they are read, and
   * only the first [HEADER_SCAN_ROWS] rows of a sheet wait while its header row is found.
   *
   * The header is not assumed to be row 1: title lines and blank rows above it are allowed. Pass [headerRowNumber] to force it.
   */
  fun importXlsx(
    file: File,
    sourceKey: String,
    sourceName: String = file.name,
    importedAtMs: Long = System.currentTimeMillis(),
    newParser: () -> XmlPullParser,
    tick: () -> Unit = {},
    headerRowNumber: Int? = null,
    maxCells: Int = Int.MAX_VALUE,
    maxChars: Int = Int.MAX_VALUE,
    limits: StructuredXlsxReader.Limits = StructuredXlsxReader.Limits.LARGE_IMPORT,
    onProgress: (rows: Int) -> Unit = {},
  ): MeterImportResult {
    require(maxCells > 0 && maxChars > 0) { "import limits must be positive" }
    return importRows(file, sourceKey, sourceName, importedAtMs, tick, headerRowNumber, onProgress) { onSheet, onRow, shared ->
      StructuredXlsxReader.read(
        file = file,
        newParser = newParser,
        tick = tick,
        maxCells = maxCells,
        maxChars = maxChars,
        maxTotalChars = Long.MAX_VALUE,
        collectRows = false,
        limits = limits,
        sharedStrings = shared,
        onSheet = onSheet,
        onRow = { _, row -> onRow(row) },
      ).truncated
    }
  }

  /** Imports a CSV/TSV/semicolon file (delimiter and encoding detected) the same way as one worksheet of a workbook. */
  fun importCsv(
    file: File,
    sourceKey: String,
    sourceName: String = file.name,
    importedAtMs: Long = System.currentTimeMillis(),
    tick: () -> Unit = {},
    headerRowNumber: Int? = null,
    onProgress: (rows: Int) -> Unit = {},
  ): MeterImportResult =
    importRows(file, sourceKey, sourceName, importedAtMs, tick, headerRowNumber, onProgress) { onSheet, onRow, _ ->
      onSheet(sourceName.substringBeforeLast('.').ifBlank { "CSV" }, 0)
      CsvReader.read(file, tick) { row -> onRow(row) }
      false
    }

  /**
   * The import itself, whatever the format: [read] calls onSheet for each sheet and onRow for each of its rows, and returns
   * whether a safety limit cut the read short. One transaction: a cancel or crash leaves the database as it was.
   */
  private fun importRows(
    file: File,
    sourceKey: String,
    sourceName: String,
    importedAtMs: Long,
    tick: () -> Unit,
    headerRowNumber: Int?,
    onProgress: (rows: Int) -> Unit,
    read: (onSheet: (String, Int) -> Unit, onRow: (StructuredXlsxRow) -> Unit, shared: SharedStringTable) -> Boolean,
  ): MeterImportResult {
    require(sourceKey.isNotBlank()) { "sourceKey must not be blank" }
    require(headerRowNumber == null || headerRowNumber > 0) { "headerRowNumber must be positive" }

    return db.transaction {
      ensureSchema()
      deleteSource(sourceKey)
      db.run(
        "INSERT INTO meter_imports(source_key, source_name, source_size, imported_at_ms, status) VALUES(?, ?, ?, ?, 'importing')",
        sourceKey, sourceName, file.length(), importedAtMs,
      )
      val importId = db.lastInsertId()
      var rowCount = 0
      var cellCount = 0
      var sheetCount = 0
      var firstRowId: Long? = null
      var lastRowId: Long? = null
      val headerRows = LinkedHashMap<String, Int?>()

      val shared = SpillingSharedStrings(db)
      try {
        val parsed = db.withPrepared("INSERT INTO meter_rows(sheet_id, row_number, kind) VALUES(?, ?, ?)") { insertRow ->
          db.withPrepared(
            "INSERT OR REPLACE INTO meter_cells(row_id, column_index, cell_type, value, value_key, formula) VALUES(?, ?, ?, ?, ?, ?)",
          ) { insertCell ->
            db.withPrepared("INSERT INTO meter_rows_fts(rowid, body) VALUES(?, ?)") { insertFts ->
              db.withPrepared(
                "INSERT OR REPLACE INTO meter_columns(sheet_id, column_index, name, name_key, field) VALUES(?, ?, ?, ?, ?)",
              ) { insertColumn ->
                var sheet: SheetWriter? = null

                fun writeRow(state: SheetWriter, row: StructuredXlsxRow, kind: Int) {
                  insertRow.run(state.sheetId, row.rowNumber, kind)
                  val rowId = db.lastInsertId()
                  if (firstRowId == null) firstRowId = rowId
                  lastRowId = rowId
                  rowCount++
                  val words = StringBuilder()
                  for (cell in row.cells) {
                    val index = cell.columnIndex
                    if (index < 0) continue
                    if (cell.value.isBlank() && cell.formula == null) continue
                    state.ensureColumn(index, insertColumn)
                    insertCell.run(rowId, index, cell.type, cell.value, MeterText.key(cell.value), cell.formula)
                    cellCount++
                    if (kind == ROW_DATA && cell.value.any { it.isLetter() }) {
                      if (words.isNotEmpty()) words.append(' ')
                      words.append(MeterText.words(cell.value))
                    }
                  }
                  if (words.isNotEmpty()) insertFts.run(rowId, words.toString())
                  if (rowCount % 2000 == 0) {
                    tick()
                    onProgress(rowCount)
                  }
                }

                fun finishSheet() {
                  val state = sheet ?: return
                  if (!state.decided) state.decide(headerRowNumber, insertColumn) { row, kind -> writeRow(state, row, kind) }
                  db.run("UPDATE meter_sheets SET header_row = ? WHERE id = ?", state.headerRow, state.sheetId)
                  headerRows[state.name] = state.headerRow
                  sheet = null
                }

                val truncated = read(
                  { sheetName, ordinal ->
                    finishSheet()
                    db.run("INSERT INTO meter_sheets(import_id, name, ordinal) VALUES(?, ?, ?)", importId, sheetName, ordinal)
                    sheet = SheetWriter(db.lastInsertId(), sheetName)
                    sheetCount++
                  },
                  { row ->
                    val state = sheet ?: error("worksheet was not initialized")
                    if (state.decided) {
                      writeRow(state, row, if (row.rowNumber == state.headerRow) ROW_HEADER else ROW_DATA)
                    } else {
                      state.pending.add(row)
                      if (state.pending.size >= HEADER_SCAN_ROWS) {
                        state.decide(headerRowNumber, insertColumn) { r, kind -> writeRow(state, r, kind) }
                      }
                    }
                  },
                  shared,
                )
                finishSheet()
                truncated
              }
            }
          }
        }

        val complete = !parsed
        db.run(
          """
          UPDATE meter_imports SET status = ?, sheet_count = ?, row_count = ?, cell_count = ?, first_row_id = ?, last_row_id = ?
          WHERE id = ?
          """.trimIndent(),
          if (complete) "complete" else "partial", sheetCount, rowCount, cellCount, firstRowId, lastRowId, importId,
        )
        onProgress(rowCount)
        MeterImportResult(importId, sourceName, sheetCount, rowCount, cellCount, complete, headerRows)
      } finally {
        shared.close()
      }
    }
  }

  /** Imported files, newest first. */
  fun imports(): List<MeterImportInfo> {
    ensureSchema()
    val out = ArrayList<MeterImportInfo>()
    db.query(
      """
      SELECT id, source_name, source_size, imported_at_ms, status, sheet_count, row_count, cell_count
      FROM meter_imports ORDER BY imported_at_ms DESC, id DESC
      """.trimIndent(),
    ) {
      out += MeterImportInfo(
        id = it.getLong(0), sourceName = it.getText(1), sourceSize = it.getLong(2), importedAtMs = it.getLong(3),
        complete = it.getText(4) == "complete", sheetCount = it.getLong(5).toInt(), rowCount = it.getLong(6).toInt(),
        cellCount = it.getLong(7).toInt(),
      )
    }
    return out
  }

  /** Removes one imported copy (never the original file). */
  fun deleteImport(importId: Long) {
    db.transaction {
      ensureSchema()
      deleteImportRows(importId)
    }
  }

  /** Distinct column headers across all imported sheets, for the column picker. */
  fun columnNames(limit: Int = 500): List<String> {
    ensureSchema()
    val out = ArrayList<String>()
    val seen = HashSet<String>()
    db.query("SELECT name, name_key FROM meter_columns WHERE name_key <> '' ORDER BY name LIMIT ?", limit * 4) {
      if (seen.add(it.getText(1)) && out.size < limit) out += it.getText(0)
    }
    return out
  }

  /** Searches by value; see [MeterQuery]. Header rows are never returned as records. */
  fun search(query: MeterQuery): MeterSearchResult {
    ensureSchema()
    val needle = MeterText.key(query.text)
    if (needle.isEmpty()) return MeterSearchResult(emptyList(), false)
    val limit = query.limit.coerceIn(1, 2000)
    val args = ArrayList<Any?>()
    val sql = StringBuilder()
    val words = MeterText.words(query.text).split(' ').filter { it.isNotEmpty() }
    val useFts = query.mode == MeterMatchMode.CONTAINS && needle.any { it.isLetter() }

    if (useFts) {
      sql.append("SELECT r.id FROM meter_rows r")
      if (query.importIds.isNotEmpty()) sql.append(" JOIN meter_sheets s ON s.id = r.sheet_id")
      sql.append(" WHERE r.kind = 0 AND r.id IN (SELECT rowid FROM meter_rows_fts WHERE meter_rows_fts MATCH ?)")
      args += words.joinToString(" ") { "\"" + it.replace("\"", "") + "\"*" }
      val columnFilter = columnFilterSql(query, args)
      if (columnFilter != null) {
        // The row has the words somewhere; the chosen column must hold them too.
        sql.append(" AND EXISTS (SELECT 1 FROM meter_cells c JOIN meter_columns k ON k.sheet_id = r.sheet_id AND k.column_index = c.column_index")
        sql.append(" WHERE c.row_id = r.id AND $columnFilter")
        for (w in words) {
          sql.append(" AND c.value_key LIKE ?")
          args += "%" + MeterText.key(w) + "%"
        }
        sql.append(")")
      }
    } else {
      sql.append("SELECT DISTINCT r.id FROM meter_cells c JOIN meter_rows r ON r.id = c.row_id")
      val filterArgs = ArrayList<Any?>()
      val columnFilter = columnFilterSql(query, filterArgs)
      if (columnFilter != null) sql.append(" JOIN meter_columns k ON k.sheet_id = r.sheet_id AND k.column_index = c.column_index")
      if (query.importIds.isNotEmpty()) sql.append(" JOIN meter_sheets s ON s.id = r.sheet_id")
      sql.append(" WHERE r.kind = 0 AND ")
      when (query.mode) {
        MeterMatchMode.EXACT -> {
          // A number typed with or without its leading zeros ("000123" / "123") finds a cell stored either way.
          val variants = MeterText.numberVariants(needle)
          sql.append("c.value_key IN (").append(variants.joinToString(",") { "?" }).append(")")
          args.addAll(variants)
        }
        MeterMatchMode.PREFIX -> {
          sql.append("c.value_key >= ? AND c.value_key < ?")
          args += needle
          args += needle + MAX_KEY
        }
        MeterMatchMode.CONTAINS -> {
          sql.append("c.value_key LIKE ?")
          args += "%$needle%"
        }
      }
      if (columnFilter != null) {
        sql.append(" AND ").append(columnFilter)
        args.addAll(filterArgs)
      }
    }
    if (query.importIds.isNotEmpty()) {
      sql.append(" AND s.import_id IN (").append(query.importIds.joinToString(",") { "?" }).append(")")
      args.addAll(query.importIds)
    }
    sql.append(" ORDER BY r.id LIMIT ?")
    args += limit + 1

    val ids = ArrayList<Long>()
    db.query(sql.toString(), *args.toTypedArray()) { ids += it.getLong(0) }
    val truncated = ids.size > limit
    return MeterSearchResult(rows(ids.take(limit)), truncated)
  }

  /** Exact match by a column header and value, returning the original file/sheet/row/cell location. */
  fun searchExact(columnName: String, value: String, limit: Int = 100): List<MeterCellMatch> {
    ensureSchema()
    val column = MeterText.key(columnName)
    val needle = MeterText.key(value)
    if (column.isEmpty() || needle.isEmpty()) return emptyList()
    val out = ArrayList<MeterCellMatch>()
    db.query(
      """
      SELECT i.source_name, s.name, r.row_number, c.column_index, k.name, c.value
      FROM meter_cells c
      JOIN meter_rows r ON r.id = c.row_id
      JOIN meter_columns k ON k.sheet_id = r.sheet_id AND k.column_index = c.column_index
      JOIN meter_sheets s ON s.id = r.sheet_id
      JOIN meter_imports i ON i.id = s.import_id
      WHERE k.name_key = ? AND c.value_key = ? AND r.kind = 0
      ORDER BY i.imported_at_ms DESC, s.ordinal, r.row_number
      LIMIT ?
      """.trimIndent(),
      column, needle, limit.coerceIn(1, 1000),
    ) {
      val rowNumber = it.getLong(2).toInt()
      out += MeterCellMatch(
        sourceName = it.getText(0),
        sheetName = it.getText(1),
        rowNumber = rowNumber,
        cellAddress = StructuredXlsxReader.columnName(it.getLong(3).toInt()) + rowNumber,
        columnName = it.getText(4),
        value = it.getText(5),
      )
    }
    return out
  }

  /** Exact lookup by column header that returns the complete matching rows. */
  fun searchRowsExact(columnName: String, value: String, limit: Int = 100): List<MeterRowRecord> =
    search(MeterQuery(text = value, columnName = columnName, mode = MeterMatchMode.EXACT, limit = limit.coerceIn(1, 500))).rows

  /**
   * Values of [field] that occur in more than one row (across all files and sheets, or only [importIds]), and for each, which
   * other fields disagree between those rows (the same meter with two contracts, two customers, ...).
   */
  fun findDuplicates(
    field: MeterField = MeterField.METER,
    importIds: Set<Long> = emptySet(),
    maxGroups: Int = 100,
    maxRowsPerGroup: Int = 20,
  ): MeterDuplicateReport {
    ensureSchema()
    val args = ArrayList<Any?>()
    val base = StringBuilder(
      """
      FROM meter_columns k
      JOIN meter_rows r ON r.sheet_id = k.sheet_id AND r.kind = 0
      JOIN meter_cells c ON c.row_id = r.id AND c.column_index = k.column_index
      """.trimIndent(),
    )
    if (importIds.isNotEmpty()) base.append(" JOIN meter_sheets s ON s.id = k.sheet_id")
    base.append(" WHERE k.field = ? AND c.value_key <> ''")
    args += field.key
    if (importIds.isNotEmpty()) {
      base.append(" AND s.import_id IN (").append(importIds.joinToString(",") { "?" }).append(")")
      args.addAll(importIds)
    }
    base.append(" GROUP BY c.value_key HAVING COUNT(DISTINCT r.id) > 1")

    val total = db.long("SELECT COUNT(*) FROM (SELECT c.value_key $base)", *args.toTypedArray())?.toInt() ?: 0
    val keys = ArrayList<String>()
    db.query(
      "SELECT c.value_key, COUNT(DISTINCT r.id) AS n $base ORDER BY n DESC, c.value_key LIMIT ?",
      *(args + maxGroups.coerceIn(1, 1000)).toTypedArray(),
    ) { keys += it.getText(0) }

    val groups = keys.map { key ->
      val ids = ArrayList<Long>()
      val rowArgs = ArrayList<Any?>()
      rowArgs += field.key
      rowArgs += key
      val sql = StringBuilder(
        """
        SELECT DISTINCT r.id FROM meter_cells c
        JOIN meter_rows r ON r.id = c.row_id
        JOIN meter_columns k ON k.sheet_id = r.sheet_id AND k.column_index = c.column_index
        """.trimIndent(),
      )
      if (importIds.isNotEmpty()) sql.append(" JOIN meter_sheets s ON s.id = r.sheet_id")
      sql.append(" WHERE r.kind = 0 AND k.field = ? AND c.value_key = ?")
      if (importIds.isNotEmpty()) {
        sql.append(" AND s.import_id IN (").append(importIds.joinToString(",") { "?" }).append(")")
        rowArgs.addAll(importIds)
      }
      sql.append(" ORDER BY r.id LIMIT ?")
      rowArgs += maxRowsPerGroup.coerceIn(2, 500)
      db.query(sql.toString(), *rowArgs.toTypedArray()) { ids += it.getLong(0) }
      val records = rows(ids)
      MeterDuplicateGroup(records.firstNotNullOfOrNull { it.valueOf(field) } ?: key, records, conflicts(records, field))
    }
    return MeterDuplicateReport(field, total, groups)
  }

  /**
   * Compares two imported files by [field] (normally the meter number): what is only in one of them, and which records
   * present in both have a different contract, customer, address, region or type.
   */
  fun compare(firstImportId: Long, secondImportId: Long, field: MeterField = MeterField.METER, samples: Int = 100): MeterCompareReport {
    ensureSchema()
    val sampleLimit = samples.coerceIn(0, 1000)
    return db.transaction {
      db.exec("DROP TABLE IF EXISTS temp.meter_cmp_a")
      db.exec("DROP TABLE IF EXISTS temp.meter_cmp_b")
      db.exec("CREATE TEMP TABLE meter_cmp_a(k TEXT PRIMARY KEY, row_id INTEGER NOT NULL) WITHOUT ROWID")
      db.exec("CREATE TEMP TABLE meter_cmp_b(k TEXT PRIMARY KEY, row_id INTEGER NOT NULL) WITHOUT ROWID")
      try {
        for ((table, importId) in listOf("meter_cmp_a" to firstImportId, "meter_cmp_b" to secondImportId)) {
          db.run(
            """
            INSERT OR IGNORE INTO temp.$table(k, row_id)
            SELECT c.value_key, r.id
            FROM meter_sheets s
            JOIN meter_columns k ON k.sheet_id = s.id AND k.field = ?
            JOIN meter_rows r ON r.sheet_id = s.id AND r.kind = 0
            JOIN meter_cells c ON c.row_id = r.id AND c.column_index = k.column_index
            WHERE s.import_id = ? AND c.value_key <> ''
            ORDER BY r.id
            """.trimIndent(),
            field.key, importId,
          )
        }
        val onlyA = db.long("SELECT COUNT(*) FROM temp.meter_cmp_a a WHERE NOT EXISTS (SELECT 1 FROM temp.meter_cmp_b b WHERE b.k = a.k)")?.toInt() ?: 0
        val onlyB = db.long("SELECT COUNT(*) FROM temp.meter_cmp_b b WHERE NOT EXISTS (SELECT 1 FROM temp.meter_cmp_a a WHERE a.k = b.k)")?.toInt() ?: 0
        val changedWhere =
          """
          EXISTS (
            SELECT 1
            FROM meter_rows ra
            JOIN meter_columns ka ON ka.sheet_id = ra.sheet_id AND ka.field IS NOT NULL AND ka.field <> ?
            JOIN meter_cells ca ON ca.row_id = ra.id AND ca.column_index = ka.column_index
            JOIN meter_rows rb ON rb.id = b.row_id
            JOIN meter_columns kb ON kb.sheet_id = rb.sheet_id AND kb.field = ka.field
            JOIN meter_cells cb ON cb.row_id = rb.id AND cb.column_index = kb.column_index
            WHERE ra.id = a.row_id AND ca.value_key <> cb.value_key
          )
          """.trimIndent()
        val both = db.long("SELECT COUNT(*) FROM temp.meter_cmp_a a JOIN temp.meter_cmp_b b ON b.k = a.k")?.toInt() ?: 0
        val changed = db.long(
          "SELECT COUNT(*) FROM temp.meter_cmp_a a JOIN temp.meter_cmp_b b ON b.k = a.k WHERE $changedWhere",
          field.key,
        )?.toInt() ?: 0

        val onlyASamples = ArrayList<Long>()
        db.query(
          "SELECT a.row_id FROM temp.meter_cmp_a a WHERE NOT EXISTS (SELECT 1 FROM temp.meter_cmp_b b WHERE b.k = a.k) ORDER BY a.row_id LIMIT ?",
          sampleLimit,
        ) { onlyASamples += it.getLong(0) }
        val onlyBSamples = ArrayList<Long>()
        db.query(
          "SELECT b.row_id FROM temp.meter_cmp_b b WHERE NOT EXISTS (SELECT 1 FROM temp.meter_cmp_a a WHERE a.k = b.k) ORDER BY b.row_id LIMIT ?",
          sampleLimit,
        ) { onlyBSamples += it.getLong(0) }
        val pairs = ArrayList<Pair<Long, Long>>()
        db.query(
          "SELECT a.row_id, b.row_id FROM temp.meter_cmp_a a JOIN temp.meter_cmp_b b ON b.k = a.k WHERE $changedWhere ORDER BY a.row_id LIMIT ?",
          field.key, sampleLimit,
        ) { pairs += it.getLong(0) to it.getLong(1) }

        val pairRecords = rows(pairs.flatMap { listOf(it.first, it.second) }).associateBy { it.rowId }
        val changes = pairs.mapNotNull { (a, b) ->
          val before = pairRecords[a] ?: return@mapNotNull null
          val after = pairRecords[b] ?: return@mapNotNull null
          MeterChange(before.valueOf(field) ?: "", before, after, conflicts(listOf(before, after), field))
        }
        MeterCompareReport(
          field = field,
          onlyInFirst = onlyA,
          onlyInSecond = onlyB,
          changed = changed,
          unchanged = both - changed,
          onlyInFirstSamples = rows(onlyASamples),
          onlyInSecondSamples = rows(onlyBSamples),
          changedSamples = changes,
        )
      } finally {
        db.exec("DROP TABLE IF EXISTS temp.meter_cmp_a")
        db.exec("DROP TABLE IF EXISTS temp.meter_cmp_b")
      }
    }
  }

  /** Complete rows by id, in the order given, each with its file, sheet, row number and column names. */
  fun rows(ids: List<Long>): List<MeterRowRecord> {
    if (ids.isEmpty()) return emptyList()
    val out = ArrayList<MeterRowRecord>(ids.size)
    for (id in ids) {
      var sheetId = 0L
      var rowNumber = 0
      var sheetName = ""
      var sourceName = ""
      var importId = 0L
      var found = false
      db.query(
        """
        SELECT r.sheet_id, r.row_number, s.name, i.source_name, i.id
        FROM meter_rows r JOIN meter_sheets s ON s.id = r.sheet_id JOIN meter_imports i ON i.id = s.import_id
        WHERE r.id = ?
        """.trimIndent(),
        id,
      ) {
        sheetId = it.getLong(0)
        rowNumber = it.getLong(1).toInt()
        sheetName = it.getText(2)
        sourceName = it.getText(3)
        importId = it.getLong(4)
        found = true
      }
      if (!found) continue
      val cells = ArrayList<MeterRowCell>()
      db.query(
        """
        SELECT c.column_index, k.name, c.value, k.field
        FROM meter_cells c LEFT JOIN meter_columns k ON k.sheet_id = ? AND k.column_index = c.column_index
        WHERE c.row_id = ? ORDER BY c.column_index
        """.trimIndent(),
        sheetId, id,
      ) {
        val index = it.getLong(0).toInt()
        val letter = StructuredXlsxReader.columnName(index)
        cells += MeterRowCell(
          columnIndex = index,
          columnName = if (it.isNull(1)) letter else it.getText(1),
          cellAddress = letter + rowNumber,
          value = it.getText(2),
          field = if (it.isNull(3)) null else MeterField.fromKey(it.getText(3)),
        )
      }
      out += MeterRowRecord(sourceName, sheetName, rowNumber, cells, id, importId)
    }
    return out
  }

  private fun columnFilterSql(query: MeterQuery, args: MutableList<Any?>): String? = when {
    query.field != null -> {
      args += query.field.key
      "k.field = ?"
    }
    !query.columnName.isNullOrBlank() -> {
      args += MeterText.key(query.columnName)
      "k.name_key = ?"
    }
    else -> null
  }

  private fun conflicts(records: List<MeterRowRecord>, except: MeterField): List<MeterField> =
    MeterField.entries.filter { f ->
      f != except && records.mapNotNull { r -> r.valueOf(f)?.let(MeterText::key)?.takeIf { it.isNotEmpty() } }.toSet().size > 1
    }

  private fun deleteSource(sourceKey: String) {
    val importId = db.long("SELECT id FROM meter_imports WHERE source_key = ?", sourceKey) ?: return
    deleteImportRows(importId)
  }

  private fun deleteImportRows(importId: Long) {
    var first: Long? = null
    var last: Long? = null
    db.query("SELECT first_row_id, last_row_id FROM meter_imports WHERE id = ?", importId) {
      if (!it.isNull(0)) first = it.getLong(0)
      if (!it.isNull(1)) last = it.getLong(1)
    }
    val lo = first
    val hi = last
    if (lo != null && hi != null) {
      // The rows of one import are written in one transaction, so their ids are one contiguous range.
      db.run("DELETE FROM meter_cells WHERE row_id BETWEEN ? AND ?", lo, hi)
      db.run("DELETE FROM meter_rows_fts WHERE rowid BETWEEN ? AND ?", lo, hi)
      db.run("DELETE FROM meter_rows WHERE id BETWEEN ? AND ?", lo, hi)
    }
    db.run("DELETE FROM meter_columns WHERE sheet_id IN (SELECT id FROM meter_sheets WHERE import_id = ?)", importId)
    db.run("DELETE FROM meter_sheets WHERE import_id = ?", importId)
    db.run("DELETE FROM meter_imports WHERE id = ?", importId)
  }

  /** Per-sheet import state: the rows waiting for the header decision, and the columns written so far. */
  private inner class SheetWriter(val sheetId: Long, val name: String) {
    val pending = ArrayList<StructuredXlsxRow>()
    var decided = false
    var headerRow: Int? = null
    private val known = HashSet<Int>()

    fun ensureColumn(index: Int, insertColumn: Db.Prepared) {
      if (known.add(index)) {
        val letter = StructuredXlsxReader.columnName(index)
        insertColumn.run(sheetId, index, letter, MeterText.key(letter), null)
      }
    }

    fun decide(forced: Int?, insertColumn: Db.Prepared, write: (StructuredXlsxRow, Int) -> Unit) {
      val header = if (forced != null) pending.firstOrNull { it.rowNumber == forced } else detectHeader(pending)
      headerRow = header?.rowNumber ?: forced
      if (header != null) {
        // One column per field in a sheet: a second "type" column ("Calibre" after "Type") keeps its own name instead.
        val assigned = HashSet<MeterField>()
        for (cell in header.cells) {
          val index = cell.columnIndex
          val name = cell.value.trim()
          if (index < 0 || name.isEmpty()) continue
          known.add(index)
          val field = MeterField.detect(name)?.takeIf { assigned.add(it) }
          insertColumn.run(sheetId, index, name, MeterText.key(name), field?.key)
        }
      }
      decided = true
      val h = headerRow
      for (row in pending) {
        val kind = when {
          h == null -> ROW_DATA
          row.rowNumber == h -> ROW_HEADER
          row.rowNumber < h -> ROW_PREAMBLE
          else -> ROW_DATA
        }
        write(row, kind)
      }
      pending.clear()
    }
  }

  /**
   * The header is the first row that is mostly words, has at least two of them, and is followed by data. Rows naming known
   * fields (meter, contract, customer...) win over other word rows. Returns null when no row looks like a header.
   */
  internal fun detectHeader(rows: List<StructuredXlsxRow>): StructuredXlsxRow? {
    val widest = rows.maxOfOrNull { r -> r.cells.count { it.value.isNotBlank() } } ?: return null
    var best: StructuredXlsxRow? = null
    var bestScore = 0
    for ((i, row) in rows.withIndex()) {
      val values = row.cells.map { it.value.trim() }.filter { it.isNotEmpty() }
      if (values.size < 2) continue
      val words = values.count { !MeterText.looksNumeric(it) && it.length <= 80 }
      if (words < 2 || words * 10 < values.size * 7) continue
      if (values.size * 2 < widest) continue
      if (values.map(MeterText::key).toSet().size * 10 < values.size * 8) continue
      if (i == rows.lastIndex && rows.size > 1) continue
      val fields = values.mapNotNull { MeterField.detect(it) }.toSet().size
      val score = fields * 10 + words
      if (score > bestScore) {
        best = row
        bestScore = score
      }
      // A row that names known fields this early is the header; later rows are data that happen to be words.
      if (fields >= 2) break
    }
    return best
  }

  /**
   * Keeps the first few million characters of shared strings in memory and the rest in a temporary table, with a small cache,
   * so big workbooks do not need their whole string table in the Java heap.
   */
  private class SpillingSharedStrings(private val db: Db) : SharedStringTable, AutoCloseable {
    private val memory = ArrayList<String>()
    private var memoryChars = 0L
    private var count = 0
    private var insert: Db.Prepared? = null
    private var select: Db.Prepared? = null
    private val cache = object : LinkedHashMap<Int, String>(4096, 0.75f, true) {
      override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Int, String>?) = size > 20_000
    }

    override fun add(value: String) {
      val spill = insert
      if (spill == null && memoryChars + value.length <= SHARED_STRINGS_IN_MEMORY_CHARS) {
        memory.add(value)
        memoryChars += value.length
      } else {
        val statement = spill ?: run {
          db.exec("DROP TABLE IF EXISTS temp.meter_tmp_sst")
          db.exec("CREATE TEMP TABLE meter_tmp_sst(idx INTEGER PRIMARY KEY, value TEXT NOT NULL)")
          db.prepared("INSERT INTO temp.meter_tmp_sst(idx, value) VALUES(?, ?)").also { insert = it }
        }
        statement.run(count, value)
      }
      count++
    }

    override fun get(index: Int): String? {
      if (index < 0 || index >= count) return null
      if (index < memory.size) return memory[index]
      cache[index]?.let { return it }
      val query = select ?: db.prepared("SELECT value FROM temp.meter_tmp_sst WHERE idx = ?").also { select = it }
      val value = query.text(index) ?: return null
      cache[index] = value
      return value
    }

    override fun close() {
      runCatching { select?.close() }
      runCatching { insert?.close() }
      if (insert != null) runCatching { db.exec("DROP TABLE IF EXISTS temp.meter_tmp_sst") }
    }
  }
}
