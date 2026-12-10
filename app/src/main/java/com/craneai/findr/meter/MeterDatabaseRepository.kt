package com.craneai.findr.meter

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import android.util.Xml
import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import com.craneai.findr.index.Db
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
class MeterImportRefused(val reason: Reason) : IOException(reason.name) {
  enum class Reason { TOO_LARGE, EMPTY, UNREADABLE, NO_SPACE }
}

enum class MeterExportFormat(val mime: String, val extension: String) {
  XLSX("application/vnd.openxmlformats-officedocument.spreadsheetml.sheet", "xlsx"),
  DOCX("application/vnd.openxmlformats-officedocument.wordprocessingml.document", "docx"),
  CSV("text/csv", "csv"),
}

/**
 * The meter workbook database is deliberately separate from Findr's own file-search index (its own SQLite file in
 * noBackupFilesDir, so customer data never goes to a cloud backup). The selected workbook is copied to a temporary cache file
 * for parsing (ZIP needs random access); the original is never modified.
 *
 * One connection, used by one coroutine at a time (the mutex). The connection is never closed while an operation runs.
 */
class MeterDatabaseRepository(private val context: Context) {
  companion object {
    const val MAX_IMPORT_BYTES = 200L * 1024 * 1024
  }

  private val mutex = Mutex()
  private var database: Db? = null
  private var closed = false
  private val databaseFile get() = File(File(context.noBackupFilesDir, "meter-database"), "meters.db")

  suspend fun import(uri: Uri, onProgress: (rows: Int) -> Unit): MeterImportResult = locked { db ->
    val name = displayName(uri)
    val job = currentCoroutineContext()
    val temp = File.createTempFile("meter-import-", ".xlsx", context.cacheDir)
    try {
      copyToTemp(uri, temp) { job.ensureActive() }
      val result = MeterWorkbookStore(db).importXlsx(
        file = temp,
        sourceKey = uri.toString(),
        sourceName = name,
        newParser = { Xml.newPullParser() },
        tick = { job.ensureActive() },
        onProgress = onProgress,
      )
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

  suspend fun columnNames(): List<String> = locked { MeterWorkbookStore(it).columnNames() }

  suspend fun search(query: MeterQuery): MeterSearchResult = locked { MeterWorkbookStore(it).search(query) }

  suspend fun duplicates(field: MeterField, importIds: Set<Long>): MeterDuplicateReport =
    locked { MeterWorkbookStore(it).findDuplicates(field, importIds) }

  suspend fun compare(first: Long, second: Long, field: MeterField): MeterCompareReport =
    locked { MeterWorkbookStore(it).compare(first, second, field) }

  /** Writes [records] to a document the person chose (Storage Access Framework). */
  suspend fun export(
    uri: Uri,
    format: MeterExportFormat,
    title: String,
    records: List<MeterRowRecord>,
    labels: MeterExportLabels,
    generatedAt: String,
  ) = withContext(Dispatchers.IO) {
    val out: OutputStream = context.contentResolver.openOutputStream(uri, "wt") ?: throw IOException("no output stream")
    out.buffered().use { stream ->
      when (format) {
        MeterExportFormat.XLSX -> MeterExport.writeXlsx(listOf(MeterExport.table(title, records, labels)), stream, labels.rtl)
        MeterExportFormat.DOCX -> MeterExport.writeDocx(title, records, stream, labels, generatedAt)
        MeterExportFormat.CSV -> MeterExport.writeCsv(MeterExport.table(title, records, labels), stream)
      }
    }
  }

  /** Waits for any running operation, then closes the connection. Later calls reopen nothing. */
  suspend fun close() {
    mutex.withLock {
      closed = true
      database?.close()
      database = null
    }
  }

  private suspend fun <T> locked(block: suspend (Db) -> T): T = withContext(Dispatchers.IO) {
    mutex.withLock {
      check(!closed) { "meter database is closed" }
      block(openDatabase())
    }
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
    database = db
    return db
  }

  private fun displayName(uri: Uri): String {
    val projection = arrayOf(OpenableColumns.DISPLAY_NAME)
    return runCatching {
      context.contentResolver.query(uri, projection, null, null, null)?.use { cursor ->
        if (cursor.moveToFirst()) cursor.getString(0) else null
      }
    }.getOrNull()?.takeIf { it.isNotBlank() } ?: uri.lastPathSegment?.substringAfterLast('/') ?: "workbook.xlsx"
  }

  private fun copyToTemp(uri: Uri, destination: File, tick: () -> Unit) {
    val input = try {
      context.contentResolver.openInputStream(uri)
    } catch (e: Exception) {
      null
    } ?: throw MeterImportRefused(MeterImportRefused.Reason.UNREADABLE)
    input.use { source ->
      FileOutputStream(destination).use { output ->
        val buffer = ByteArray(256 * 1024)
        var total = 0L
        while (true) {
          val count = source.read(buffer)
          if (count < 0) break
          total += count
          if (total > MAX_IMPORT_BYTES) throw MeterImportRefused(MeterImportRefused.Reason.TOO_LARGE)
          try {
            output.write(buffer, 0, count)
          } catch (e: IOException) {
            throw MeterImportRefused(MeterImportRefused.Reason.NO_SPACE)
          }
          tick()
        }
      }
    }
    if (destination.length() == 0L) throw MeterImportRefused(MeterImportRefused.Reason.EMPTY)
  }
}
