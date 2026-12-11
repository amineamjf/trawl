package ma.amin.aisearch.core.xlsx

import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import org.kxml2.io.KXmlParser
import org.xmlpull.v1.XmlPullParser

/** Test fixtures are built in code so no binary documents are committed. */
internal object ZipFixtures {
  val parser: () -> XmlPullParser = { KXmlParser() }

  fun zip(dir: File, name: String, vararg entries: Pair<String, String>): File {
    val file = File(dir, name)
    ZipOutputStream(file.outputStream()).use { zip ->
      for ((entry, content) in entries) {
        zip.putNextEntry(ZipEntry(entry))
        zip.write(content.toByteArray(Charsets.UTF_8))
        zip.closeEntry()
      }
    }
    return file
  }

  const val R = "xmlns:r=\"http://schemas.openxmlformats.org/officeDocument/2006/relationships\""
  const val SS = "xmlns=\"http://schemas.openxmlformats.org/spreadsheetml/2006/main\""
}
