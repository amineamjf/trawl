package ma.amin.aisearch

import android.app.Application
import ma.amin.aisearch.data.AminRepository
import ma.amin.aisearch.data.ImportManager

class AminApp : Application() {
  /** One database connection and one import queue for the whole process. */
  val repository: AminRepository by lazy { AminRepository(this) }
  val imports: ImportManager by lazy { ImportManager(this, repository) }
}
