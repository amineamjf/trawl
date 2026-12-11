package ma.amin.aisearch.ui

import android.app.Application
import android.content.Context
import android.net.Uri
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import ma.amin.aisearch.AminApp
import ma.amin.aisearch.core.data.Answer
import ma.amin.aisearch.core.data.ColumnInfo
import ma.amin.aisearch.core.data.ColumnRef
import ma.amin.aisearch.core.data.CondOp
import ma.amin.aisearch.core.data.Condition
import ma.amin.aisearch.core.data.DuplicateResult
import ma.amin.aisearch.core.data.MeterCompareReport
import ma.amin.aisearch.core.data.MeterExportLabels
import ma.amin.aisearch.core.data.MeterField
import ma.amin.aisearch.core.data.MeterImportInfo
import ma.amin.aisearch.core.data.MeterRowRecord
import ma.amin.aisearch.core.data.ParsedQuestion
import ma.amin.aisearch.core.data.RecordFilter
import ma.amin.aisearch.core.data.SortSpec
import ma.amin.aisearch.data.ExportFormat
import ma.amin.aisearch.data.ExportRequest
import ma.amin.aisearch.data.ImportState
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.distinctUntilChangedBy
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

enum class Tab { ASK, DATA, FILES, TOOLS }

enum class ViewMode { TABLE, CARDS }

/** One question and its answer in the Ask tab. */
data class ChatEntry(val id: Long, val text: String, val answer: Answer? = null, val loading: Boolean = true, val failed: Boolean = false)

data class DataView(
  val conditions: List<Condition> = emptyList(),
  val sort: List<SortSpec> = emptyList(),
  /** Visible columns in order; empty = all columns of the selected files. */
  val visible: List<ColumnRef> = emptyList(),
  val rows: List<MeterRowRecord> = emptyList(),
  val total: Int = 0,
  val loading: Boolean = false,
  val mode: ViewMode = ViewMode.TABLE,
  /** The question typed in the data tab's search box, as understood. */
  val understood: ParsedQuestion? = null,
)

/** A short message for the snackbar: a string resource plus arguments. */
data class UiMessage(val res: Int, val args: List<Any> = emptyList(), val id: Long = System.nanoTime())

data class UiState(
  val tab: Tab = Tab.ASK,
  val imports: List<MeterImportInfo> = emptyList(),
  /** Files the questions and tables look at; empty = all. */
  val selected: Set<Long> = emptySet(),
  val columns: List<ColumnInfo> = emptyList(),
  val chat: List<ChatEntry> = emptyList(),
  val data: DataView = DataView(),
  val detail: MeterRowRecord? = null,
  val duplicates: DuplicateResult? = null,
  val comparison: MeterCompareReport? = null,
  val toolBusy: Boolean = false,
  val exporting: Boolean = false,
  val message: UiMessage? = null,
) {
  val filter: RecordFilter get() = RecordFilter(data.conditions, selected)

  /** The columns the table shows, in order. */
  val shownColumns: List<ColumnInfo>
    get() = if (data.visible.isEmpty()) columns else data.visible.mapNotNull { v -> columns.firstOrNull { it.ref == v } }
}

class AppViewModel(application: Application) : AndroidViewModel(application) {
  private val app = application as AminApp
  private val repository = app.repository
  val imports: StateFlow<ImportState> = app.imports.state
  private val _state = MutableStateFlow(UiState())
  val state: StateFlow<UiState> = _state
  private var pageJob: Job? = null
  private var chatId = 0L
  private val prefs = application.getSharedPreferences("view", Context.MODE_PRIVATE)

  companion object {
    const val PAGE = 100
  }

  init {
    viewModelScope.launch {
      // Reload files and columns after every import or deletion.
      app.imports.state.distinctUntilChangedBy { it.generation }.collect { reload() }
    }
  }

  fun showTab(tab: Tab) = _state.update { it.copy(tab = tab) }
  fun consumeMessage() = _state.update { it.copy(message = null) }
  fun showDetail(record: MeterRowRecord?) = _state.update { it.copy(detail = record) }
  fun setMode(mode: ViewMode) = _state.update { it.copy(data = it.data.copy(mode = mode)) }

  private suspend fun reload() {
    runCatching {
      val imports = repository.imports()
      val selected = _state.value.selected.filter { id -> imports.any { it.id == id } }.toSet()
      val columns = repository.columns(selected)
      _state.update { s ->
        s.copy(imports = imports, selected = selected, columns = columns, data = s.data.copy(visible = savedColumns(columns)))
      }
      loadPage(reset = true)
    }
  }

  // --- Files ---

  fun importFiles(uris: List<Uri>) = app.imports.start(uris)
  fun cancelImport() = app.imports.cancel()
  fun clearImportMessages() = app.imports.clearMessages()

  fun toggleSelected(id: Long) {
    _state.update { s -> s.copy(selected = if (id in s.selected) s.selected - id else s.selected + id) }
    viewModelScope.launch { reload() }
  }

  fun selectAll() {
    _state.update { it.copy(selected = emptySet()) }
    viewModelScope.launch { reload() }
  }

  fun deleteImport(id: Long) = viewModelScope.launch {
    runCatching { repository.deleteImport(id) }.onFailure { message(R_ERROR_GENERIC, it) }
    app.imports.changed()
  }

  // --- Ask ---

  fun ask(text: String) {
    val q = text.trim()
    if (q.isEmpty()) return
    val id = ++chatId
    _state.update { it.copy(chat = it.chat + ChatEntry(id, q)) }
    viewModelScope.launch {
      try {
        val answer = repository.ask(q, _state.value.selected)
        updateChat(id) { it.copy(answer = answer, loading = false) }
      } catch (c: CancellationException) {
        throw c
      } catch (t: Throwable) {
        updateChat(id) { it.copy(loading = false, failed = true) }
      }
    }
  }

  fun clearChat() = _state.update { it.copy(chat = emptyList()) }

  /** Re-asks a question without one of its conditions (the person tapped ✕ on it). */
  fun dropCondition(entryId: Long, condition: Condition) {
    val entry = _state.value.chat.firstOrNull { it.id == entryId } ?: return
    val question = entry.answer?.question ?: return
    val changed = question.copy(conditions = question.conditions - condition)
    updateChat(entryId) { it.copy(loading = true) }
    viewModelScope.launch {
      val answer = runCatching { repository.answer(changed, _state.value.selected) }.getOrNull()
      updateChat(entryId) { it.copy(answer = answer ?: it.answer, loading = false, failed = answer == null) }
    }
  }

  /** Opens an answer's records in the data tab, where they can be sorted, filtered further and exported. */
  fun openInTable(question: ParsedQuestion) {
    val shown = question.show
    _state.update { s ->
      val visible = if (shown.isEmpty()) s.data.visible else (shown + s.shownColumns.map { it.ref }).distinct()
      s.copy(tab = Tab.DATA, data = s.data.copy(conditions = question.conditions, sort = question.sort, visible = visible, understood = question))
    }
    loadPage(reset = true)
  }

  private fun updateChat(id: Long, change: (ChatEntry) -> ChatEntry) =
    _state.update { s -> s.copy(chat = s.chat.map { if (it.id == id) change(it) else it }) }

  // --- Data tab ---

  /** The data tab's search box: a plain value or a whole question; its conditions replace the current ones. */
  fun searchData(text: String) {
    val q = text.trim()
    if (q.isEmpty()) {
      _state.update { it.copy(data = it.data.copy(conditions = emptyList(), understood = null)) }
      loadPage(reset = true)
      return
    }
    viewModelScope.launch {
      val answer = runCatching { repository.ask(q, _state.value.selected) }.getOrNull() ?: return@launch
      val question = answer.question
      _state.update { s ->
        s.copy(data = s.data.copy(conditions = question.conditions, sort = question.sort.ifEmpty { s.data.sort }, understood = question))
      }
      loadPage(reset = true)
    }
  }

  fun addCondition(c: Condition) {
    _state.update { it.copy(data = it.data.copy(conditions = it.data.conditions + c)) }
    loadPage(reset = true)
  }

  fun removeCondition(c: Condition) {
    _state.update { it.copy(data = it.data.copy(conditions = it.data.conditions - c)) }
    loadPage(reset = true)
  }

  fun clearConditions() {
    _state.update { it.copy(data = it.data.copy(conditions = emptyList(), understood = null)) }
    loadPage(reset = true)
  }

  fun sortBy(column: ColumnRef) {
    _state.update { s ->
      val current = s.data.sort.firstOrNull()
      val sort = when {
        current?.column == column && !current.descending -> listOf(SortSpec(column, true))
        current?.column == column -> emptyList()
        else -> listOf(SortSpec(column, false))
      }
      s.copy(data = s.data.copy(sort = sort))
    }
    loadPage(reset = true)
  }

  fun setVisibleColumns(columns: List<ColumnRef>) {
    _state.update { it.copy(data = it.data.copy(visible = columns)) }
    prefs.edit().putString("columns", columns.joinToString("\n") { id(it) }).apply()
  }

  private fun savedColumns(columns: List<ColumnInfo>): List<ColumnRef> {
    val saved = prefs.getString("columns", null)?.split("\n")?.filter { it.isNotEmpty() } ?: return emptyList()
    return saved.mapNotNull { key -> columns.firstOrNull { id(it.ref) == key }?.ref }
  }

  private fun id(ref: ColumnRef) = ref.field?.key?.let { "field:$it" } ?: "col:${ref.nameKey}"

  fun loadMore() {
    val d = _state.value.data
    if (d.loading || d.rows.size >= d.total) return
    loadPage(reset = false)
  }

  private fun loadPage(reset: Boolean) {
    pageJob?.cancel()
    pageJob = viewModelScope.launch {
      val s = _state.value
      val offset = if (reset) 0 else s.data.rows.size
      _state.update { it.copy(data = it.data.copy(loading = true)) }
      try {
        val page = repository.page(s.filter, s.data.sort, offset, PAGE)
        _state.update { st ->
          st.copy(data = st.data.copy(rows = if (reset) page.rows else st.data.rows + page.rows, total = page.total, loading = false))
        }
      } catch (c: CancellationException) {
        throw c
      } catch (t: Throwable) {
        _state.update { it.copy(data = it.data.copy(loading = false)) }
      }
    }
  }

  // --- Tools ---

  fun findDuplicates(column: ColumnRef) {
    _state.update { it.copy(toolBusy = true, duplicates = null) }
    viewModelScope.launch {
      val result = runCatching { repository.duplicates(column, RecordFilter(emptyList(), _state.value.selected)) }.getOrNull()
      _state.update { it.copy(toolBusy = false, duplicates = result) }
    }
  }

  fun compare(first: Long, second: Long, field: MeterField) {
    _state.update { it.copy(toolBusy = true, comparison = null) }
    viewModelScope.launch {
      val result = runCatching { repository.compare(first, second, field) }.getOrNull()
      _state.update { it.copy(toolBusy = false, comparison = result) }
    }
  }

  // --- Export ---

  /** The export of what the data tab shows: all matching rows (not only the loaded ones), visible columns in order. */
  fun dataExport(title: String): ExportRequest {
    val s = _state.value
    return ExportRequest(title, s.filter, s.data.sort, s.shownColumns.map { it.ref }, asCards = s.data.mode == ViewMode.CARDS)
  }

  /** The export of an answer: its records (all of them, or the first N it asked for), asked-for columns first. */
  fun answerExport(title: String, answer: Answer.Records): ExportRequest {
    val s = _state.value
    val q = answer.question
    val columns = (q.show + s.columns.map { it.ref }).distinct()
    val ids = if (q.limit != null) answer.page.rows.map { it.rowId } else null
    return ExportRequest(title, RecordFilter(q.conditions, s.selected), q.sort, columns, rowIds = ids)
  }

  fun export(uri: Uri, format: ExportFormat, request: ExportRequest, labels: MeterExportLabels, generatedAt: String) {
    _state.update { it.copy(exporting = true) }
    viewModelScope.launch {
      try {
        val n = repository.export(uri, format, request, labels, generatedAt)
        _state.update { it.copy(exporting = false, message = UiMessage(R_EXPORTED, listOf(n))) }
      } catch (c: CancellationException) {
        throw c
      } catch (t: Throwable) {
        _state.update { it.copy(exporting = false) }
        message(R_ERROR_EXPORT, t)
      }
    }
  }

  /** Writes a PDF to [file] (for printing). */
  suspend fun exportToFile(file: java.io.File, request: ExportRequest, labels: MeterExportLabels, generatedAt: String): Int {
    _state.update { it.copy(exporting = true) }
    try {
      return repository.export(Uri.fromFile(file), ExportFormat.PDF, request, labels, generatedAt)
    } finally {
      _state.update { it.copy(exporting = false) }
    }
  }

  private fun message(res: Int, t: Throwable? = null) = _state.update { it.copy(message = UiMessage(res, listOfNotNull(t?.message))) }
}

// Resource ids are looked up here so the view model stays free of Compose.
private val R_EXPORTED get() = ma.amin.aisearch.R.string.exported_records
private val R_ERROR_EXPORT get() = ma.amin.aisearch.R.string.error_export
private val R_ERROR_GENERIC get() = ma.amin.aisearch.R.string.error_generic
