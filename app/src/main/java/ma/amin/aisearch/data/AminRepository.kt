package ma.amin.aisearch.data

import android.content.Context
import android.net.Uri
import android.os.StatFs
import android.provider.OpenableColumns
import android.util.Xml
import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import ma.amin.aisearch.core.data.Answer
import ma.amin.aisearch.core.data.ColumnInfo
import ma.amin.aisearch.core.data.ColumnRef
import ma.amin.aisearch.core.data.DuplicateResult
import ma.amin.aisearch.core.data.MeterCompareReport
import ma.amin.aisearch.core.data.MeterExport
import ma.amin.aisearch.core.data.MeterExportLabels
import ma.amin.aisearch.core.data.MeterExportSheet
import ma.amin.aisearch.core.data.MeterField
import ma.amin.aisearch.core.data.MeterImportInfo
import ma.amin.aisearch.core.data.MeterImportResult
import ma.amin.aisearch.core.data.MeterRowRecord
import ma.amin.aisearch.core.data.MeterWorkbookStore
import ma.amin.aisearch.core.data.ParsedQuestion
import ma.amin.aisearch.core.data.QuestionAnswerer
import ma.amin.aisearch.core.data.QuestionParser
import ma.amin.aisearch.core.data.RecordFilter
import ma.amin.aisearch.core.data.RecordPage
import ma.amin.aisearch.core.data.RecordQueryEngine
import ma.amin.aisearch.core.data.SortSpec
import ma.amin.aisearch.core.db.Db
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.OutputStream
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/** Why an import was refused before reading (shown with a translated message). */
class ImportRefused(val reason: Reason) : IOException(reason.name) {
  enum class Reason { EMPTY, UNREADABLE, NO_SPACE, UNSUPPORTED }
}

enum class ExportFormat(val mime: String, val extension: String) {
  XLSX("application/vnd.openxmlformats-officedocument.spreadsheetml.sheet", "xlsx"),
  DOCX("application/vnd.openxmlformats-officedocument.wordprocessingml.document", "docx"),
  PDF("application/pdf", "pdf"),
  CSV("text/csv", "csv"),
}

/** What to export: the rows matching [filter] in [sort] order, with [columns] in this order (all columns when empty). */
data class ExportRequest(
  val title: String,
  val filter: RecordFilter,
  val sort: List<SortSpec> = emptyList(),
  val columns: List<ColumnRef> = emptyList(),
  val includeSource: Boolean = true,
  val asCards: Boolean = false,
  /** Rows given explicitly (an answer's records) instead of a filter. */
  val rowIds: List<Long>? = null,
)

/**
 * The app's local database: one SQLite file in noBackupFilesDir (never in a cloud backup), holding copies of the imported
 * workbooks. Originals are read once through the Storage Access Framework and never modified.
 *
 * One connection, used by one coroutine at a time (the mutex), so an import, a search and an export never interleave.
 */
class AminRepository(private val context: Context) {
  private val mutex = Mutex()
  private var database: Db? = null
  private val databaseFile get() = File(File(context.noBackupFilesDir, "database"), "amin.db")

  /** Imports one XLSX or CSV file. The copy needs free space; the database grows to roughly 10x the file's size. */
  suspend fun import(uri: Uri, onProgress: (rows: Int) -> Unit): MeterImportResult = locked { db ->
    val name = displayName(uri)
    val job = currentCoroutineContext()
    val kind = formatOf(name, context.contentResolver.getType(uri))
    val temp = File.createTempFile("import-", "." + kind, context.cacheDir)
    try {
      copyToTemp(uri, temp) { job.ensureActive() }
      val store = MeterWorkbookStore(db)
      val result = if (kind == "csv") {
        store.importCsv(temp, sourceKey = uri.toString(), sourceName = name, tick = { job.ensureActive() }, onProgress = onProgress)
      } else {
        store.importXlsx(
          file = temp,
          sourceKey = uri.toString(),
          sourceName = name,
          newParser = { Xml.newPullParser() },
          tick = { job.ensureActive() },
          onProgress = onProgress,
        )
      }
      // One import is one large transaction; fold the write-ahead log back into the database so it does not stay on disk.
      runCatching { db.query("PRAGMA wal_checkpoint(TRUNCATE)") {} }
      result
    } finally {
      temp.delete()
    }
  }

  suspend fun imports(): List<MeterImportInfo> = locked { MeterWorkbookStore(it).imports() }

  suspend fun deleteImport(id: Long) = locked {
    MeterWorkbookStore(it).deleteImport(id)
    runCatching { it.query("PRAGMA wal_checkpoint(TRUNCATE)") {} }
    Unit
  }

  suspend fun columns(importIds: Set<Long>): List<ColumnInfo> = locked { engine(it).columns(importIds) }

  suspend fun page(filter: RecordFilter, sort: List<SortSpec>, offset: Int, limit: Int): RecordPage =
    locked { engine(it).page(filter, sort, offset, limit) }

  suspend fun rows(ids: List<Long>): List<MeterRowRecord> = locked { MeterWorkbookStore(it).rows(ids) }

  /** Reads a question with the columns of [importIds] and answers it. */
  suspend fun ask(text: String, importIds: Set<Long>): Answer = locked { db ->
    val engine = engine(db)
    val question = QuestionParser(engine.columns(importIds)).parse(text)
    QuestionAnswerer(engine).answer(question, importIds)
  }

  /** Re-runs an already understood question (for example after the person removed one of its conditions). */
  suspend fun answer(question: ParsedQuestion, importIds: Set<Long>): Answer = locked { QuestionAnswerer(engine(it)).answer(question, importIds) }

  suspend fun duplicates(column: ColumnRef, filter: RecordFilter): DuplicateResult = locked { engine(it).duplicates(column, filter) }

  suspend fun compare(first: Long, second: Long, field: MeterField): MeterCompareReport =
    locked { MeterWorkbookStore(it).compare(first, second, field) }

  /** Rows for an export, read in batches so a large export never holds every record in memory at once. */
  private fun exportRows(db: Db, request: ExportRequest, columns: List<ColumnRef>, labels: MeterExportLabels): Pair<Int, Sequence<List<String>>> {
    val engine = engine(db)
    val store = MeterWorkbookStore(db)
    val ids = request.rowIds ?: engine.ids(request.filter, request.sort)
    val rows = sequence {
      for (batch in ids.chunked(500)) {
        for (r in store.rows(batch)) {
          val values = columns.map { engine.valueIn(r, it).orEmpty() }
          yield(if (request.includeSource) listOf(r.sourceName, r.sheetName, r.rowNumber.toString()) + values else values)
        }
      }
    }
    return ids.size to rows
  }

  /** Writes the export to a document the person chose (Storage Access Framework). Returns the number of records written. */
  suspend fun export(uri: Uri, format: ExportFormat, request: ExportRequest, labels: MeterExportLabels, generatedAt: String): Int =
    locked { db ->
      val engine = engine(db)
      val columns = request.columns.ifEmpty { engine.columns(request.filter.importIds).map { it.ref } }
      val names = columns.map { it.label.ifBlank { it.field?.key ?: it.nameKey.orEmpty() } }
      val header = (if (request.includeSource) listOf(labels.file, labels.sheet, labels.row) else emptyList()) + names
      val (count, rows) = exportRows(db, request, columns, labels)
      val out: OutputStream = context.contentResolver.openOutputStream(uri, "wt") ?: throw IOException("no output stream")
      out.buffered(1 shl 16).use { stream ->
        when (format) {
          ExportFormat.XLSX -> MeterExport.writeXlsxSheets(listOf(MeterExportSheet(request.title, header, count, rows)), stream, labels.rtl)
          ExportFormat.CSV -> MeterExport.writeCsvRows(header, rows, stream)
          ExportFormat.DOCX -> MeterExport.writeDocxRows(request.title, header, count, rows, stream, labels, generatedAt, request.asCards || header.size > 7)
          ExportFormat.PDF -> PdfExporter.write(request.title, header, count, rows, stream, labels, generatedAt, request.asCards || header.size > 8)
        }
      }
      count
    }

  /** Free bytes where the database lives. */
  fun freeBytes(): Long = runCatching { StatFs(context.noBackupFilesDir.path).availableBytes }.getOrDefault(Long.MAX_VALUE)

  private fun engine(db: Db) = RecordQueryEngine(db, MeterWorkbookStore(db))

  private suspend fun <T> locked(block: suspend (Db) -> T): T = withContext(Dispatchers.IO) {
    mutex.withLock { block(openDatabase()) }
  }

  private fun openDatabase(): Db {
    database?.let { return it }
    val file = databaseFile
    file.parentFile?.mkdirs()
    val db = Db(BundledSQLiteDriver().open(file.absolutePath))
    // WAL: searches stay fast and a crash mid-import rolls back cleanly. NORMAL sync is safe with WAL and much faster.
    runCatching { db.query("PRAGMA journal_mode=WAL") {} }
    runCatching { db.exec("PRAGMA synchronous=NORMAL") }
    runCatching { db.exec("PRAGMA cache_size=-16000") }
    runCatching { db.exec("PRAGMA temp_store=FILE") }
    MeterWorkbookStore(db).ensureSchema()
    database = db
    return db
  }

  private fun formatOf(name: String, mime: String?): String {
    val ext = name.substringAfterLast('.', "").lowercase()
    return when {
      ext in setOf("csv", "tsv", "txt") -> "csv"
      ext in setOf("xlsx", "xlsm") -> "xlsx"
      mime != null && (mime.contains("csv") || mime.startsWith("text/")) -> "csv"
      ext == "xls" -> throw ImportRefused(ImportRefused.Reason.UNSUPPORTED)
      else -> "xlsx"
    }
  }

  private fun displayName(uri: Uri): String {
    val projection = arrayOf(OpenableColumns.DISPLAY_NAME)
    return runCatching {
      context.contentResolver.query(uri, projection, null, null, null)?.use { cursor ->
        if (cursor.moveToFirst()) cursor.getString(0) else null
      }
    }.getOrNull()?.takeIf { it.isNotBlank() } ?: uri.lastPathSegment?.substringAfterLast('/') ?: "workbook.xlsx"
  }

  private fun sizeOf(uri: Uri): Long? = runCatching {
    context.contentResolver.query(uri, arrayOf(OpenableColumns.SIZE), null, null, null)?.use { c ->
      if (c.moveToFirst() && !c.isNull(0)) c.getLong(0) else null
    }
  }.getOrNull()

  private fun copyToTemp(uri: Uri, destination: File, tick: () -> Unit) {
    // The copy plus the database it becomes need room: refuse early instead of filling the phone halfway through.
    val size = sizeOf(uri)
    if (size != null && size > 0 && freeBytes() < size * 12 + 64L * 1024 * 1024) throw ImportRefused(ImportRefused.Reason.NO_SPACE)
    val input = try {
      context.contentResolver.openInputStream(uri)
    } catch (e: Exception) {
      null
    } ?: throw ImportRefused(ImportRefused.Reason.UNREADABLE)
    input.use { source ->
      FileOutputStream(destination).use { output ->
        val buffer = ByteArray(256 * 1024)
        while (true) {
          val count = source.read(buffer)
          if (count < 0) break
          try {
            output.write(buffer, 0, count)
          } catch (e: IOException) {
            throw ImportRefused(ImportRefused.Reason.NO_SPACE)
          }
          tick()
        }
      }
    }
    if (destination.length() == 0L) throw ImportRefused(ImportRefused.Reason.EMPTY)
  }
}
