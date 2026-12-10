package com.craneai.findr.meter

import android.net.Uri
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

enum class MeterSection { SEARCH, FILES, DUPLICATES, COMPARE }

/** How the visible results are ordered (in memory: a search returns at most a few hundred rows). */
enum class MeterSort { SOURCE, METER, CONTRACT, CUSTOMER, ADDRESS, REGION }

/** An error to show: a translated [kind] plus, for unexpected failures, the technical detail. */
data class MeterError(val kind: Kind, val detail: String = "") {
  enum class Kind { TOO_LARGE, EMPTY, UNREADABLE, NO_SPACE, NOT_XLSX, IMPORT, SEARCH, EXPORT, OTHER }
}

data class MeterImportProgress(val fileName: String, val rows: Int, val fileIndex: Int, val fileCount: Int)

data class MeterDatabaseUiState(
  val section: MeterSection = MeterSection.SEARCH,
  val imports: List<MeterImportInfo> = emptyList(),
  val columns: List<String> = emptyList(),
  val importing: MeterImportProgress? = null,
  val lastImports: List<MeterImportResult> = emptyList(),
  val searching: Boolean = false,
  val results: List<MeterRowRecord> = emptyList(),
  val resultsTruncated: Boolean = false,
  val hasSearched: Boolean = false,
  val sort: MeterSort = MeterSort.SOURCE,
  val filter: String = "",
  val busy: Boolean = false,
  val duplicates: MeterDuplicateReport? = null,
  val comparison: MeterCompareReport? = null,
  val exported: Boolean = false,
  val error: MeterError? = null,
) {
  /** The results as shown: filtered by [filter] (any value), then ordered by [sort]. */
  val visibleResults: List<MeterRowRecord>
    get() {
      val needle = MeterText.key(filter)
      val filtered = if (needle.isEmpty()) results else results.filter { r -> r.cells.any { MeterText.key(it.value).contains(needle) } }
      val field = when (sort) {
        MeterSort.SOURCE -> null
        MeterSort.METER -> MeterField.METER
        MeterSort.CONTRACT -> MeterField.CONTRACT
        MeterSort.CUSTOMER -> MeterField.CUSTOMER
        MeterSort.ADDRESS -> MeterField.ADDRESS
        MeterSort.REGION -> MeterField.REGION
      } ?: return filtered
      // Rows without that field go last; equal keys keep their source order (sortedWith is stable).
      return filtered.sortedWith(compareBy<MeterRowRecord> { it.valueOf(field) == null }.thenBy { MeterText.key(it.valueOf(field).orEmpty()) })
    }
}

/** [repository] is the app-wide one (FindrApp.meterDatabase): it outlives this screen and is never closed here. */
class MeterDatabaseViewModel(private val repository: MeterDatabaseRepository) : ViewModel() {
  private val _state = MutableStateFlow(MeterDatabaseUiState())
  val state: StateFlow<MeterDatabaseUiState> = _state
  private var importJob: Job? = null

  init {
    refreshFiles()
  }

  fun showSection(section: MeterSection) = _state.update { it.copy(section = section, error = null) }
  fun setSort(sort: MeterSort) = _state.update { it.copy(sort = sort) }
  fun setFilter(filter: String) = _state.update { it.copy(filter = filter) }
  fun dismissError() = _state.update { it.copy(error = null, exported = false) }

  fun importFiles(uris: List<Uri>) {
    if (uris.isEmpty() || _state.value.importing != null) return
    importJob = viewModelScope.launch {
      _state.update { it.copy(error = null, lastImports = emptyList()) }
      val done = ArrayList<MeterImportResult>()
      try {
        for ((i, uri) in uris.withIndex()) {
          _state.update { it.copy(importing = MeterImportProgress("", 0, i + 1, uris.size)) }
          val result = repository.import(uri) { rows ->
            _state.update { s -> s.copy(importing = s.importing?.copy(rows = rows)) }
          }
          done += result
          _state.update { it.copy(lastImports = done.toList()) }
        }
      } catch (c: CancellationException) {
        throw c
      } catch (t: Throwable) {
        _state.update { it.copy(error = errorFor(t, MeterError.Kind.IMPORT)) }
      } finally {
        _state.update { it.copy(importing = null) }
        refreshFiles()
      }
    }
  }

  /** Stops the running import. Its transaction rolls back: the database stays as it was before that file. */
  fun cancelImport() {
    importJob?.cancel()
  }

  fun search(text: String, field: MeterField?, columnName: String?, mode: MeterMatchMode, importId: Long?) {
    if (text.isBlank() || _state.value.searching) return
    viewModelScope.launch {
      _state.update { it.copy(searching = true, error = null, hasSearched = true, filter = "") }
      try {
        val result = repository.search(
          MeterQuery(
            text = text,
            field = field,
            columnName = columnName,
            mode = mode,
            importIds = importId?.let { setOf(it) } ?: emptySet(),
            limit = 500,
          ),
        )
        _state.update { it.copy(searching = false, results = result.rows, resultsTruncated = result.truncated) }
      } catch (c: CancellationException) {
        throw c
      } catch (t: Throwable) {
        _state.update { it.copy(searching = false, results = emptyList(), error = errorFor(t, MeterError.Kind.SEARCH)) }
      }
    }
  }

  fun deleteImport(id: Long) = background {
    repository.deleteImport(id)
    _state.update { s -> s.copy(results = s.results.filter { it.importId != id }) }
    refreshFilesNow()
  }

  fun findDuplicates(field: MeterField, importId: Long?) = background {
    _state.update { it.copy(duplicates = null) }
    val report = repository.duplicates(field, importId?.let { setOf(it) } ?: emptySet())
    _state.update { it.copy(duplicates = report) }
  }

  fun compare(first: Long, second: Long, field: MeterField) = background {
    _state.update { it.copy(comparison = null) }
    val report = repository.compare(first, second, field)
    _state.update { it.copy(comparison = report) }
  }

  fun export(uri: Uri, format: MeterExportFormat, title: String, records: List<MeterRowRecord>, labels: MeterExportLabels, generatedAt: String) =
    background(MeterError.Kind.EXPORT) {
      repository.export(uri, format, title, records, labels, generatedAt)
      _state.update { it.copy(exported = true) }
    }

  private fun refreshFiles() = viewModelScope.launch { runCatching { refreshFilesNow() } }

  private suspend fun refreshFilesNow() {
    val files = repository.imports()
    val columns = repository.columnNames()
    _state.update { it.copy(imports = files, columns = columns) }
  }

  private fun background(kind: MeterError.Kind = MeterError.Kind.OTHER, block: suspend () -> Unit) {
    if (_state.value.busy) return
    viewModelScope.launch {
      _state.update { it.copy(busy = true, error = null, exported = false) }
      try {
        block()
      } catch (c: CancellationException) {
        throw c
      } catch (t: Throwable) {
        _state.update { it.copy(error = errorFor(t, kind)) }
      } finally {
        _state.update { it.copy(busy = false) }
      }
    }
  }

  private fun errorFor(t: Throwable, fallback: MeterError.Kind): MeterError = when {
    t is MeterImportRefused -> MeterError(
      when (t.reason) {
        MeterImportRefused.Reason.TOO_LARGE -> MeterError.Kind.TOO_LARGE
        MeterImportRefused.Reason.EMPTY -> MeterError.Kind.EMPTY
        MeterImportRefused.Reason.UNREADABLE -> MeterError.Kind.UNREADABLE
        MeterImportRefused.Reason.NO_SPACE -> MeterError.Kind.NO_SPACE
      },
    )
    t.message?.contains("not an XLSX", ignoreCase = true) == true || t is java.util.zip.ZipException -> MeterError(MeterError.Kind.NOT_XLSX)
    t.message?.contains("SQLITE_FULL", ignoreCase = true) == true || t.message?.contains("disk is full", ignoreCase = true) == true ->
      MeterError(MeterError.Kind.NO_SPACE)
    else -> MeterError(fallback, t.message ?: t.javaClass.simpleName)
  }
}
