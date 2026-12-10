package com.craneai.findr.meter

import android.content.Context
import android.print.PrintAttributes
import android.print.PrintManager
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Delete
import androidx.compose.material.icons.rounded.FileOpen
import androidx.compose.material.icons.rounded.Print
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.LayoutDirection
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.craneai.findr.R
import com.craneai.findr.ui.theme.Sun
import com.craneai.findr.ui.theme.SunButton
import com.craneai.findr.ui.theme.SunCard
import com.craneai.findr.ui.theme.SunOutlinedButton
import com.craneai.findr.ui.theme.SunTextButton
import com.craneai.findr.ui.theme.SunType
import com.craneai.findr.ui.theme.sunContentWidth
import java.text.DateFormat
import java.util.Date

private const val XLSX_MIME = "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet"

/** Some file managers report .xlsx as a generic binary; the import itself checks that it is a workbook. */
private val PICK_MIMES = arrayOf(XLSX_MIME, "application/octet-stream")

@Composable
fun MeterDatabaseScreen(viewModel: MeterDatabaseViewModel, onBack: () -> Unit) {
  val state by viewModel.state.collectAsStateWithLifecycle()
  val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
    viewModel.importFiles(uris)
  }
  BackHandler(onBack = onBack)

  // A long import must not be cut short by the screen turning off.
  val view = LocalView.current
  val importing = state.importing != null
  DisposableEffect(importing) {
    view.keepScreenOn = importing
    onDispose { view.keepScreenOn = false }
  }

  Column(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background)) {
    Row(
      Modifier.fillMaxWidth().sunContentWidth().padding(horizontal = Sun.S8, vertical = Sun.S4),
      verticalAlignment = Alignment.CenterVertically,
    ) {
      IconButton(onClick = onBack) {
        Icon(Icons.AutoMirrored.Rounded.ArrowBack, contentDescription = stringResource(R.string.meter_db_back))
      }
      Text(stringResource(R.string.meter_db_title), style = SunType.Heading, modifier = Modifier.weight(1f))
    }
    SectionTabs(state.section, viewModel::showSection)
    state.importing?.let { ImportProgressBar(it, viewModel::cancelImport) }
    state.error?.let { ErrorBanner(it, viewModel::dismissError) }

    LazyColumn(
      modifier = Modifier.weight(1f).fillMaxWidth().sunContentWidth(),
      contentPadding = PaddingValues(horizontal = Sun.Gutter, vertical = Sun.S8),
      verticalArrangement = Arrangement.spacedBy(Sun.S12),
    ) {
      when (state.section) {
        MeterSection.SEARCH -> searchSection(state, viewModel, onImport = { picker.launch(PICK_MIMES) })
        MeterSection.FILES -> filesSection(state, viewModel, onImport = { picker.launch(PICK_MIMES) })
        MeterSection.DUPLICATES -> duplicatesSection(state, viewModel)
        MeterSection.COMPARE -> compareSection(state, viewModel)
      }
      item { Spacer(Modifier.height(Sun.S24)) }
    }
  }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun SectionTabs(current: MeterSection, onSelect: (MeterSection) -> Unit) {
  FlowRow(
    Modifier.fillMaxWidth().sunContentWidth().padding(horizontal = Sun.Gutter),
    horizontalArrangement = Arrangement.spacedBy(Sun.S8),
  ) {
    for (section in MeterSection.entries) {
      FilterChip(
        selected = section == current,
        onClick = { onSelect(section) },
        label = { Text(stringResource(sectionLabel(section))) },
      )
    }
  }
}

private fun sectionLabel(section: MeterSection): Int = when (section) {
  MeterSection.SEARCH -> R.string.meter_db_tab_search
  MeterSection.FILES -> R.string.meter_db_tab_files
  MeterSection.DUPLICATES -> R.string.meter_db_tab_duplicates
  MeterSection.COMPARE -> R.string.meter_db_tab_compare
}

private fun fieldLabel(field: MeterField?): Int = when (field) {
  null -> R.string.meter_db_field_any
  MeterField.METER -> R.string.meter_db_field_meter
  MeterField.CONTRACT -> R.string.meter_db_field_contract
  MeterField.CUSTOMER -> R.string.meter_db_field_customer
  MeterField.ADDRESS -> R.string.meter_db_field_address
  MeterField.REGION -> R.string.meter_db_field_region
  MeterField.METER_TYPE -> R.string.meter_db_field_type
}

private fun modeLabel(mode: MeterMatchMode): Int = when (mode) {
  MeterMatchMode.EXACT -> R.string.meter_db_mode_exact
  MeterMatchMode.PREFIX -> R.string.meter_db_mode_prefix
  MeterMatchMode.CONTAINS -> R.string.meter_db_mode_contains
}

private fun sortLabel(sort: MeterSort): Int = when (sort) {
  MeterSort.SOURCE -> R.string.meter_db_sort_source
  MeterSort.METER -> R.string.meter_db_field_meter
  MeterSort.CONTRACT -> R.string.meter_db_field_contract
  MeterSort.CUSTOMER -> R.string.meter_db_field_customer
  MeterSort.ADDRESS -> R.string.meter_db_field_address
  MeterSort.REGION -> R.string.meter_db_field_region
}

@Composable
private fun ImportProgressBar(progress: MeterImportProgress, onCancel: () -> Unit) {
  Column(Modifier.fillMaxWidth().sunContentWidth().padding(horizontal = Sun.Gutter, vertical = Sun.S8)) {
    Row(verticalAlignment = Alignment.CenterVertically) {
      Text(
        stringResource(R.string.meter_db_importing_progress, progress.fileIndex, progress.fileCount, progress.rows),
        style = SunType.Body,
        modifier = Modifier.weight(1f),
      )
      SunTextButton(onClick = onCancel) { Text(stringResource(R.string.meter_db_cancel)) }
    }
    LinearProgressIndicator(Modifier.fillMaxWidth())
    Text(stringResource(R.string.meter_db_importing_keep_open), style = SunType.Caption, color = MaterialTheme.colorScheme.onSurfaceVariant)
  }
}

@Composable
private fun ErrorBanner(error: MeterError, onDismiss: () -> Unit) {
  val text = when (error.kind) {
    MeterError.Kind.TOO_LARGE -> stringResource(R.string.meter_db_error_too_large)
    MeterError.Kind.EMPTY -> stringResource(R.string.meter_db_error_empty)
    MeterError.Kind.UNREADABLE -> stringResource(R.string.meter_db_error_unreadable)
    MeterError.Kind.NO_SPACE -> stringResource(R.string.meter_db_error_no_space)
    MeterError.Kind.NOT_XLSX -> stringResource(R.string.meter_db_error_not_xlsx)
    MeterError.Kind.IMPORT -> stringResource(R.string.meter_db_error_import, error.detail)
    MeterError.Kind.SEARCH -> stringResource(R.string.meter_db_error_search, error.detail)
    MeterError.Kind.EXPORT -> stringResource(R.string.meter_db_error_export, error.detail)
    MeterError.Kind.OTHER -> stringResource(R.string.meter_db_error, error.detail)
  }
  Row(
    Modifier.fillMaxWidth().sunContentWidth().padding(horizontal = Sun.Gutter, vertical = Sun.S4),
    verticalAlignment = Alignment.CenterVertically,
  ) {
    Text(text, style = SunType.Body, color = MaterialTheme.colorScheme.error, modifier = Modifier.weight(1f))
    IconButton(onClick = onDismiss) { Icon(Icons.Rounded.Close, contentDescription = stringResource(R.string.meter_db_dismiss)) }
  }
}

// ---------------------------------------------------------------- Search

private fun LazyListScope.searchSection(state: MeterDatabaseUiState, viewModel: MeterDatabaseViewModel, onImport: () -> Unit) {
  if (state.imports.isEmpty() && state.importing == null) {
    item { EmptyDatabaseCard(onImport) }
    return
  }
  item { SearchForm(state, viewModel) }
  if (state.searching) item { LinearProgressIndicator(Modifier.fillMaxWidth()) }
  if (state.hasSearched && !state.searching) {
    val visible = state.visibleResults
    item { ResultsToolbar(state, visible, viewModel) }
    if (visible.isEmpty()) {
      item { Text(stringResource(R.string.meter_db_no_matches), style = SunType.Body, color = MaterialTheme.colorScheme.onSurfaceVariant) }
    }
    items(visible, key = { it.rowId }) { RecordCard(it) }
  }
}

@Composable
private fun EmptyDatabaseCard(onImport: () -> Unit) {
  SunCard(Modifier.fillMaxWidth()) {
    Column(Modifier.fillMaxWidth().padding(Sun.S16), verticalArrangement = Arrangement.spacedBy(Sun.S12)) {
      Text(stringResource(R.string.meter_db_import_title), style = SunType.Label)
      Text(stringResource(R.string.meter_db_intro), style = SunType.Body, color = MaterialTheme.colorScheme.onSurfaceVariant)
      Text(stringResource(R.string.meter_db_import_hint), style = SunType.Body, color = MaterialTheme.colorScheme.onSurfaceVariant)
      SunButton(onClick = onImport, modifier = Modifier.fillMaxWidth()) {
        Icon(Icons.Rounded.FileOpen, contentDescription = null)
        Spacer(Modifier.width(Sun.S8))
        Text(stringResource(R.string.meter_db_choose_file))
      }
    }
  }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun SearchForm(state: MeterDatabaseUiState, viewModel: MeterDatabaseViewModel) {
  var text by rememberSaveable { mutableStateOf("") }
  var fieldKey by rememberSaveable { mutableStateOf<String?>(MeterField.METER.key) }
  var column by rememberSaveable { mutableStateOf<String?>(null) }
  var modeName by rememberSaveable { mutableStateOf(MeterMatchMode.EXACT.name) }
  var importId by rememberSaveable { mutableStateOf<Long?>(null) }
  val field = MeterField.fromKey(fieldKey)
  val mode = MeterMatchMode.valueOf(modeName)
  val run = { viewModel.search(text, if (column == null) field else null, column, mode, importId) }

  SunCard(Modifier.fillMaxWidth()) {
    Column(Modifier.fillMaxWidth().padding(Sun.S16), verticalArrangement = Arrangement.spacedBy(Sun.S8)) {
      OutlinedTextField(
        value = text,
        onValueChange = { text = it },
        modifier = Modifier.fillMaxWidth(),
        label = { Text(stringResource(R.string.meter_db_value_label)) },
        singleLine = true,
        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
        keyboardActions = KeyboardActions(onSearch = { run() }),
      )
      Text(stringResource(R.string.meter_db_search_in), style = SunType.CaptionBold)
      FlowRow(horizontalArrangement = Arrangement.spacedBy(Sun.S8)) {
        for (f in listOf(null) + MeterField.entries) {
          FilterChip(
            selected = column == null && field == f,
            onClick = {
              fieldKey = f?.key
              column = null
              // Names and addresses are found by their words; numbers by their exact value.
              modeName = if (f == MeterField.CUSTOMER || f == MeterField.ADDRESS) MeterMatchMode.CONTAINS.name else MeterMatchMode.EXACT.name
            },
            label = { Text(stringResource(fieldLabel(f))) },
          )
        }
        ColumnPicker(state.columns, column) { column = it }
      }
      Text(stringResource(R.string.meter_db_match_how), style = SunType.CaptionBold)
      FlowRow(horizontalArrangement = Arrangement.spacedBy(Sun.S8)) {
        for (m in MeterMatchMode.entries) {
          FilterChip(selected = mode == m, onClick = { modeName = m.name }, label = { Text(stringResource(modeLabel(m))) })
        }
      }
      FilePicker(state.imports, importId, allowAll = true, label = R.string.meter_db_in_file) { importId = it }
      SunButton(onClick = run, modifier = Modifier.fillMaxWidth(), enabled = !state.searching && text.isNotBlank()) {
        Icon(Icons.Rounded.Search, contentDescription = null)
        Spacer(Modifier.width(Sun.S8))
        Text(stringResource(R.string.meter_db_search_action))
      }
    }
  }
}

@Composable
private fun ColumnPicker(columns: List<String>, selected: String?, onSelect: (String?) -> Unit) {
  var open by remember { mutableStateOf(false) }
  Box {
    FilterChip(
      selected = selected != null,
      onClick = { open = true },
      label = { Text(selected ?: stringResource(R.string.meter_db_field_column)) },
    )
    DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
      if (columns.isEmpty()) {
        DropdownMenuItem(text = { Text(stringResource(R.string.meter_db_no_columns)) }, onClick = { open = false })
      }
      for (c in columns) {
        DropdownMenuItem(text = { Text(c) }, onClick = {
          onSelect(c)
          open = false
        })
      }
    }
  }
}

@Composable
private fun FilePicker(imports: List<MeterImportInfo>, selected: Long?, allowAll: Boolean, label: Int, onSelect: (Long?) -> Unit) {
  var open by remember { mutableStateOf(false) }
  val name = imports.firstOrNull { it.id == selected }?.sourceName ?: stringResource(R.string.meter_db_all_files)
  Box {
    SunOutlinedButton(onClick = { open = true }, modifier = Modifier.fillMaxWidth()) {
      Text(stringResource(label, name))
    }
    DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
      if (allowAll) {
        DropdownMenuItem(text = { Text(stringResource(R.string.meter_db_all_files)) }, onClick = {
          onSelect(null)
          open = false
        })
      }
      for (f in imports) {
        DropdownMenuItem(text = { Text(f.sourceName) }, onClick = {
          onSelect(f.id)
          open = false
        })
      }
    }
  }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ResultsToolbar(state: MeterDatabaseUiState, visible: List<MeterRowRecord>, viewModel: MeterDatabaseViewModel) {
  Column(verticalArrangement = Arrangement.spacedBy(Sun.S8)) {
    Text(
      stringResource(if (state.resultsTruncated) R.string.meter_db_match_count_more else R.string.meter_db_match_count, visible.size),
      style = SunType.Label,
    )
    if (state.results.isNotEmpty()) {
      OutlinedTextField(
        value = state.filter,
        onValueChange = viewModel::setFilter,
        modifier = Modifier.fillMaxWidth(),
        label = { Text(stringResource(R.string.meter_db_filter_label)) },
        singleLine = true,
      )
      Text(stringResource(R.string.meter_db_sort_by), style = SunType.CaptionBold)
      FlowRow(horizontalArrangement = Arrangement.spacedBy(Sun.S8)) {
        for (s in MeterSort.entries) {
          FilterChip(selected = state.sort == s, onClick = { viewModel.setSort(s) }, label = { Text(stringResource(sortLabel(s))) })
        }
      }
      ExportBar(visible, state.busy, state.exported, viewModel)
    }
  }
}

@Composable
private fun RecordCard(record: MeterRowRecord) {
  SunCard(Modifier.fillMaxWidth()) {
    Column(Modifier.fillMaxWidth().padding(Sun.S12), verticalArrangement = Arrangement.spacedBy(Sun.S4)) {
      Text(
        stringResource(R.string.meter_db_record_location, record.sourceName, record.sheetName, record.rowNumber),
        style = SunType.CaptionBold,
        color = MaterialTheme.colorScheme.primary,
      )
      HorizontalDivider()
      for (cell in record.cells) {
        Row(Modifier.fillMaxWidth()) {
          Text(
            stringResource(R.string.meter_db_cell_name, cell.columnName.ifBlank { cell.cellAddress }, cell.cellAddress),
            style = SunType.Caption,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.weight(0.42f),
          )
          Text(cell.value, style = SunType.Body, modifier = Modifier.weight(0.58f))
        }
      }
    }
  }
}

// ---------------------------------------------------------------- Export and print

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ExportBar(records: List<MeterRowRecord>, busy: Boolean, exported: Boolean, viewModel: MeterDatabaseViewModel) {
  val context = LocalContext.current
  val labels = exportLabels()
  val title = stringResource(R.string.meter_db_report_title)
  val printer = remember { PrintHolder() }
  // One "save as" launcher per format: the document provider names and types the file from the MIME type.
  val savers = MeterExportFormat.entries.associateWith { format ->
    rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument(format.mime)) { uri ->
      if (uri != null) viewModel.export(uri, format, title, records, labels, DateFormat.getDateTimeInstance().format(Date()))
    }
  }
  val fileName = stringResource(R.string.meter_db_export_file_name)
  Text(stringResource(R.string.meter_db_export_title), style = SunType.CaptionBold)
  FlowRow(horizontalArrangement = Arrangement.spacedBy(Sun.S8)) {
    for ((format, label) in listOf(
      MeterExportFormat.XLSX to R.string.meter_db_export_excel,
      MeterExportFormat.DOCX to R.string.meter_db_export_word,
      MeterExportFormat.CSV to R.string.meter_db_export_csv,
    )) {
      SunOutlinedButton(onClick = { savers.getValue(format).launch("$fileName.${format.extension}") }, enabled = !busy && records.isNotEmpty()) { Text(stringResource(label)) }
    }
    SunOutlinedButton(onClick = {
      printer.print(context, title, MeterExport.html(title, records, labels, DateFormat.getDateTimeInstance().format(Date())))
    }, enabled = records.isNotEmpty()) {
      Icon(Icons.Rounded.Print, contentDescription = null)
      Spacer(Modifier.width(Sun.S8))
      Text(stringResource(R.string.meter_db_export_pdf))
    }
  }
  if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
  if (exported) Text(stringResource(R.string.meter_db_export_done), style = SunType.Body, color = MaterialTheme.colorScheme.primary)
}

@Composable
private fun exportLabels(): MeterExportLabels = MeterExportLabels(
  file = stringResource(R.string.meter_db_col_file),
  sheet = stringResource(R.string.meter_db_col_sheet),
  row = stringResource(R.string.meter_db_col_row),
  generated = stringResource(R.string.meter_db_generated),
  records = stringResource(R.string.meter_db_records),
  rtl = LocalLayoutDirection.current == LayoutDirection.Rtl,
)

/**
 * Prints through Android's print dialog, which offers "Save as PDF" as well as printers. The WebView renders Arabic and mixed
 * text correctly; it is kept here until printing has started (a collected WebView cancels the job).
 */
private class PrintHolder {
  private var webView: WebView? = null

  fun print(context: Context, title: String, html: String) {
    val view = WebView(context)
    webView = view
    view.webViewClient = object : WebViewClient() {
      override fun onPageFinished(page: WebView, url: String?) {
        val manager = context.getSystemService(Context.PRINT_SERVICE) as PrintManager
        val attributes = PrintAttributes.Builder().setMediaSize(PrintAttributes.MediaSize.ISO_A4).build()
        manager.print(title, page.createPrintDocumentAdapter(title), attributes)
      }
    }
    view.loadDataWithBaseURL(null, html, "text/html", "utf-8", null)
  }
}

// ---------------------------------------------------------------- Files

private fun LazyListScope.filesSection(state: MeterDatabaseUiState, viewModel: MeterDatabaseViewModel, onImport: () -> Unit) {
  item {
    SunButton(onClick = onImport, modifier = Modifier.fillMaxWidth(), enabled = state.importing == null) {
      Icon(Icons.Rounded.FileOpen, contentDescription = null)
      Spacer(Modifier.width(Sun.S8))
      Text(stringResource(R.string.meter_db_choose_file))
    }
  }
  item { Text(stringResource(R.string.meter_db_import_hint), style = SunType.Caption, color = MaterialTheme.colorScheme.onSurfaceVariant) }
  for (result in state.lastImports) {
    item {
      Text(
        stringResource(
          if (result.complete) R.string.meter_db_import_complete else R.string.meter_db_import_partial,
          result.sourceName,
          result.rowCount,
          result.cellCount,
        ),
        style = SunType.Body,
        color = if (result.complete) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.error,
      )
    }
  }
  if (state.imports.isEmpty()) {
    item { Text(stringResource(R.string.meter_db_no_files), style = SunType.Body, color = MaterialTheme.colorScheme.onSurfaceVariant) }
  }
  items(state.imports, key = { it.id }) { info -> ImportCard(info, state.busy, onDelete = { viewModel.deleteImport(info.id) }) }
}

@Composable
private fun ImportCard(info: MeterImportInfo, busy: Boolean, onDelete: () -> Unit) {
  var confirm by remember { mutableStateOf(false) }
  SunCard(Modifier.fillMaxWidth()) {
    Row(Modifier.fillMaxWidth().padding(Sun.S12), verticalAlignment = Alignment.CenterVertically) {
      Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(Sun.S4)) {
        Text(info.sourceName, style = SunType.Label)
        Text(
          stringResource(R.string.meter_db_file_summary, info.sheetCount, info.rowCount, DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT).format(Date(info.importedAtMs))),
          style = SunType.Caption,
          color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        if (!info.complete) Text(stringResource(R.string.meter_db_file_partial), style = SunType.Caption, color = MaterialTheme.colorScheme.error)
      }
      IconButton(onClick = { confirm = true }, enabled = !busy) {
        Icon(Icons.Rounded.Delete, contentDescription = stringResource(R.string.meter_db_delete_file))
      }
    }
  }
  if (confirm) {
    AlertDialog(
      onDismissRequest = { confirm = false },
      title = { Text(stringResource(R.string.meter_db_delete_title)) },
      text = { Text(stringResource(R.string.meter_db_delete_body, info.sourceName)) },
      confirmButton = {
        TextButton(onClick = {
          confirm = false
          onDelete()
        }) { Text(stringResource(R.string.meter_db_delete_file)) }
      },
      dismissButton = { TextButton(onClick = { confirm = false }) { Text(stringResource(R.string.meter_db_cancel)) } },
    )
  }
}

// ---------------------------------------------------------------- Duplicates

@OptIn(ExperimentalLayoutApi::class)
private fun LazyListScope.duplicatesSection(state: MeterDatabaseUiState, viewModel: MeterDatabaseViewModel) {
  item {
    var fieldKey by rememberSaveable { mutableStateOf(MeterField.METER.key) }
    var importId by rememberSaveable { mutableStateOf<Long?>(null) }
    SunCard(Modifier.fillMaxWidth()) {
      Column(Modifier.fillMaxWidth().padding(Sun.S16), verticalArrangement = Arrangement.spacedBy(Sun.S8)) {
        Text(stringResource(R.string.meter_db_duplicates_hint), style = SunType.Body, color = MaterialTheme.colorScheme.onSurfaceVariant)
        FlowRow(horizontalArrangement = Arrangement.spacedBy(Sun.S8)) {
          for (f in MeterField.entries) {
            FilterChip(selected = fieldKey == f.key, onClick = { fieldKey = f.key }, label = { Text(stringResource(fieldLabel(f))) })
          }
        }
        FilePicker(state.imports, importId, allowAll = true, label = R.string.meter_db_in_file) { importId = it }
        SunButton(
          onClick = { viewModel.findDuplicates(MeterField.fromKey(fieldKey) ?: MeterField.METER, importId) },
          modifier = Modifier.fillMaxWidth(),
          enabled = !state.busy && state.imports.isNotEmpty(),
        ) { Text(stringResource(R.string.meter_db_duplicates_action)) }
        if (state.busy) LinearProgressIndicator(Modifier.fillMaxWidth())
      }
    }
  }
  val report = state.duplicates ?: return
  item {
    Text(
      if (report.totalGroups == 0) stringResource(R.string.meter_db_duplicates_none)
      else stringResource(R.string.meter_db_duplicates_count, report.totalGroups, report.groups.size),
      style = SunType.Label,
    )
  }
  items(report.groups, key = { "dup-" + it.value + "-" + (it.rows.firstOrNull()?.rowId ?: 0) }) { group ->
    SunCard(Modifier.fillMaxWidth()) {
      Column(Modifier.fillMaxWidth().padding(Sun.S12), verticalArrangement = Arrangement.spacedBy(Sun.S4)) {
        Text(stringResource(R.string.meter_db_duplicate_value, group.value, group.rows.size), style = SunType.Label)
        if (group.conflicts.isEmpty()) {
          Text(stringResource(R.string.meter_db_duplicate_same), style = SunType.Caption, color = MaterialTheme.colorScheme.onSurfaceVariant)
        } else {
          Text(
            stringResource(R.string.meter_db_duplicate_conflicts, group.conflicts.map { stringResource(fieldLabel(it)) }.joinToString(" · ")),
            style = SunType.CaptionBold,
            color = MaterialTheme.colorScheme.error,
          )
        }
        HorizontalDivider()
        for (r in group.rows) RowSummary(r, group.conflicts)
      }
    }
  }
}

/** One line per record: where it is, then the values of the standard fields (the conflicting ones first). */
@Composable
private fun RowSummary(record: MeterRowRecord, highlight: List<MeterField>) {
  Column(Modifier.fillMaxWidth().padding(vertical = Sun.S4)) {
    Text(
      stringResource(R.string.meter_db_record_location, record.sourceName, record.sheetName, record.rowNumber),
      style = SunType.Caption,
      color = MaterialTheme.colorScheme.primary,
    )
    val fields = highlight + MeterField.entries.filter { it !in highlight }
    for (f in fields) {
      val v = record.valueOf(f) ?: continue
      Text(
        stringResource(R.string.meter_db_cell_value, stringResource(fieldLabel(f)), v),
        style = if (f in highlight) SunType.CaptionBold else SunType.Caption,
      )
    }
  }
}

// ---------------------------------------------------------------- Compare

@OptIn(ExperimentalLayoutApi::class)
private fun LazyListScope.compareSection(state: MeterDatabaseUiState, viewModel: MeterDatabaseViewModel) {
  item {
    var first by rememberSaveable { mutableStateOf<Long?>(null) }
    var second by rememberSaveable { mutableStateOf<Long?>(null) }
    var fieldKey by rememberSaveable { mutableStateOf(MeterField.METER.key) }
    SunCard(Modifier.fillMaxWidth()) {
      Column(Modifier.fillMaxWidth().padding(Sun.S16), verticalArrangement = Arrangement.spacedBy(Sun.S8)) {
        Text(stringResource(R.string.meter_db_compare_hint), style = SunType.Body, color = MaterialTheme.colorScheme.onSurfaceVariant)
        if (state.imports.size < 2) {
          Text(stringResource(R.string.meter_db_compare_need_two), style = SunType.Body, color = MaterialTheme.colorScheme.error)
        }
        FilePicker(state.imports, first, allowAll = false, label = R.string.meter_db_compare_first) { first = it }
        FilePicker(state.imports, second, allowAll = false, label = R.string.meter_db_compare_second) { second = it }
        Text(stringResource(R.string.meter_db_compare_by), style = SunType.CaptionBold)
        FlowRow(horizontalArrangement = Arrangement.spacedBy(Sun.S8)) {
          for (f in listOf(MeterField.METER, MeterField.CONTRACT, MeterField.CUSTOMER)) {
            FilterChip(selected = fieldKey == f.key, onClick = { fieldKey = f.key }, label = { Text(stringResource(fieldLabel(f))) })
          }
        }
        val a = first
        val b = second
        SunButton(
          onClick = { if (a != null && b != null) viewModel.compare(a, b, MeterField.fromKey(fieldKey) ?: MeterField.METER) },
          modifier = Modifier.fillMaxWidth(),
          enabled = !state.busy && a != null && b != null && a != b,
        ) { Text(stringResource(R.string.meter_db_compare_action)) }
        if (state.busy) LinearProgressIndicator(Modifier.fillMaxWidth())
      }
    }
  }
  val report = state.comparison ?: return
  item {
    SunCard(Modifier.fillMaxWidth()) {
      Column(Modifier.fillMaxWidth().padding(Sun.S16), verticalArrangement = Arrangement.spacedBy(Sun.S4)) {
        Text(stringResource(R.string.meter_db_compare_only_first, report.onlyInFirst), style = SunType.Body)
        Text(stringResource(R.string.meter_db_compare_only_second, report.onlyInSecond), style = SunType.Body)
        Text(stringResource(R.string.meter_db_compare_changed, report.changed), style = SunType.Label, color = MaterialTheme.colorScheme.error)
        Text(stringResource(R.string.meter_db_compare_unchanged, report.unchanged), style = SunType.Body)
      }
    }
  }
  if (report.changedSamples.isNotEmpty()) {
    item { Text(stringResource(R.string.meter_db_compare_changed_title), style = SunType.Label) }
    items(report.changedSamples, key = { "chg-" + it.before.rowId + "-" + it.after.rowId }) { change ->
      SunCard(Modifier.fillMaxWidth()) {
        Column(Modifier.fillMaxWidth().padding(Sun.S12), verticalArrangement = Arrangement.spacedBy(Sun.S4)) {
          Text(
            stringResource(R.string.meter_db_duplicate_conflicts, change.fields.map { stringResource(fieldLabel(it)) }.joinToString(" · ")),
            style = SunType.CaptionBold,
            color = MaterialTheme.colorScheme.error,
          )
          RowSummary(change.before, change.fields)
          HorizontalDivider()
          RowSummary(change.after, change.fields)
        }
      }
    }
  }
  if (report.onlyInFirstSamples.isNotEmpty()) {
    item { Text(stringResource(R.string.meter_db_compare_only_first_title), style = SunType.Label) }
    items(report.onlyInFirstSamples, key = { "a-" + it.rowId }) { RecordCard(it) }
  }
  if (report.onlyInSecondSamples.isNotEmpty()) {
    item { Text(stringResource(R.string.meter_db_compare_only_second_title), style = SunType.Label) }
    items(report.onlyInSecondSamples, key = { "b-" + it.rowId }) { RecordCard(it) }
  }
}
