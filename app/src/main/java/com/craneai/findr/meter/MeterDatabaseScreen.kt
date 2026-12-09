package com.craneai.findr.meter

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.BackHandler
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.FileOpen
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.craneai.findr.R
import com.craneai.findr.ui.theme.Sun
import com.craneai.findr.ui.theme.SunButton
import com.craneai.findr.ui.theme.SunCard
import com.craneai.findr.ui.theme.SunOutlinedButton
import com.craneai.findr.ui.theme.SunTextButton
import com.craneai.findr.ui.theme.SunType
import com.craneai.findr.ui.theme.sunContentWidth

private const val XLSX_MIME = "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet"

@Composable
fun MeterDatabaseScreen(viewModel: MeterDatabaseViewModel, onBack: () -> Unit) {
  val state by viewModel.state.collectAsStateWithLifecycle()
  var column by rememberSaveable { mutableStateOf("") }
  var value by rememberSaveable { mutableStateOf("") }
  val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
    uri?.let(viewModel::importFile)
  }
  BackHandler(onBack = onBack)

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

    Column(
      Modifier.weight(1f).verticalScroll(rememberScrollState())
        .sunContentWidth().padding(horizontal = Sun.Gutter, vertical = Sun.S8),
      verticalArrangement = Arrangement.spacedBy(Sun.S16),
    ) {
      Text(stringResource(R.string.meter_db_intro), style = SunType.Body, color = MaterialTheme.colorScheme.onSurfaceVariant)

      SunCard(Modifier.fillMaxWidth()) {
        Column(Modifier.fillMaxWidth().padding(Sun.S16), verticalArrangement = Arrangement.spacedBy(Sun.S12)) {
          Text(stringResource(R.string.meter_db_import_title), style = SunType.Label)
          Text(stringResource(R.string.meter_db_import_hint), style = SunType.Body, color = MaterialTheme.colorScheme.onSurfaceVariant)
          SunButton(
            onClick = { picker.launch(arrayOf(XLSX_MIME)) },
            modifier = Modifier.fillMaxWidth(),
            enabled = !state.importing,
          ) {
            Icon(Icons.Rounded.FileOpen, contentDescription = null)
            Spacer(Modifier.width(Sun.S8))
            Text(stringResource(R.string.meter_db_choose_file))
          }
          if (state.importing) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(Sun.S8)) {
              CircularProgressIndicator()
              Text(stringResource(R.string.meter_db_importing), style = SunType.Body)
            }
          }
          state.lastImport?.let { result ->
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
      }

      SunCard(Modifier.fillMaxWidth()) {
        Column(Modifier.fillMaxWidth().padding(Sun.S16), verticalArrangement = Arrangement.spacedBy(Sun.S8)) {
          Text(stringResource(R.string.meter_db_search_title), style = SunType.Label)
          Text(stringResource(R.string.meter_db_search_hint), style = SunType.Body, color = MaterialTheme.colorScheme.onSurfaceVariant)
          OutlinedTextField(
            value = column,
            onValueChange = { column = it },
            modifier = Modifier.fillMaxWidth(),
            label = { Text(stringResource(R.string.meter_db_column_label)) },
            singleLine = true,
          )
          OutlinedTextField(
            value = value,
            onValueChange = { value = it },
            modifier = Modifier.fillMaxWidth(),
            label = { Text(stringResource(R.string.meter_db_value_label)) },
            singleLine = true,
          )
          SunOutlinedButton(
            onClick = { viewModel.search(column, value) },
            modifier = Modifier.fillMaxWidth(),
            enabled = !state.searching && column.isNotBlank() && value.isNotBlank(),
          ) {
            Icon(Icons.Rounded.Search, contentDescription = null)
            Spacer(Modifier.padding(horizontal = Sun.S4))
            Text(stringResource(R.string.meter_db_search_action))
          }
          if (state.searching) CircularProgressIndicator()
          if (state.matches.isNotEmpty()) {
            Text(stringResource(R.string.meter_db_match_count, state.matches.size), style = SunType.Label)
            state.matches.forEachIndexed { index, record ->
              Column(Modifier.fillMaxWidth().padding(vertical = Sun.S8), verticalArrangement = Arrangement.spacedBy(Sun.S4)) {
                Text(
                  stringResource(R.string.meter_db_record_location, record.sourceName, record.sheetName, record.rowNumber),
                  style = SunType.CaptionBold,
                  color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                record.cells.forEach { cell ->
                  Text(
                    stringResource(R.string.meter_db_cell_value, cell.columnName.ifBlank { cell.cellAddress }, cell.value),
                    style = SunType.Body,
                  )
                }
              }
              if (index != state.matches.lastIndex) androidx.compose.material3.HorizontalDivider()
            }
          } else if (!state.searching && state.lastImport != null && state.matches.isEmpty()) {
            Text(stringResource(R.string.meter_db_no_matches), style = SunType.Body, color = MaterialTheme.colorScheme.onSurfaceVariant)
          }
        }
      }

      state.error?.let {
        Text(stringResource(R.string.meter_db_error, it), style = SunType.Body, color = MaterialTheme.colorScheme.error)
      }
      SunTextButton(onClick = onBack, modifier = Modifier.fillMaxWidth()) {
        Text(stringResource(R.string.meter_db_back))
      }
      Spacer(Modifier.height(Sun.S8))
    }
  }
}
