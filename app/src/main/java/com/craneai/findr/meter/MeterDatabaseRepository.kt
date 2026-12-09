package com.craneai.findr.meter

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import android.util.Xml
import com.craneai.findr.index.Db
import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * The meter workbook database is deliberately separate from Findr's own file-search index.
 * The selected workbook is copied to a temporary cache file for parsing; the original is never modified.
 */
class MeterDatabaseRepository(private val context: Context) {
  private companion object { const val MAX_IMPORT_BYTES = 100L * 1024 * 1024 }
  private val mutex = Mutex()
  private var database: Db? = null
  private val databaseFile get() = File(File(context.noBackupFilesDir, "meter-database"), "meters.db")

  suspend fun import(uri: Uri): MeterImportResult = withContext(Dispatchers.IO) {
    mutex.withLock {
      val name = displayName(uri)
      val coroutineContext = currentCoroutineContext()
      val temp = File.createTempFile("meter-import-", ".xlsx", context.cacheDir)
      try {
        copyToTemp(uri, temp)
        MeterWorkbookStore(openDatabase()).importXlsx(
          file = temp,
          sourceKey = uri.toString(),
          sourceName = name,
          newParser = { Xml.newPullParser() },
          tick = { coroutineContext.ensureActive() },
        )
      } finally {
        temp.delete()
      }
    }
  }

  suspend fun searchRows(columnName: String, value: String): List<MeterRowRecord> = withContext(Dispatchers.IO) {
    mutex.withLock {
      val store = MeterWorkbookStore(openDatabase())
      store.ensureSchema()
      store.searchRowsExact(columnName, value)
    }
  }

  fun close() {
    database?.close()
    database = null
  }

  private fun openDatabase(): Db {
    database?.let { return it }
    val file = databaseFile
    file.parentFile?.mkdirs()
    return Db(BundledSQLiteDriver().open(file.absolutePath)).also { database = it }
  }

  private fun displayName(uri: Uri): String {
    val projection = arrayOf(OpenableColumns.DISPLAY_NAME)
    return runCatching {
      context.contentResolver.query(uri, projection, null, null, null)?.use { cursor ->
        if (cursor.moveToFirst()) cursor.getString(0) else null
      }
    }.getOrNull()?.takeIf { it.isNotBlank() } ?: uri.lastPathSegment?.substringAfterLast('/') ?: "workbook.xlsx"
  }

  private fun copyToTemp(uri: Uri, destination: File) {
    val input = context.contentResolver.openInputStream(uri) ?: throw IOException("Could not open the selected file")
    input.use { source ->
      FileOutputStream(destination).use { output ->
        val buffer = ByteArray(64 * 1024)
        var total = 0L
        while (true) {
          val count = source.read(buffer)
          if (count < 0) break
          total += count
          if (total > MAX_IMPORT_BYTES) {
            throw IOException("The selected file exceeds the 100 MB import limit")
          }
          output.write(buffer, 0, count)
        }
      }
    }
    if (destination.length() == 0L) throw IOException("The selected file is empty")
  }
}
