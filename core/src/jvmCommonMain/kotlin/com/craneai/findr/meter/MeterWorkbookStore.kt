package com.craneai.findr.meter

import com.craneai.findr.extract.StructuredXlsxReader
import com.craneai.findr.index.Db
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
)

data class MeterRowRecord(
  val sourceName: String,
  val sheetName: String,
  val rowNumber: Int,
  val cells: List<MeterRowCell>,
)

/**
 * Local structured storage for meter workbooks.
 *
 * The caller supplies a connection-backed [Db] (normally inside IndexStore.write). The source XLSX is opened read-only;
 * imported values are copied into separate SQLite tables. Importing the same sourceKey replaces only that source's
 * previous imported copy, in one transaction.
 */
class MeterWorkbookStore(private val db: Db) {
  fun ensureSchema() {
    db.exec(
      """
      CREATE TABLE IF NOT EXISTS meter_imports(
        id INTEGER PRIMARY KEY,
        source_key TEXT NOT NULL UNIQUE,
        source_name TEXT NOT NULL,
        source_size INTEGER NOT NULL,
        imported_at_ms INTEGER NOT NULL,
        status TEXT NOT NULL,
        row_count INTEGER NOT NULL DEFAULT 0,
        cell_count INTEGER NOT NULL DEFAULT 0
      )
      """.trimIndent(),
    )
    db.exec(
      """
      CREATE TABLE IF NOT EXISTS meter_sheets(
        id INTEGER PRIMARY KEY,
        import_id INTEGER NOT NULL,
        name TEXT NOT NULL,
        ordinal INTEGER NOT NULL,
        UNIQUE(import_id, ordinal)
      )
      """.trimIndent(),
    )
    db.exec(
      """
      CREATE TABLE IF NOT EXISTS meter_rows(
        id INTEGER PRIMARY KEY,
        sheet_id INTEGER NOT NULL,
        row_number INTEGER NOT NULL,
        is_header INTEGER NOT NULL DEFAULT 0,
        UNIQUE(sheet_id, row_number)
      )
      """.trimIndent(),
    )
    db.exec(
      """
      CREATE TABLE IF NOT EXISTS meter_cells(
        id INTEGER PRIMARY KEY,
        row_id INTEGER NOT NULL,
        column_index INTEGER NOT NULL,
        column_name TEXT NOT NULL,
        normalized_column TEXT NOT NULL,
        address TEXT NOT NULL,
        cell_type TEXT,
        raw_value TEXT NOT NULL,
        value TEXT NOT NULL,
        normalized_value TEXT NOT NULL,
        formula TEXT,
        UNIQUE(row_id, address)
      )
      """.trimIndent(),
    )
    var hasHeaderFlag = false
    db.query("PRAGMA table_info(meter_rows)") { if (it.getText(1) == "is_header") hasHeaderFlag = true }
    if (!hasHeaderFlag) db.exec("ALTER TABLE meter_rows ADD COLUMN is_header INTEGER NOT NULL DEFAULT 0")
    db.exec("CREATE INDEX IF NOT EXISTS meter_cells_column_value ON meter_cells(normalized_column, normalized_value)")
    db.exec("CREATE INDEX IF NOT EXISTS meter_cells_value ON meter_cells(normalized_value)")
    db.exec("CREATE INDEX IF NOT EXISTS meter_sheets_import ON meter_sheets(import_id, ordinal)")
  }

  /**
   * Imports a workbook row-by-row. It does not hold the complete workbook in memory.
   * The first row (configurable) is treated as the column-header row; the original header values are still stored as cells.
   */
  fun importXlsx(
    file: File,
    sourceKey: String,
    sourceName: String = file.name,
    importedAtMs: Long = System.currentTimeMillis(),
    newParser: () -> XmlPullParser,
    tick: () -> Unit = {},
    headerRowNumber: Int = 1,
    maxCells: Int = 2_000_000,
    maxChars: Int = 64_000_000,
  ): MeterImportResult {
    require(sourceKey.isNotBlank()) { "sourceKey must not be blank" }
    require(headerRowNumber > 0) { "headerRowNumber must be positive" }
    require(maxCells > 0 && maxChars > 0) { "import limits must be positive" }

    return db.transaction {
      ensureSchema()
      deleteSource(sourceKey)
      db.run(
        "INSERT INTO meter_imports(source_key, source_name, source_size, imported_at_ms, status) VALUES(?, ?, ?, ?, 'importing')",
        sourceKey, sourceName, file.length(), importedAtMs,
      )
      val importId = db.lastInsertId()
      val sheetIds = HashMap<String, Long>()
      val headersBySheet = HashMap<String, MutableMap<Int, String>>()
      var rowCount = 0
      var cellCount = 0
      var sheetCount = 0

      val parsed = db.withPrepared("INSERT INTO meter_rows(sheet_id, row_number, is_header) VALUES(?, ?, ?)") { insertRow ->
        db.withPrepared(
          """
          INSERT INTO meter_cells(
            row_id, column_index, column_name, normalized_column, address, cell_type,
            raw_value, value, normalized_value, formula
          ) VALUES(?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
          """.trimIndent(),
        ) { insertCell ->
          StructuredXlsxReader.read(
        file = file,
        newParser = newParser,
        tick = tick,
        maxCells = maxCells,
        maxChars = maxChars,
        collectRows = false,
        onSheet = { sheetName, ordinal ->
          db.run("INSERT INTO meter_sheets(import_id, name, ordinal) VALUES(?, ?, ?)", importId, sheetName, ordinal)
          sheetIds[sheetName] = db.lastInsertId()
          headersBySheet[sheetName] = HashMap()
          sheetCount++
        },
        onRow = { sheetName, row ->
          val sheetId = sheetIds[sheetName] ?: error("worksheet was not initialized: $sheetName")
          val headers = headersBySheet.getValue(sheetName)
          if (row.rowNumber == headerRowNumber) {
            for (cell in row.cells) {
              val index = columnIndex(cell.address)
              if (index >= 0 && cell.value.isNotBlank()) headers[index] = cell.value.trim()
            }
          }

          insertRow.run(sheetId, row.rowNumber, row.rowNumber == headerRowNumber)
          val rowId = db.lastInsertId()
          rowCount++
          for (cell in row.cells) {
            val index = columnIndex(cell.address)
            val columnName = if (row.rowNumber == headerRowNumber) cell.value.trim() else headers[index].orEmpty()
            insertCell.run(
              rowId,
              index,
              columnName,
              normalize(columnName),
              cell.address,
              cell.type,
              cell.rawValue,
              cell.value,
              normalize(cell.value),
              cell.formula,
            )
            cellCount++
          }
        },
          )
        }
      }

      val complete = !parsed.truncated
      db.run(
        "UPDATE meter_imports SET status = ?, row_count = ?, cell_count = ? WHERE id = ?",
        if (complete) "complete" else "partial",
        rowCount,
        cellCount,
        importId,
      )
      MeterImportResult(importId, sourceName, sheetCount, rowCount, cellCount, complete)
    }
  }

  /** Exact match by a column header and value, returning the original file/sheet/row/cell location. */
  fun searchExact(columnName: String, value: String, limit: Int = 100): List<MeterCellMatch> {
    val column = normalize(columnName)
    val needle = normalize(value)
    if (column.isEmpty() || needle.isEmpty()) return emptyList()
    val out = ArrayList<MeterCellMatch>()
    db.query(
      """
      SELECT i.source_name, s.name, r.row_number, c.address, c.column_name, c.value
      FROM meter_cells c
      JOIN meter_rows r ON r.id = c.row_id
      JOIN meter_sheets s ON s.id = r.sheet_id
      JOIN meter_imports i ON i.id = s.import_id
      WHERE c.normalized_column = ? AND c.normalized_value = ? AND r.is_header = 0
      ORDER BY i.imported_at_ms DESC, s.ordinal, r.row_number
      LIMIT ?
      """.trimIndent(),
      column, needle, limit.coerceIn(1, 1000),
    ) {
      out += MeterCellMatch(
        sourceName = it.getText(0),
        sheetName = it.getText(1),
        rowNumber = it.getLong(2).toInt(),
        cellAddress = it.getText(3),
        columnName = it.getText(4),
        value = it.getText(5),
      )
    }
    return out
  }

  /** Exact lookup that returns the complete matching row, not just the matched cell. */
  fun searchRowsExact(columnName: String, value: String, limit: Int = 100): List<MeterRowRecord> {
    val column = normalize(columnName)
    val needle = normalize(value)
    if (column.isEmpty() || needle.isEmpty()) return emptyList()

    data class RowRef(val id: Long, val source: String, val sheet: String, val number: Int)
    val refs = ArrayList<RowRef>()
    db.query(
      """
      SELECT DISTINCT r.id, i.source_name, s.name, r.row_number
      FROM meter_cells c
      JOIN meter_rows r ON r.id = c.row_id
      JOIN meter_sheets s ON s.id = r.sheet_id
      JOIN meter_imports i ON i.id = s.import_id
      WHERE c.normalized_column = ? AND c.normalized_value = ? AND r.is_header = 0
      ORDER BY i.imported_at_ms DESC, s.ordinal, r.row_number
      LIMIT ?
      """.trimIndent(),
      column, needle, limit.coerceIn(1, 500),
    ) {
      refs += RowRef(it.getLong(0), it.getText(1), it.getText(2), it.getLong(3).toInt())
    }

    return refs.map { ref ->
      val cells = ArrayList<MeterRowCell>()
      db.query(
        "SELECT column_index, column_name, address, value FROM meter_cells WHERE row_id = ? ORDER BY column_index",
        ref.id,
      ) {
        cells += MeterRowCell(it.getLong(0).toInt(), it.getText(1), it.getText(2), it.getText(3))
      }
      MeterRowRecord(ref.source, ref.sheet, ref.number, cells)
    }
  }

  private fun deleteSource(sourceKey: String) {
    val sourceId = db.long("SELECT id FROM meter_imports WHERE source_key = ?", sourceKey) ?: return
    db.run(
      "DELETE FROM meter_cells WHERE row_id IN (SELECT id FROM meter_rows WHERE sheet_id IN (SELECT id FROM meter_sheets WHERE import_id = ?))",
      sourceId,
    )
    db.run("DELETE FROM meter_rows WHERE sheet_id IN (SELECT id FROM meter_sheets WHERE import_id = ?)", sourceId)
    db.run("DELETE FROM meter_sheets WHERE import_id = ?", sourceId)
    db.run("DELETE FROM meter_imports WHERE id = ?", sourceId)
  }

  private fun columnIndex(address: String): Int {
    var value = 0
    var count = 0
    for (ch in address.takeWhile { it.isLetter() }.uppercase()) {
      if (ch !in 'A'..'Z') return -1
      value = value * 26 + (ch - 'A' + 1)
      count++
    }
    return if (count == 0) -1 else value - 1
  }

  private fun normalize(value: String): String = buildString(value.length) {
    for (original in value.lowercase()) {
      val ch = when (original) {
        '٠' -> '0'; '١' -> '1'; '٢' -> '2'; '٣' -> '3'; '٤' -> '4'
        '٥' -> '5'; '٦' -> '6'; '٧' -> '7'; '٨' -> '8'; '٩' -> '9'
        '۰' -> '0'; '۱' -> '1'; '۲' -> '2'; '۳' -> '3'; '۴' -> '4'
        '۵' -> '5'; '۶' -> '6'; '۷' -> '7'; '۸' -> '8'; '۹' -> '9'
        else -> original
      }
      if (ch.isLetterOrDigit()) append(ch)
    }
  }
}
