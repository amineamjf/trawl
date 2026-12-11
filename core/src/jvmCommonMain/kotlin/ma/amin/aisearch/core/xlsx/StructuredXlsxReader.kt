package ma.amin.aisearch.core.xlsx

import java.io.File
import java.io.FilterInputStream
import java.io.InputStream
import java.io.IOException
import java.util.zip.ZipFile
import org.xmlpull.v1.XmlPullParser
import org.xmlpull.v1.XmlPullParser.END_DOCUMENT
import org.xmlpull.v1.XmlPullParser.END_TAG
import org.xmlpull.v1.XmlPullParser.START_TAG
import org.xmlpull.v1.XmlPullParser.TEXT
import org.xmlpull.v1.XmlPullParserException

/** One cell as stored in an XLSX worksheet. [rawValue] is the XML value; [value] resolves shared/inline strings. */
data class StructuredXlsxCell(
  val address: String,
  val type: String?,
  val rawValue: String,
  val value: String,
  val formula: String? = null,
) {
  /** Zero-based column (A = 0) taken from [address]; -1 when the address has no column letters. */
  val columnIndex: Int get() = StructuredXlsxReader.columnIndex(address)
}

/** A worksheet row. The row number is the actual Excel row number, not its position in this result. */
data class StructuredXlsxRow(val rowNumber: Int, val cells: List<StructuredXlsxCell>)

/** A worksheet in workbook order. */
data class StructuredXlsxSheet(val name: String, val rows: List<StructuredXlsxRow>)

/** Structured workbook result. A truncated result is partial and must never be presented as complete. */
data class StructuredXlsxWorkbook(val sheets: List<StructuredXlsxSheet>, val truncated: Boolean)

/**
 * The workbook's shared-string table (xl/sharedStrings.xml). Cells of type "s" hold an index into it.
 * The default keeps it in memory; a large import can spill it to disk (the meter store keeps it in a temporary SQLite table),
 * so a workbook with tens of millions of characters of text does not have to fit in the Java heap of a phone.
 */
interface SharedStringTable {
  fun add(value: String)
  fun get(index: Int): String?
}

class InMemorySharedStrings : SharedStringTable {
  private val strings = ArrayList<String>()
  override fun add(value: String) { strings.add(value) }
  override fun get(index: Int): String? = strings.getOrNull(index)
}

/**
 * Reads XLSX worksheet structure without converting it to flattened search text.
 *
 * This is deliberately a read-only parser: it opens the source ZIP and never writes to it. Rows are streamed to [onRow]
 * one at a time, so with `collectRows = false` memory use does not grow with the size of the workbook.
 */
object StructuredXlsxReader {
  /** Safety limits. [DEFAULT] matches Trawl's search extraction; [LARGE_IMPORT] is for database imports of any size the phone can hold. */
  data class Limits(
    val maxFileBytes: Long = ExtractLimits.MAX_FILE_BYTES,
    val maxEntryBytes: Long = ExtractLimits.MAX_ENTRY_BYTES,
    val maxArchiveBytes: Long = ExtractLimits.MAX_ARCHIVE_BYTES,
    val maxSharedStringChars: Long = ExtractLimits.MAX_SHARED_STRING_CHARS.toLong(),
  ) {
    companion object {
      val DEFAULT = Limits()
      /** A 100 MB workbook commonly expands to 1–2 GB of XML; the caps stay finite so a zip bomb still stops. */
      val LARGE_IMPORT = Limits(
        // The real limit for a big import is free storage (checked by the app before copying), not a fixed size.
        maxFileBytes = 4L * 1024 * 1024 * 1024,
        maxEntryBytes = 6L * 1024 * 1024 * 1024,
        maxArchiveBytes = 8L * 1024 * 1024 * 1024,
        maxSharedStringChars = 1_500_000_000L,
      )
    }
  }

  fun read(
    file: File,
    newParser: () -> XmlPullParser,
    tick: () -> Unit = {},
    maxCells: Int = ExtractLimits.MAX_CELLS,
    maxChars: Int = ExtractLimits.TABULAR_MAX_CHARS,
    collectRows: Boolean = true,
    onSheet: ((sheetName: String, ordinal: Int) -> Unit)? = null,
    onRow: ((sheetName: String, row: StructuredXlsxRow) -> Unit)? = null,
    limits: Limits = Limits.DEFAULT,
    sharedStrings: SharedStringTable = InMemorySharedStrings(),
    maxTotalChars: Long = maxChars.toLong(),
  ): StructuredXlsxWorkbook {
    require(maxCells > 0) { "maxCells must be positive" }
    require(maxChars > 0 && maxTotalChars > 0) { "maxChars must be positive" }
    if (!file.isFile) throw IOException("XLSX file does not exist")
    if (file.length() > limits.maxFileBytes) throw IOException("XLSX file exceeds the file size limit")

    ZipFile(file).use { zip ->
      val archive = XlsxArchive(zip, limits.maxEntryBytes, limits.maxArchiveBytes)
      if (!archive.has("xl/workbook.xml")) throw IOException("not an XLSX workbook")
      val rels = readRelationships(archive, newParser)
      val sheets = readSheets(archive, newParser, rels)
      var truncated = readSharedStrings(archive, newParser, tick, sharedStrings, limits.maxSharedStringChars)
      var cellCount = 0
      var charCount = 0L
      var stop = false
      val output = ArrayList<StructuredXlsxSheet>()

      for ((sheetIndex, sheet) in sheets.withIndex()) {
        val (sheetName, part) = sheet
        onSheet?.invoke(sheetName, sheetIndex)
        tick()
        val rows = ArrayList<StructuredXlsxRow>()
        var rowNumber = 0
        var currentCells = ArrayList<StructuredXlsxCell>()
        var rowOpen = false

        fun emit() {
          val row = StructuredXlsxRow(rowNumber, currentCells)
          onRow?.invoke(sheetName, row)
          if (collectRows) rows.add(row)
          currentCells = ArrayList()
          rowOpen = false
        }

        try {
          parse(archive, part, newParser) { parser ->
            var lastRowNumber = 0
            var nextColumn = 0
            var inCell = false
            var cellAddress = ""
            var cellType: String? = null
            val raw = StringBuilder()
            val formula = StringBuilder()
            var inValue = false
            var inFormula = false
            var inlineDepth = 0
            var inInlineText = false
            var phoneticDepth = 0
            var events = 0

            var event = parser.eventType
            while (event != END_DOCUMENT && !stop) {
              if ((++events and 0x3FF) == 0) tick()
              when (event) {
                START_TAG -> when (localName(parser.name)) {
                  "row" -> {
                    val declared = parser.getAttributeValue(null, "r")?.trim()?.toIntOrNull()
                    rowNumber = if (declared != null && declared > 0) declared else lastRowNumber + 1
                    lastRowNumber = rowNumber
                    nextColumn = 0
                    currentCells = ArrayList()
                    rowOpen = true
                  }
                  "c" -> {
                    inCell = true
                    val declared = parser.getAttributeValue(null, "r")?.trim().orEmpty()
                    val column = columnIndex(declared)
                    // Some generators omit r="A1"; the column is then the one after the previous cell (ECMA-376 18.3.1.4).
                    val index = if (column >= 0) column else nextColumn
                    cellAddress = if (column >= 0 && declared.any { it.isDigit() }) declared.uppercase() else columnName(index) + rowNumber
                    nextColumn = index + 1
                    cellType = parser.getAttributeValue(null, "t")
                    raw.setLength(0)
                    formula.setLength(0)
                  }
                  "v" -> if (inCell) inValue = true
                  "f" -> if (inCell) inFormula = true
                  "is" -> if (inCell) inlineDepth++
                  "rPh" -> if (inCell) phoneticDepth++
                  "t" -> if (inCell && inlineDepth > 0 && phoneticDepth == 0) inInlineText = true
                }
                END_TAG -> when (localName(parser.name)) {
                  "v" -> inValue = false
                  "f" -> inFormula = false
                  "t" -> inInlineText = false
                  "rPh" -> if (phoneticDepth > 0) phoneticDepth--
                  "is" -> if (inlineDepth > 0) inlineDepth--
                  "c" -> if (inCell) {
                    inCell = false
                    if (cellCount >= maxCells) {
                      truncated = true
                      stop = true
                    } else {
                      val rawText = raw.toString()
                      val resolved = when (cellType) {
                        "s" -> rawText.trim().toIntOrNull()?.let { sharedStrings.get(it) } ?: run {
                          // An index outside the table: the shared strings were cut by a limit, so this import is partial.
                          if (rawText.isNotBlank()) truncated = true
                          ""
                        }
                        else -> rawText
                      }
                      charCount += resolved.length
                      if (charCount > maxTotalChars) {
                        truncated = true
                        stop = true
                      } else {
                        currentCells.add(
                          StructuredXlsxCell(
                            address = cellAddress,
                            type = cellType,
                            rawValue = rawText,
                            value = resolved,
                            formula = if (formula.isEmpty()) null else formula.toString(),
                          ),
                        )
                        cellCount++
                      }
                    }
                  }
                  "row" -> if (rowOpen) emit()
                }
                TEXT -> if (inCell) {
                  when {
                    inValue -> raw.append(parser.text)
                    inFormula -> formula.append(parser.text)
                    inInlineText -> raw.append(parser.text)
                  }
                }
              }
              if (!stop) event = parser.next()
            }
          }
        } catch (e: XmlPullParserException) {
          // A part cut by an expansion cap ends mid-element: that is a partial import, not an unreadable workbook.
          if (!archive.hitLimit) throw IOException("worksheet XML is malformed: ${e.message}", e)
          truncated = true
          stop = true
        } catch (e: IOException) {
          if (!archive.hitLimit) throw e
          truncated = true
          stop = true
        }
        // If a limit stopped the parser halfway through a row, keep and report the cells already read.
        if (rowOpen && currentCells.isNotEmpty()) emit()
        output.add(StructuredXlsxSheet(sheetName, if (collectRows) rows else emptyList()))
        if (archive.hitLimit) truncated = true
        if (stop) break
      }
      return StructuredXlsxWorkbook(output, truncated)
    }
  }

  /** Zero-based column index of a cell reference such as "B7" or "AA12"; -1 when there are no leading letters. */
  fun columnIndex(address: String): Int {
    var value = 0
    var count = 0
    for (ch in address) {
      val upper = ch.uppercaseChar()
      if (upper !in 'A'..'Z') break
      value = value * 26 + (upper - 'A' + 1)
      count++
      if (count > 3) return -1
    }
    return if (count == 0) -1 else value - 1
  }

  /** Column letters for a zero-based index: 0 -> A, 25 -> Z, 26 -> AA. */
  fun columnName(index: Int): String {
    require(index >= 0) { "column index must not be negative" }
    val out = StringBuilder()
    var n = index + 1
    while (n > 0) {
      val rem = (n - 1) % 26
      out.append('A' + rem)
      n = (n - 1) / 26
    }
    return out.reverse().toString()
  }

  private fun readRelationships(archive: XlsxArchive, newParser: () -> XmlPullParser): Map<String, String> {
    val result = LinkedHashMap<String, String>()
    parse(archive, "xl/_rels/workbook.xml.rels", newParser) { p ->
      var event = p.eventType
      while (event != END_DOCUMENT) {
        if (event == START_TAG && localName(p.name) == "Relationship" &&
          p.getAttributeValue(null, "TargetMode") != "External"
        ) {
          val id = p.getAttributeValue(null, "Id")
          val target = p.getAttributeValue(null, "Target")
          if (!id.isNullOrBlank() && !target.isNullOrBlank()) {
            result[id] = resolvePath("xl", target)
          }
        }
        event = p.next()
      }
    }
    return result
  }

  private fun readSheets(
    archive: XlsxArchive,
    newParser: () -> XmlPullParser,
    relationships: Map<String, String>,
  ): List<Pair<String, String>> {
    val result = ArrayList<Pair<String, String>>()
    parse(archive, "xl/workbook.xml", newParser) { p ->
      var event = p.eventType
      while (event != END_DOCUMENT) {
        if (event == START_TAG && localName(p.name) == "sheet") {
          val id = p.relId()
          val part = id?.let { relationships[it] }
          if (part != null && archive.has(part)) {
            val name = p.getAttributeValue(null, "name")?.takeIf { it.isNotBlank() } ?: "Sheet${result.size + 1}"
            result.add(name to part)
          }
        }
        event = p.next()
      }
    }
    if (result.isNotEmpty()) return result
    val numbered = Regex("xl/worksheets/sheet\\d+\\.xml")
    return archive.names()
      .filter { numbered.matches(it) }
      .sortedBy { Regex("\\d+").find(it.substringAfterLast('/'))?.value?.toIntOrNull() ?: 0 }
      .mapIndexed { i, part -> "Sheet${i + 1}" to part }
  }

  /** Streams the shared-string table into [table]. Returns true when a limit cut it short. */
  private fun readSharedStrings(
    archive: XlsxArchive,
    newParser: () -> XmlPullParser,
    tick: () -> Unit,
    table: SharedStringTable,
    maxChars: Long,
  ): Boolean {
    var truncated = false
    try {
      parse(archive, "xl/sharedStrings.xml", newParser) { p ->
        val value = StringBuilder()
        var inString = false
        var inText = false
        var phoneticDepth = 0
        var totalChars = 0L
        var events = 0
        var event = p.eventType
        while (event != END_DOCUMENT && !truncated) {
          if ((++events and 0x3FF) == 0) tick()
          when (event) {
            START_TAG -> when (localName(p.name)) {
              "si" -> {
                inString = true
                value.setLength(0)
              }
              "t" -> if (inString && phoneticDepth == 0) inText = true
              "rPh" -> phoneticDepth++
            }
            END_TAG -> when (localName(p.name)) {
              "t" -> inText = false
              "rPh" -> if (phoneticDepth > 0) phoneticDepth--
              "si" -> {
                inString = false
                totalChars += value.length
                if (totalChars > maxChars) truncated = true else table.add(value.toString())
              }
            }
            TEXT -> if (inText) value.append(p.text)
          }
          if (!truncated) event = p.next()
        }
      }
    } catch (e: XmlPullParserException) {
      if (!archive.hitLimit) throw IOException("shared strings XML is malformed: ${e.message}", e)
      truncated = true
    }
    return truncated || archive.hitLimit
  }

  private fun <T> parse(
    archive: XlsxArchive,
    name: String,
    newParser: () -> XmlPullParser,
    block: (XmlPullParser) -> T,
  ): T? {
    val stream = archive.open(name) ?: return null
    return stream.use {
      val parser = newParser()
      parser.setInput(it, null)
      block(parser)
    }
  }
}

/**
 * A zip-bomb guard like Trawl's archive reader, but with caps the caller chooses: a 100 MB meter workbook can expand
 * past Trawl's search-extraction caps, which stay unchanged. Hitting a cap reads as end-of-file and sets [hitLimit].
 */
private class XlsxArchive(private val zip: ZipFile, private val maxEntryBytes: Long, maxArchiveBytes: Long) {
  var hitLimit = false
    private set
  private var remaining = maxArchiveBytes

  fun names(): List<String> = zip.entries().asSequence().filter { !it.isDirectory }.map { it.name }.toList()

  fun has(name: String) = zip.getEntry(name) != null

  fun open(name: String): InputStream? {
    val entry = zip.getEntry(name) ?: return null
    if (entry.isDirectory) return null
    return Bounded(zip.getInputStream(entry))
  }

  private inner class Bounded(input: InputStream) : FilterInputStream(input) {
    private var left = maxEntryBytes

    override fun read(): Int {
      val one = ByteArray(1)
      return if (read(one, 0, 1) < 0) -1 else one[0].toInt() and 0xFF
    }

    override fun read(b: ByteArray, off: Int, len: Int): Int {
      val allowed = minOf(left, remaining)
      if (allowed <= 0) {
        hitLimit = true
        return -1
      }
      val n = super.read(b, off, minOf(len.toLong(), allowed).toInt())
      if (n > 0) {
        left -= n
        remaining -= n
      }
      return n
    }

    override fun skip(n: Long): Long {
      val buf = ByteArray(8192)
      var skipped = 0L
      while (skipped < n) {
        val r = read(buf, 0, minOf(buf.size.toLong(), n - skipped).toInt())
        if (r < 0) break
        skipped += r
      }
      return skipped
    }
  }
}
