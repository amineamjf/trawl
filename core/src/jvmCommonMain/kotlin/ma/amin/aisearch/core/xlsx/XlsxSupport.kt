// Adapted from Trawl (https://github.com/Crane-AI-Labs/trawl), Apache License 2.0: the XML helpers and safety limits the
// structured XLSX reader was written against, kept here so this project does not depend on Trawl's text extractors.
package ma.amin.aisearch.core.xlsx

import org.xmlpull.v1.XmlPullParser

/** Default safety limits. A phone has little RAM and the files come from anywhere. */
object ExtractLimits {
  /** Files bigger than this are refused by the default limits. */
  const val MAX_FILE_BYTES = 200L * 1024 * 1024

  /** One zip entry may inflate to this much (zip-bomb guard). The limit is hit as end-of-file, not as an error. */
  const val MAX_ENTRY_BYTES = 64L * 1024 * 1024

  /** All entries of one archive together. */
  const val MAX_ARCHIVE_BYTES = 256L * 1024 * 1024

  /** Text collected from one workbook when rows are kept in memory. */
  const val TABULAR_MAX_CHARS = 1_000_000

  /** ... or this many non-empty cells, whichever comes first. */
  const val MAX_CELLS = 200_000

  /** Shared-string tables stop growing here under the default limits; later strings read as empty. */
  const val MAX_SHARED_STRING_CHARS = 8_000_000
}

fun localName(qualified: String): String = qualified.substringAfter(':')

/** The `r:id` of OOXML (prefixed, to tell it from the plain numeric `id`). */
fun XmlPullParser.relId(): String? {
  for (i in 0 until attributeCount) {
    val n = getAttributeName(i)
    if (n.contains(':') && localName(n) == "id") return getAttributeValue(i)
  }
  return null
}

/** `target` resolved against the directory `dir` of the part that names it; `.` and `..` are folded away. */
fun resolvePath(dir: String, target: String): String {
  val clean = target.substringBefore('#')
  val joined = if (clean.startsWith("/")) clean.substring(1) else if (dir.isEmpty()) clean else "$dir/$clean"
  val out = ArrayList<String>()
  for (part in joined.split('/')) {
    when (part) {
      "", "." -> Unit
      ".." -> if (out.isNotEmpty()) out.removeAt(out.size - 1)
      else -> out.add(part)
    }
  }
  return out.joinToString("/")
}
