package ma.amin.aisearch.data

import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.core.content.ContextCompat
import ma.amin.aisearch.core.data.MeterImportResult
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

data class ImportProgress(val fileName: String, val rows: Int, val fileIndex: Int, val fileCount: Int)

data class ImportState(
  val running: ImportProgress? = null,
  val finished: List<MeterImportResult> = emptyList(),
  val error: Throwable? = null,
  /** Bumped after every import or deletion, so screens reload their columns and counts. */
  val generation: Int = 0,
)

/**
 * Imports run here, in the app's own scope, not in a screen: leaving the screen or switching apps does not stop them. While one
 * runs, [ImportService] keeps the process in the foreground (with a progress notification) so Android does not kill it.
 */
class ImportManager(private val context: Context, private val repository: AminRepository) {
  private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
  private val _state = MutableStateFlow(ImportState())
  val state: StateFlow<ImportState> = _state
  private var job: Job? = null

  fun start(uris: List<Uri>) {
    if (uris.isEmpty() || _state.value.running != null) return
    _state.update { it.copy(running = ImportProgress("", 0, 1, uris.size), finished = emptyList(), error = null) }
    runCatching { ContextCompat.startForegroundService(context, Intent(context, ImportService::class.java)) }
    job = scope.launch {
      val done = ArrayList<MeterImportResult>()
      try {
        for ((i, uri) in uris.withIndex()) {
          _state.update { it.copy(running = ImportProgress(uri.lastPathSegment?.substringAfterLast('/').orEmpty(), 0, i + 1, uris.size)) }
          val result = repository.import(uri) { rows -> _state.update { s -> s.copy(running = s.running?.copy(rows = rows)) } }
          done += result
          _state.update { it.copy(finished = done.toList(), generation = it.generation + 1) }
        }
      } catch (c: CancellationException) {
        // The cancelled file's transaction rolled back; files finished before it stay.
      } catch (t: Throwable) {
        _state.update { it.copy(error = t) }
      } finally {
        _state.update { it.copy(running = null, generation = it.generation + 1) }
      }
    }
  }

  fun cancel() {
    job?.cancel()
  }

  fun clearMessages() = _state.update { it.copy(finished = emptyList(), error = null) }

  /** Called after a deletion, so screens reload. */
  fun changed() = _state.update { it.copy(generation = it.generation + 1) }
}
