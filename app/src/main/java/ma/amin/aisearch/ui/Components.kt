package ma.amin.aisearch.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.print.PrintAttributes
import android.print.PrintManager
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.ContentCopy
import androidx.compose.material.icons.rounded.Description
import androidx.compose.material.icons.rounded.FileDownload
import androidx.compose.material.icons.rounded.GridOn
import androidx.compose.material.icons.rounded.PictureAsPdf
import androidx.compose.material.icons.rounded.Print
import androidx.compose.material.icons.rounded.Share
import androidx.compose.material.icons.rounded.TableChart
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import ma.amin.aisearch.R
import ma.amin.aisearch.core.data.ColumnInfo
import ma.amin.aisearch.core.data.ColumnRef
import ma.amin.aisearch.core.data.CondOp
import ma.amin.aisearch.core.data.Condition
import ma.amin.aisearch.core.data.MeterExportLabels
import ma.amin.aisearch.core.data.MeterField
import ma.amin.aisearch.core.data.MeterRowRecord
import ma.amin.aisearch.core.data.MeterText
import ma.amin.aisearch.data.ExportFormat
import ma.amin.aisearch.data.ExportRequest
import java.io.File
import java.text.DateFormat
import java.util.Date
import kotlinx.coroutines.launch

/** The value of [ref] in this record (the first non-blank cell of that column). */
fun MeterRowRecord.valueFor(ref: ColumnRef): String? = cells.firstOrNull { cell ->
  cell.value.isNotBlank() && when {
    ref.field != null -> cell.field == ref.field
    !ref.nameKey.isNullOrEmpty() -> MeterText.key(cell.columnName) == ref.nameKey
    else -> true
  }
}?.value

@Composable
fun fieldLabel(field: MeterField): String = stringResource(
  when (field) {
    MeterField.METER -> R.string.field_meter
    MeterField.CONTRACT -> R.string.field_contract
    MeterField.CUSTOMER -> R.string.field_customer
    MeterField.PHONE -> R.string.field_phone
    MeterField.ID_NUMBER -> R.string.field_id
    MeterField.ADDRESS -> R.string.field_address
    MeterField.REGION -> R.string.field_region
    MeterField.METER_TYPE -> R.string.field_type
  },
)

/** The column's own header when it is known, else the field's name. */
@Composable
fun columnLabel(ref: ColumnRef, columns: List<ColumnInfo>): String {
  if (ref.isAny) return stringResource(R.string.any_column)
  val info = columns.firstOrNull { it.ref == ref }
  return info?.name ?: ref.label.ifBlank { ref.field?.let { fieldLabel(it) } ?: ref.nameKey.orEmpty() }
}

@Composable
fun describe(c: Condition, columns: List<ColumnInfo>): String {
  val column = columnLabel(c.column, columns)
  val values = c.values.joinToString(" ${stringResource(R.string.or)} ")
  return when (c.op) {
    CondOp.EQUALS -> stringResource(R.string.cond_equals, column, c.value)
    CondOp.NOT_EQUALS -> stringResource(R.string.cond_not_equals, column, c.value)
    CondOp.CONTAINS -> stringResource(R.string.cond_contains, column, c.value)
    CondOp.NOT_CONTAINS -> stringResource(R.string.cond_not_contains, column, c.value)
    CondOp.STARTS_WITH -> stringResource(R.string.cond_starts, column, c.value)
    CondOp.ENDS_WITH -> stringResource(R.string.cond_ends, column, c.value)
    CondOp.GREATER -> stringResource(R.string.cond_greater, column, c.value)
    CondOp.GREATER_OR_EQUAL -> stringResource(R.string.cond_greater_eq, column, c.value)
    CondOp.LESS -> stringResource(R.string.cond_less, column, c.value)
    CondOp.LESS_OR_EQUAL -> stringResource(R.string.cond_less_eq, column, c.value)
    CondOp.BETWEEN -> stringResource(R.string.cond_between, column, c.value, c.value2)
    CondOp.EMPTY -> stringResource(R.string.cond_empty, column)
    CondOp.NOT_EMPTY -> stringResource(R.string.cond_not_empty, column)
    CondOp.ANY_OF -> stringResource(R.string.cond_equals, column, values)
    CondOp.CONTAINS_ANY -> stringResource(R.string.cond_contains, column, values)
  }
}

/**
 * One record as a card: the asked-for columns first and highlighted, then the rest, and where it comes from (file, sheet,
 * row). [maxOther] limits the other columns shown (the detail dialog shows all).
 */
@Composable
fun RecordCard(
  record: MeterRowRecord,
  highlight: List<ColumnRef>,
  columns: List<ColumnInfo>,
  onClick: () -> Unit,
  maxOther: Int = 6,
) {
  Card(
    modifier = Modifier.fillMaxWidth().clickable(onClick = onClick),
    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLowest),
    border = androidx.compose.foundation.BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
  ) {
    Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
      val shown = HashSet<Int>()
      for (ref in highlight) {
        val cell = record.cells.firstOrNull { c ->
          c.value.isNotBlank() && (if (ref.field != null) c.field == ref.field else MeterText.key(c.columnName) == ref.nameKey)
        } ?: continue
        shown += cell.columnIndex
        Column(
          Modifier.fillMaxWidth().background(MaterialTheme.colorScheme.tertiaryContainer, RoundedCornerShape(10.dp)).padding(10.dp),
        ) {
          Text(cell.columnName, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onTertiaryContainer)
          Text(
            cell.value, style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold,
            color = MaterialTheme.colorScheme.onTertiaryContainer,
          )
        }
      }
      val others = record.cells.filter { it.columnIndex !in shown && it.value.isNotBlank() }
      for (cell in others.take(maxOther)) {
        Row(Modifier.fillMaxWidth()) {
          Text(
            cell.columnName, modifier = Modifier.width(120.dp), style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 2, overflow = TextOverflow.Ellipsis,
          )
          Text(cell.value, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f))
        }
      }
      if (others.size > maxOther) {
        Text(
          stringResource(R.string.more_fields, others.size - maxOther), style = MaterialTheme.typography.labelSmall,
          color = MaterialTheme.colorScheme.primary,
        )
      }
      Text(
        stringResource(R.string.source_line, record.sourceName, record.sheetName, record.rowNumber),
        style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.outline,
      )
    }
  }
}

/** Every field of one record, selectable, with copy and share. */
@Composable
fun RecordDetailDialog(record: MeterRowRecord, onDismiss: () -> Unit) {
  val context = LocalContext.current
  val text = remember(record) {
    record.cells.filter { it.value.isNotBlank() }.joinToString("\n") { "${it.columnName}: ${it.value}" }
  }
  val sourceLine = stringResource(R.string.source_line, record.sourceName, record.sheetName, record.rowNumber)
  val copied = stringResource(R.string.copied)
  AlertDialog(
    onDismissRequest = onDismiss,
    title = { Text(stringResource(R.string.record_details)) },
    text = {
      Column(Modifier.heightIn(max = 480.dp).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(sourceLine, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary)
        SelectionContainer {
          Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            for (cell in record.cells) {
              if (cell.value.isBlank()) continue
              Column {
                Text(
                  "${cell.columnName}  ·  ${cell.cellAddress}", style = MaterialTheme.typography.labelSmall,
                  color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Text(cell.value, style = MaterialTheme.typography.bodyLarge)
              }
              HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))
            }
          }
        }
      }
    },
    confirmButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.close)) } },
    dismissButton = {
      Row {
        IconButton(onClick = {
          val cm = context.getSystemService(ClipboardManager::class.java)
          cm.setPrimaryClip(ClipData.newPlainText("record", "$text\n$sourceLine"))
          android.widget.Toast.makeText(context, copied, android.widget.Toast.LENGTH_SHORT).show()
        }) { Icon(Icons.Rounded.ContentCopy, contentDescription = stringResource(R.string.copy)) }
        IconButton(onClick = {
          val send = Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, "$text\n$sourceLine")
          context.startActivity(Intent.createChooser(send, null))
        }) { Icon(Icons.Rounded.Share, contentDescription = stringResource(R.string.share)) }
      }
    },
  )
}

@Composable
fun exportLabels(): MeterExportLabels = MeterExportLabels(
  file = stringResource(R.string.col_file),
  sheet = stringResource(R.string.col_sheet),
  row = stringResource(R.string.col_row),
  generated = stringResource(R.string.generated),
  records = stringResource(R.string.records),
  rtl = LocalLayoutDirection.current == LayoutDirection.Rtl,
)

/**
 * An "Export" button with a menu: Excel, Word, PDF, CSV (each asks where to save) and Print. [request] is built when the
 * person picks a format, so it always matches what is on screen.
 */
@Composable
fun ExportButton(vm: AppViewModel, title: String, exporting: Boolean, request: () -> ExportRequest) {
  var open by remember { mutableStateOf(false) }
  var pending by remember { mutableStateOf<Pair<ExportFormat, ExportRequest>?>(null) }
  val labels = exportLabels()
  val generatedAt = remember { DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT).format(Date()) }
  val context = LocalContext.current
  val scope = rememberCoroutineScope()
  val launchers = ExportFormat.entries.associateWith { format ->
    rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument(format.mime)) { uri ->
      val p = pending
      pending = null
      if (uri != null && p != null) vm.export(uri, p.first, p.second, labels, generatedAt)
    }
  }
  val safeTitle = title.map { if (it.isLetterOrDigit() || it == ' ' || it == '-' || it == '_') it else ' ' }.joinToString("").trim().ifEmpty { "export" }
  Box {
    OutlinedButton(onClick = { open = true }, enabled = !exporting) {
      if (exporting) CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
      else Icon(Icons.Rounded.FileDownload, contentDescription = null, modifier = Modifier.size(18.dp))
      Spacer(Modifier.width(6.dp))
      Text(stringResource(R.string.export))
    }
    DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
      val items = listOf(
        Triple(ExportFormat.XLSX, R.string.export_excel, Icons.Rounded.GridOn),
        Triple(ExportFormat.DOCX, R.string.export_word, Icons.Rounded.Description),
        Triple(ExportFormat.PDF, R.string.export_pdf, Icons.Rounded.PictureAsPdf),
        Triple(ExportFormat.CSV, R.string.export_csv, Icons.Rounded.TableChart),
      )
      for ((format, label, icon) in items) {
        DropdownMenuItem(
          text = { Text(stringResource(label)) },
          leadingIcon = { Icon(icon, contentDescription = null) },
          onClick = {
            open = false
            pending = format to request()
            launchers.getValue(format).launch("$safeTitle.${format.extension}")
          },
        )
      }
      DropdownMenuItem(
        text = { Text(stringResource(R.string.print)) },
        leadingIcon = { Icon(Icons.Rounded.Print, contentDescription = null) },
        onClick = {
          open = false
          val r = request()
          scope.launch {
            val file = File(context.cacheDir, "print.pdf")
            runCatching { vm.exportToFile(file, r, labels, generatedAt) }.onSuccess { printPdf(context, file, safeTitle) }
          }
        },
      )
    }
  }
}

/** Hands a PDF file to Android's print dialog (a printer, or "Save as PDF"). */
fun printPdf(context: Context, file: File, title: String) {
  val manager = context.getSystemService(PrintManager::class.java) ?: return
  manager.print(title, PdfFilePrintAdapter(file, title), PrintAttributes.Builder().setMediaSize(PrintAttributes.MediaSize.ISO_A4).build())
}

/** Empty-state box with an icon-less message, centered. */
@Composable
fun EmptyMessage(text: String, modifier: Modifier = Modifier) {
  Box(modifier.fillMaxWidth().padding(32.dp), contentAlignment = Alignment.Center) {
    Text(text, style = MaterialTheme.typography.bodyLarge, color = MaterialTheme.colorScheme.onSurfaceVariant)
  }
}
