package ma.amin.aisearch.ui

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.verticalScroll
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
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.Send
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.ArrowDownward
import androidx.compose.material.icons.rounded.ArrowUpward
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Delete
import androidx.compose.material.icons.rounded.Folder
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material.icons.rounded.Tune
import androidx.compose.material.icons.rounded.ViewAgenda
import androidx.compose.material.icons.rounded.ViewList
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import ma.amin.aisearch.R
import ma.amin.aisearch.core.data.Answer
import ma.amin.aisearch.core.data.ColumnInfo
import ma.amin.aisearch.core.data.ColumnRef
import ma.amin.aisearch.core.data.MeterField
import ma.amin.aisearch.data.ImportRefused
import java.text.DateFormat
import java.util.Date

@Composable
fun AminRoot(vm: AppViewModel) {
  val state by vm.state.collectAsStateWithLifecycle()
  val imports by vm.imports.collectAsStateWithLifecycle()
  val snackbar = remember { SnackbarHostState() }
  val context = LocalContext.current
  val message = state.message
  LaunchedEffect(message?.id) {
    if (message != null) {
      snackbar.showSnackbar(context.getString(message.res, *message.args.toTypedArray()))
      vm.consumeMessage()
    }
  }
  Scaffold(
    snackbarHost = { SnackbarHost(snackbar) },
    bottomBar = {
      NavigationBar {
        for ((tab, label, icon) in listOf(
          Triple(Tab.ASK, R.string.tab_ask, Icons.AutoMirrored.Rounded.Send),
          Triple(Tab.DATA, R.string.tab_data, Icons.Rounded.ViewList),
          Triple(Tab.FILES, R.string.tab_files, Icons.Rounded.Folder),
          Triple(Tab.TOOLS, R.string.tab_tools, Icons.Rounded.Tune),
        )) {
          NavigationBarItem(
            selected = state.tab == tab, onClick = { vm.showTab(tab) },
            icon = { Icon(icon, contentDescription = null) }, label = { Text(stringResource(label)) },
          )
        }
      }
    },
  ) { padding ->
    Box(Modifier.padding(padding).fillMaxSize()) {
      when (state.tab) {
        Tab.ASK -> AskScreen(vm, state)
        Tab.DATA -> DataScreen(vm, state)
        Tab.FILES -> FilesScreen(vm, state, imports)
        Tab.TOOLS -> ToolsScreen(vm, state)
      }
    }
  }
  state.detail?.let { RecordDetailDialog(it) { vm.showDetail(null) } }
}

// ---------------------------------------------------------------- Ask

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun AskScreen(vm: AppViewModel, state: UiState) {
  var text by rememberSaveable { mutableStateOf("") }
  val list = rememberLazyListState()
  LaunchedEffect(state.chat.size) { if (state.chat.isNotEmpty()) list.animateScrollToItem(state.chat.lastIndex) }
  fun send() {
    if (text.isBlank()) return
    vm.ask(text)
    text = ""
  }
  Column(Modifier.fillMaxSize()) {
    Header(stringResource(R.string.app_name), state)
    if (state.imports.isEmpty()) {
      EmptyMessage(stringResource(R.string.no_files_hint), Modifier.weight(1f))
    } else if (state.chat.isEmpty()) {
      Column(Modifier.weight(1f).padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Text(stringResource(R.string.ask_intro), style = MaterialTheme.typography.bodyLarge)
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
          for (ex in listOf(R.string.example_1, R.string.example_2, R.string.example_3, R.string.example_4)) {
            val s = stringResource(ex)
            AssistChip(onClick = { vm.ask(s) }, label = { Text(s) })
          }
        }
      }
    } else {
      LazyColumn(
        Modifier.weight(1f), state = list, contentPadding = PaddingValues(12.dp), verticalArrangement = Arrangement.spacedBy(12.dp),
      ) {
        items(state.chat, key = { it.id }) { entry -> ChatItem(vm, state, entry) }
      }
    }
    Row(Modifier.fillMaxWidth().padding(10.dp), verticalAlignment = Alignment.CenterVertically) {
      OutlinedTextField(
        value = text, onValueChange = { text = it }, modifier = Modifier.weight(1f),
        placeholder = { Text(stringResource(R.string.ask_hint)) }, maxLines = 3,
        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Send), keyboardActions = KeyboardActions(onSend = { send() }),
        enabled = state.imports.isNotEmpty(),
      )
      IconButton(onClick = { send() }, enabled = text.isNotBlank()) {
        Icon(Icons.AutoMirrored.Rounded.Send, contentDescription = stringResource(R.string.send), tint = MaterialTheme.colorScheme.primary)
      }
    }
  }
}

@Composable
private fun Header(title: String, state: UiState) {
  Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp), verticalAlignment = Alignment.CenterVertically) {
    Column(Modifier.weight(1f)) {
      Text(title, style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
      if (state.imports.isNotEmpty()) {
        val rows = state.imports.filter { state.selected.isEmpty() || it.id in state.selected }.sumOf { it.rowCount }
        Text(
          stringResource(R.string.header_summary, state.imports.size, rows), style = MaterialTheme.typography.bodySmall,
          color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
      }
    }
  }
}

@Composable
private fun ChatItem(vm: AppViewModel, state: UiState, entry: ChatEntry) {
  Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
    Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.CenterEnd) {
      Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.primaryContainer)) {
        Text(entry.text, Modifier.padding(horizontal = 14.dp, vertical = 10.dp), color = MaterialTheme.colorScheme.onPrimaryContainer)
      }
    }
    val answer = entry.answer
    when {
      entry.loading && answer == null -> CircularProgressIndicator(Modifier.size(24.dp), strokeWidth = 2.dp)
      entry.failed && answer == null -> Text(stringResource(R.string.error_generic, ""), color = MaterialTheme.colorScheme.error)
      answer != null -> AnswerView(vm, state, entry, answer)
    }
  }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun AnswerView(vm: AppViewModel, state: UiState, entry: ChatEntry, answer: Answer) {
  val q = answer.question
  val columns = state.columns
  Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
    if (q.conditions.isNotEmpty()) {
      Text(stringResource(R.string.understood), style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.outline)
      FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        for (c in q.conditions) {
          AssistChip(
            onClick = { vm.dropCondition(entry.id, c) }, label = { Text(describe(c, columns)) },
            trailingIcon = { Icon(Icons.Rounded.Close, contentDescription = stringResource(R.string.remove), Modifier.size(16.dp)) },
          )
        }
      }
    }
    val relaxed = (answer as? Answer.Records)?.relaxed == true || (answer as? Answer.Count)?.relaxed == true
    if (relaxed) Text(stringResource(R.string.relaxed_note), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.tertiary)
    when (answer) {
      is Answer.Count -> BigNumber(answer.count.toString(), stringResource(R.string.records))
      is Answer.Aggregate -> BigNumber(
        answer.result.value?.let { formatNumber(it) } ?: "—",
        stringResource(if (answer.result.fn.name == "AVG") R.string.average_of else R.string.sum_of, columnLabel(answer.result.column, columns)),
      )
      is Answer.Groups -> {
        Text(stringResource(R.string.groups_summary, answer.report.totalGroups, answer.report.totalRows), style = MaterialTheme.typography.labelLarge)
        val max = answer.report.groups.maxOfOrNull { it.count }?.coerceAtLeast(1) ?: 1
        for (g in answer.report.groups.take(30)) {
          Column {
            Row {
              Text(g.value, Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis)
              Text(g.count.toString(), fontWeight = FontWeight.Bold)
            }
            LinearProgressIndicator(progress = { g.count.toFloat() / max }, Modifier.fillMaxWidth())
          }
        }
        if (answer.report.groups.size > 30) Text(stringResource(R.string.and_more, answer.report.groups.size - 30), style = MaterialTheme.typography.bodySmall)
      }
      is Answer.Duplicates -> {
        Text(stringResource(R.string.dups_summary, answer.result.totalGroups, answer.result.totalRows), style = MaterialTheme.typography.labelLarge)
        for (g in answer.result.groups.take(20)) DuplicateGroupCard(g, state)
      }
      is Answer.Records -> {
        Text(
          if (q.limit != null) stringResource(R.string.showing_n, answer.page.rows.size)
          else stringResource(R.string.matches_total, answer.page.total),
          style = MaterialTheme.typography.labelLarge,
        )
        if (answer.page.total == 0) Text(stringResource(R.string.no_matches), color = MaterialTheme.colorScheme.onSurfaceVariant)
        for (r in answer.page.rows.take(5)) RecordCard(r, q.show, columns, onClick = { vm.showDetail(r) })
        if (answer.page.rows.size > 5) {
          Text(stringResource(R.string.and_more, answer.page.total - 5), style = MaterialTheme.typography.bodySmall)
        }
        if (answer.page.total > 0) {
          Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(onClick = { vm.openInTable(q) }) { Text(stringResource(R.string.open_table)) }
            ExportButton(vm, entry.text, state.exporting) { vm.answerExport(entry.text, answer) }
          }
        }
      }
    }
  }
}

@Composable
private fun BigNumber(value: String, label: String) {
  Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.tertiaryContainer)) {
    Column(Modifier.fillMaxWidth().padding(16.dp)) {
      Text(value, style = MaterialTheme.typography.displaySmall, fontWeight = FontWeight.Bold, color = MaterialTheme.colorScheme.onTertiaryContainer)
      Text(label, color = MaterialTheme.colorScheme.onTertiaryContainer)
    }
  }
}

@Composable
private fun DuplicateGroupCard(g: ma.amin.aisearch.core.data.DuplicateGroup, state: UiState) {
  Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLowest), border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)) {
    Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
      Text("${g.value}  ×${g.count}", fontWeight = FontWeight.Bold)
      if (g.differingColumns.isNotEmpty()) {
        Text(stringResource(R.string.differs_in, g.differingColumns.joinToString("، ")), color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
      }
      for (r in g.rows.take(5)) {
        Text(
          stringResource(R.string.source_line, r.sourceName, r.sheetName, r.rowNumber), style = MaterialTheme.typography.labelSmall,
          color = MaterialTheme.colorScheme.outline,
        )
        Text(r.cells.filter { it.value.isNotBlank() }.take(4).joinToString(" · ") { it.value }, style = MaterialTheme.typography.bodySmall)
      }
    }
  }
}

fun formatNumber(v: Double): String = if (v == Math.floor(v) && Math.abs(v) < 1e15) v.toLong().toString() else "%.2f".format(v)

// ---------------------------------------------------------------- Data

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun DataScreen(vm: AppViewModel, state: UiState) {
  var text by rememberSaveable { mutableStateOf("") }
  var showColumns by remember { mutableStateOf(false) }
  var showFilter by remember { mutableStateOf(false) }
  val d = state.data
  val list = rememberLazyListState()
  val atEnd = remember { androidx.compose.runtime.derivedStateOf { val l = list.layoutInfo; l.visibleItemsInfo.lastOrNull()?.index?.let { it >= l.totalItemsCount - 5 } == true } }
  LaunchedEffect(atEnd.value) { if (atEnd.value) vm.loadMore() }
  Column(Modifier.fillMaxSize()) {
    Row(Modifier.fillMaxWidth().padding(10.dp), verticalAlignment = Alignment.CenterVertically) {
      OutlinedTextField(
        value = text, onValueChange = { text = it }, modifier = Modifier.weight(1f), singleLine = true,
        placeholder = { Text(stringResource(R.string.data_search_hint)) },
        leadingIcon = { Icon(Icons.Rounded.Search, contentDescription = null) },
        trailingIcon = { if (text.isNotEmpty()) IconButton(onClick = { text = ""; vm.searchData("") }) { Icon(Icons.Rounded.Close, contentDescription = stringResource(R.string.clear)) } },
        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search), keyboardActions = KeyboardActions(onSearch = { vm.searchData(text) }),
      )
    }
    Row(Modifier.fillMaxWidth().padding(horizontal = 10.dp), horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
      Text(stringResource(R.string.matches_total, d.total), Modifier.weight(1f), style = MaterialTheme.typography.labelLarge)
      IconButton(onClick = { vm.setMode(if (d.mode == ViewMode.TABLE) ViewMode.CARDS else ViewMode.TABLE) }) {
        Icon(if (d.mode == ViewMode.TABLE) Icons.Rounded.ViewAgenda else Icons.Rounded.ViewList, contentDescription = stringResource(R.string.toggle_view))
      }
      IconButton(onClick = { showColumns = true }) { Icon(Icons.Rounded.Tune, contentDescription = stringResource(R.string.choose_columns)) }
      TextButton(onClick = { showFilter = true }) { Icon(Icons.Rounded.Add, null); Text(stringResource(R.string.add_filter)) }
      ExportButton(vm, stringResource(R.string.tab_data), state.exporting) { vm.dataExport("data") }
    }
    if (d.conditions.isNotEmpty()) {
      FlowRow(Modifier.padding(horizontal = 10.dp), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        for (c in d.conditions) AssistChip(
          onClick = { vm.removeCondition(c) }, label = { Text(describe(c, state.columns)) },
          trailingIcon = { Icon(Icons.Rounded.Close, null, Modifier.size(16.dp)) },
        )
      }
    }
    if (state.imports.isEmpty()) {
      EmptyMessage(stringResource(R.string.no_files_hint))
    } else if (d.mode == ViewMode.TABLE) {
      TableView(vm, state, list)
    } else {
      LazyColumn(Modifier.fillMaxSize(), state = list, contentPadding = PaddingValues(10.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        items(d.rows, key = { it.rowId }) { r -> RecordCard(r, state.data.understood?.show.orEmpty(), state.columns, onClick = { vm.showDetail(r) }) }
        if (d.loading) item { Box(Modifier.fillMaxWidth().padding(16.dp), contentAlignment = Alignment.Center) { CircularProgressIndicator() } }
      }
    }
  }
  if (showColumns) ColumnsDialog(state, onDismiss = { showColumns = false }, onApply = { vm.setVisibleColumns(it); showColumns = false })
  if (showFilter) FilterDialog(state.columns, onDismiss = { showFilter = false }, onAdd = { vm.addCondition(it); showFilter = false })
}

@Composable
private fun TableView(vm: AppViewModel, state: UiState, list: androidx.compose.foundation.lazy.LazyListState) {
  val cols = state.shownColumns
  val scroll = rememberScrollState()
  val d = state.data
  val colWidth = 150.dp
  Column(Modifier.fillMaxSize()) {
    Row(Modifier.horizontalScroll(scroll).background(MaterialTheme.colorScheme.surfaceContainerHigh)) {
      for (c in cols) {
        val sort = d.sort.firstOrNull()?.takeIf { it.column == c.ref }
        Row(Modifier.width(colWidth).clickable { vm.sortBy(c.ref) }.padding(10.dp), verticalAlignment = Alignment.CenterVertically) {
          Text(c.name, Modifier.weight(1f, false), fontWeight = FontWeight.Bold, maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.labelLarge)
          if (sort != null) Icon(if (sort.descending) Icons.Rounded.ArrowDownward else Icons.Rounded.ArrowUpward, null, Modifier.size(14.dp))
        }
      }
    }
    LazyColumn(Modifier.fillMaxSize(), state = list) {
      items(d.rows, key = { it.rowId }) { r ->
        Row(Modifier.horizontalScroll(scroll).clickable { vm.showDetail(r) }) {
          for (c in cols) Text(r.valueFor(c.ref).orEmpty(), Modifier.width(colWidth).padding(10.dp), maxLines = 2, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodyMedium)
        }
        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))
      }
      if (d.loading) item { Box(Modifier.fillMaxWidth().padding(16.dp), contentAlignment = Alignment.Center) { CircularProgressIndicator() } }
    }
  }
}

@Composable
private fun ColumnsDialog(state: UiState, onDismiss: () -> Unit, onApply: (List<ColumnRef>) -> Unit) {
  var order by remember { mutableStateOf(state.shownColumns.map { it.ref }) }
  val hidden = state.columns.filter { it.ref !in order }
  AlertDialog(
    onDismissRequest = onDismiss, title = { Text(stringResource(R.string.choose_columns)) },
    text = {
      LazyColumn {
        itemsIndexed2(order) { i, ref ->
          Row(verticalAlignment = Alignment.CenterVertically) {
            Checkbox(checked = true, onCheckedChange = { order = order - ref })
            Text(columnLabel(ref, state.columns), Modifier.weight(1f))
            IconButton(onClick = { if (i > 0) order = order.toMutableList().also { it.add(i - 1, it.removeAt(i)) } }) { Icon(Icons.Rounded.ArrowUpward, stringResource(R.string.move_up)) }
            IconButton(onClick = { if (i < order.lastIndex) order = order.toMutableList().also { it.add(i + 1, it.removeAt(i)) } }) { Icon(Icons.Rounded.ArrowDownward, stringResource(R.string.move_down)) }
          }
        }
        items(hidden) { c ->
          Row(verticalAlignment = Alignment.CenterVertically) {
            Checkbox(checked = false, onCheckedChange = { order = order + c.ref })
            Text(c.name, Modifier.weight(1f), color = MaterialTheme.colorScheme.onSurfaceVariant)
          }
        }
      }
    },
    confirmButton = { TextButton(onClick = { onApply(order) }) { Text(stringResource(R.string.apply)) } },
    dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.cancel)) } },
  )
}

private inline fun <T> androidx.compose.foundation.lazy.LazyListScope.itemsIndexed2(list: List<T>, crossinline content: @Composable (Int, T) -> Unit) {
  items(list.size) { content(it, list[it]) }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun FilterDialog(columns: List<ColumnInfo>, onDismiss: () -> Unit, onAdd: (ma.amin.aisearch.core.data.Condition) -> Unit) {
  var column by remember { mutableStateOf<ColumnRef>(ColumnRef.ANY) }
  var op by remember { mutableStateOf(ma.amin.aisearch.core.data.CondOp.CONTAINS) }
  var value by remember { mutableStateOf("") }
  var value2 by remember { mutableStateOf("") }
  val ops = ma.amin.aisearch.core.data.CondOp.entries.filter { it != ma.amin.aisearch.core.data.CondOp.ANY_OF && it != ma.amin.aisearch.core.data.CondOp.CONTAINS_ANY }
  val needsValue = op != ma.amin.aisearch.core.data.CondOp.EMPTY && op != ma.amin.aisearch.core.data.CondOp.NOT_EMPTY
  AlertDialog(
    onDismissRequest = onDismiss, title = { Text(stringResource(R.string.add_filter)) },
    text = {
      Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(stringResource(R.string.column), style = MaterialTheme.typography.labelMedium)
        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
          FilterChip(selected = column.isAny, onClick = { column = ColumnRef.ANY }, label = { Text(stringResource(R.string.any_column)) })
          for (c in columns) FilterChip(selected = column == c.ref, onClick = { column = c.ref }, label = { Text(c.name) })
        }
        Text(stringResource(R.string.condition), style = MaterialTheme.typography.labelMedium)
        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
          for (o in ops) FilterChip(selected = op == o, onClick = { op = o }, label = { Text(stringResource(opLabel(o))) })
        }
        if (needsValue) OutlinedTextField(value, { value = it }, label = { Text(stringResource(R.string.value)) }, singleLine = true)
        if (op == ma.amin.aisearch.core.data.CondOp.BETWEEN) OutlinedTextField(value2, { value2 = it }, label = { Text(stringResource(R.string.value_to)) }, singleLine = true)
      }
    },
    confirmButton = {
      TextButton(
        onClick = { onAdd(ma.amin.aisearch.core.data.Condition(column, op, value.trim(), value2.trim())) },
        enabled = !needsValue || value.isNotBlank(),
      ) { Text(stringResource(R.string.apply)) }
    },
    dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.cancel)) } },
  )
}

private fun opLabel(o: ma.amin.aisearch.core.data.CondOp): Int = when (o) {
  ma.amin.aisearch.core.data.CondOp.EQUALS -> R.string.op_equals
  ma.amin.aisearch.core.data.CondOp.NOT_EQUALS -> R.string.op_not_equals
  ma.amin.aisearch.core.data.CondOp.CONTAINS -> R.string.op_contains
  ma.amin.aisearch.core.data.CondOp.NOT_CONTAINS -> R.string.op_not_contains
  ma.amin.aisearch.core.data.CondOp.STARTS_WITH -> R.string.op_starts
  ma.amin.aisearch.core.data.CondOp.ENDS_WITH -> R.string.op_ends
  ma.amin.aisearch.core.data.CondOp.GREATER -> R.string.op_greater
  ma.amin.aisearch.core.data.CondOp.GREATER_OR_EQUAL -> R.string.op_greater_eq
  ma.amin.aisearch.core.data.CondOp.LESS -> R.string.op_less
  ma.amin.aisearch.core.data.CondOp.LESS_OR_EQUAL -> R.string.op_less_eq
  ma.amin.aisearch.core.data.CondOp.BETWEEN -> R.string.op_between
  ma.amin.aisearch.core.data.CondOp.EMPTY -> R.string.op_empty
  ma.amin.aisearch.core.data.CondOp.NOT_EMPTY -> R.string.op_not_empty
  else -> R.string.op_equals
}

// ---------------------------------------------------------------- Files

@Composable
fun FilesScreen(vm: AppViewModel, state: UiState, imports: ma.amin.aisearch.data.ImportState) {
  val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris -> vm.importFiles(uris) }
  var deleting by remember { mutableStateOf<ma.amin.aisearch.core.data.MeterImportInfo?>(null) }
  val fmt = remember { DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT) }
  LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
    item {
      Text(stringResource(R.string.tab_files), style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
      Text(stringResource(R.string.files_intro), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
    item {
      val running = imports.running
      if (running == null) {
        Button(
          onClick = { picker.launch(arrayOf("application/vnd.openxmlformats-officedocument.spreadsheetml.sheet", "text/csv", "text/comma-separated-values", "text/plain", "application/octet-stream")) },
          Modifier.fillMaxWidth(),
        ) { Icon(Icons.Rounded.Add, null); Spacer(Modifier.width(8.dp)); Text(stringResource(R.string.add_files)) }
      } else {
        Card(Modifier.fillMaxWidth()) {
          Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(stringResource(R.string.importing), fontWeight = FontWeight.Bold)
            Text(stringResource(R.string.import_progress, running.fileIndex, running.fileCount, running.rows))
            LinearProgressIndicator(Modifier.fillMaxWidth())
            Text(stringResource(R.string.import_background), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            OutlinedButton(onClick = { vm.cancelImport() }) { Text(stringResource(R.string.cancel)) }
          }
        }
      }
    }
    imports.error?.let { e ->
      item {
        val msg = when ((e as? ImportRefused)?.reason) {
          ImportRefused.Reason.NO_SPACE -> stringResource(R.string.error_no_space)
          ImportRefused.Reason.EMPTY -> stringResource(R.string.error_empty)
          ImportRefused.Reason.UNSUPPORTED -> stringResource(R.string.error_xls)
          ImportRefused.Reason.UNREADABLE -> stringResource(R.string.error_unreadable)
          null -> stringResource(R.string.error_import, e.message.orEmpty())
        }
        Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.errorContainer)) {
          Row(Modifier.padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(msg, Modifier.weight(1f), color = MaterialTheme.colorScheme.onErrorContainer)
            IconButton(onClick = { vm.clearImportMessages() }) { Icon(Icons.Rounded.Close, stringResource(R.string.dismiss)) }
          }
        }
      }
    }
    for (r in imports.finished.takeLast(3)) item {
      Text(
        stringResource(if (r.complete) R.string.import_done else R.string.import_partial, r.sourceName, r.rowCount),
        color = if (r.complete) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodyMedium,
      )
    }
    if (state.imports.isNotEmpty()) item {
      Row(verticalAlignment = Alignment.CenterVertically) {
        Text(stringResource(R.string.search_in), Modifier.weight(1f), style = MaterialTheme.typography.labelLarge)
        TextButton(onClick = { vm.selectAll() }, enabled = state.selected.isNotEmpty()) { Text(stringResource(R.string.all_files)) }
      }
    }
    items(state.imports, key = { it.id }) { f ->
      val selected = f.id in state.selected
      Card(
        colors = CardDefaults.cardColors(containerColor = if (selected) MaterialTheme.colorScheme.secondaryContainer else MaterialTheme.colorScheme.surfaceContainerLowest),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
      ) {
        Row(Modifier.padding(start = 4.dp, end = 4.dp, top = 8.dp, bottom = 8.dp), verticalAlignment = Alignment.CenterVertically) {
          Checkbox(checked = selected, onCheckedChange = { vm.toggleSelected(f.id) })
          Column(Modifier.weight(1f)) {
            Text(f.sourceName, fontWeight = FontWeight.Bold, maxLines = 2, overflow = TextOverflow.Ellipsis)
            Text(stringResource(R.string.file_summary, f.sheetCount, f.rowCount), style = MaterialTheme.typography.bodySmall)
            Text(fmt.format(Date(f.importedAtMs)), style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.outline)
            if (!f.complete) Text(stringResource(R.string.file_partial), style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.error)
          }
          IconButton(onClick = { deleting = f }) { Icon(Icons.Rounded.Delete, stringResource(R.string.delete)) }
        }
      }
    }
    if (state.columns.isNotEmpty()) item {
      Text(stringResource(R.string.columns_found), style = MaterialTheme.typography.labelLarge, modifier = Modifier.padding(top = 8.dp))
      @OptIn(ExperimentalLayoutApi::class)
      FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        for (c in state.columns) AssistChip(onClick = {}, label = { Text(if (c.field != null) "${c.name} ✓" else c.name) })
      }
    }
  }
  deleting?.let { f ->
    AlertDialog(
      onDismissRequest = { deleting = null }, title = { Text(stringResource(R.string.delete_title)) },
      text = { Text(stringResource(R.string.delete_message, f.sourceName)) },
      confirmButton = { TextButton(onClick = { vm.deleteImport(f.id); deleting = null }) { Text(stringResource(R.string.delete)) } },
      dismissButton = { TextButton(onClick = { deleting = null }) { Text(stringResource(R.string.cancel)) } },
    )
  }
}

// ---------------------------------------------------------------- Tools

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun ToolsScreen(vm: AppViewModel, state: UiState) {
  var dupColumn by remember { mutableStateOf<ColumnRef>(ColumnRef.of(MeterField.METER)) }
  var first by remember { mutableStateOf<Long?>(null) }
  var second by remember { mutableStateOf<Long?>(null) }
  var cmpField by remember { mutableStateOf(MeterField.METER) }
  LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
    item { Text(stringResource(R.string.tab_tools), style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold) }
    item { Text(stringResource(R.string.duplicates_title), style = MaterialTheme.typography.titleMedium) }
    item {
      FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        for (c in state.columns) FilterChip(selected = dupColumn == c.ref, onClick = { dupColumn = c.ref }, label = { Text(c.name) })
      }
    }
    item { Button(onClick = { vm.findDuplicates(dupColumn) }, enabled = !state.toolBusy && state.columns.isNotEmpty()) { Text(stringResource(R.string.find_duplicates)) } }
    state.duplicates?.let { d ->
      item { Text(stringResource(R.string.dups_summary, d.totalGroups, d.totalRows), style = MaterialTheme.typography.labelLarge) }
      items(d.groups.take(50)) { DuplicateGroupCard(it, state) }
    }
    item { HorizontalDivider(Modifier.padding(vertical = 8.dp)) }
    item { Text(stringResource(R.string.compare_title), style = MaterialTheme.typography.titleMedium) }
    if (state.imports.size < 2) item { Text(stringResource(R.string.compare_need_two), color = MaterialTheme.colorScheme.onSurfaceVariant) }
    else {
      item { Text(stringResource(R.string.compare_first), style = MaterialTheme.typography.labelMedium) }
      item { FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) { for (f in state.imports) FilterChip(first == f.id, { first = f.id }, { Text(f.sourceName) }) } }
      item { Text(stringResource(R.string.compare_second), style = MaterialTheme.typography.labelMedium) }
      item { FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) { for (f in state.imports) FilterChip(second == f.id, { second = f.id }, { Text(f.sourceName) }) } }
      item { Text(stringResource(R.string.compare_by), style = MaterialTheme.typography.labelMedium) }
      item {
        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
          for (f in listOf(MeterField.METER, MeterField.CONTRACT, MeterField.CUSTOMER, MeterField.PHONE)) FilterChip(cmpField == f, { cmpField = f }, { Text(fieldLabel(f)) })
        }
      }
      item {
        Button(onClick = { vm.compare(first!!, second!!, cmpField) }, enabled = !state.toolBusy && first != null && second != null && first != second) {
          Text(stringResource(R.string.compare_action))
        }
      }
    }
    if (state.toolBusy) item { CircularProgressIndicator() }
    state.comparison?.let { c ->
      item {
        Card {
          Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(stringResource(R.string.compare_only_first, c.onlyInFirst))
            Text(stringResource(R.string.compare_only_second, c.onlyInSecond))
            Text(stringResource(R.string.compare_changed, c.changed))
            Text(stringResource(R.string.compare_same, c.unchanged))
          }
        }
      }
      items(c.changedSamples.take(30)) { ch ->
        Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLowest), border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)) {
          Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(ch.value, fontWeight = FontWeight.Bold)
            for (f in ch.fields) Text("${fieldLabel(f)}: ${ch.before.valueOf(f).orEmpty()}  →  ${ch.after.valueOf(f).orEmpty()}", style = MaterialTheme.typography.bodySmall)
          }
        }
      }
      items(c.onlyInFirstSamples.take(10)) { RecordCard(it, emptyList(), state.columns, { vm.showDetail(it) }, 4) }
      items(c.onlyInSecondSamples.take(10)) { RecordCard(it, emptyList(), state.columns, { vm.showDetail(it) }, 4) }
    }
  }
}
