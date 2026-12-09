package com.craneai.findr.meter

import android.app.Application
import android.net.Uri
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch

data class MeterDatabaseUiState(
  val importing: Boolean = false,
  val searching: Boolean = false,
  val lastImport: MeterImportResult? = null,
  val matches: List<MeterRowRecord> = emptyList(),
  val hasSearched: Boolean = false,
  val error: String? = null,
)

class MeterDatabaseViewModel(app: Application) : AndroidViewModel(app) {
  private val repository = MeterDatabaseRepository(app)
  private val _state = MutableStateFlow(MeterDatabaseUiState())
  val state: StateFlow<MeterDatabaseUiState> = _state

  fun importFile(uri: Uri) {
    if (_state.value.importing) return
    viewModelScope.launch {
      _state.value = _state.value.copy(importing = true, error = null, lastImport = null, matches = emptyList(), hasSearched = false)
      try {
        val result = repository.import(uri)
        _state.value = _state.value.copy(importing = false, lastImport = result)
      } catch (c: CancellationException) {
        throw c
      } catch (t: Throwable) {
        _state.value = _state.value.copy(importing = false, error = t.message ?: "Import failed")
      }
    }
  }

  override fun onCleared() {
    repository.close()
    super.onCleared()
  }

  fun search(columnName: String, value: String) {
    if (columnName.isBlank() || value.isBlank() || _state.value.searching) return
    viewModelScope.launch {
      _state.value = _state.value.copy(searching = true, error = null, matches = emptyList(), hasSearched = true)
      try {
        val matches = repository.searchRows(columnName, value)
        _state.value = _state.value.copy(searching = false, matches = matches)
      } catch (c: CancellationException) {
        throw c
      } catch (t: Throwable) {
        _state.value = _state.value.copy(searching = false, error = t.message ?: "Search failed")
      }
    }
  }
}
