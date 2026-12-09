package com.craneai.findr.extract

import java.io.File
import java.io.IOException
import java.util.zip.ZipFile
import org.xmlpull.v1.XmlPullParser
import org.xmlpull.v1.XmlPullParser.END_DOCUMENT
import org.xmlpull.v1.XmlPullParser.END_TAG
import org.xmlpull.v1.XmlPullParser.START_TAG
import org.xmlpull.v1.XmlPullParser.TEXT

/** One cell as stored in an XLSX worksheet. [rawValue] is the XML value; [value] resolves shared/inline strings. */
data class StructuredXlsxCell(
  val address: String,
  val type: String?,
  val rawValue: String,
  val value: String,
  val formula: String? = null,
)

/** A worksheet row. The row number is the actual Excel row number, not its position in this result. */
data class StructuredXlsxRow(val rowNumber: Int, val cells: List<StructuredXlsxCell>)

/** A worksheet in workbook order. */
data class StructuredXlsxSheet(val name: String, val rows: List<StructuredXlsxRow>)

/** Structured workbook result. A truncated result is partial and must never be presented as complete. */
data class StructuredXlsxWorkbook(val sheets: List<StructuredXlsxSheet>, val truncated: Boolean)

/**
 * Reads XLSX worksheet structure without converting it to flattened search text.
 *
 * This is deliberately a read-only parser: it opens the source ZIP and never writes to it. It uses the
 * already-present XML Pull Parser and the same ZIP expansion limits as OfficeText.
 */
object StructuredXlsxReader {
  fun read(
    file: File,
    newParser: () -> XmlPullParser,
    tick: () -> Unit = {},
    maxCells: Int = ExtractLimits.MAX_CELLS,
    maxChars: Int = ExtractLimits.TABULAR_MAX_CHARS,
    collectRows: Boolean = true,
    onSheet: ((sheetName: String, ordinal: Int) -> Unit)? = null,
    onRow: ((sheetName: String, row: StructuredXlsxRow) -> Unit)? = null,
  ): StructuredXlsxWorkbook {
    require(maxCells > 0) { "maxCells must be positive" }
    require(maxChars > 0) { "maxChars must be positive" }
    if (!file.isFile) throw IOException("XLSX file does not exist")
    if (file.length() > ExtractLimits.MAX_FILE_BYTES) throw IOException("XLSX file exceeds the file size limit")

    ZipFile(file).use { zip ->
      val archive = Archive(zip)
      if (!archive.has("xl/workbook.xml")) throw IOException("not an XLSX workbook")
      val rels = readRelationships(archive, newParser)
      val sheets = readSheets(archive, newParser, rels)
      val sharedResult = readSharedStrings(archive, newParser, tick)
      val shared = sharedResult.first
      var cellCount = 0
      var charCount = 0
      var truncated = sharedResult.second
      val output = ArrayList<StructuredXlsxSheet>()

      for ((sheetIndex, sheet) in sheets.withIndex()) {
        val (sheetName, part) = sheet
        onSheet?.invoke(sheetName, sheetIndex)
        tick()
        val rows = ArrayList<StructuredXlsxRow>()
        parse(archive, part, newParser) { parser ->
          var rowNumber = 0
          var inferredRowNumber = 0
          var currentCells = ArrayList<StructuredXlsxCell>()
          var inCell = false
          var cellAddress = ""
          var cellType: String? = null
          var raw = StringBuilder()
          var formula = StringBuilder()
          var inValue = false
          var inFormula = false
          var inlineDepth = 0
          var inInlineText = false
          var events = 0
          var rowEmitted = false

          var event = parser.eventType
          while (event != END_DOCUMENT && !truncated) {
            if ((++events and 0x3FF) == 0) tick()
            when (event) {
              START_TAG -> when (localName(parser.name)) {
                "row" -> {
                  rowNumber = parser.getAttributeValue(null, "r")?.toIntOrNull() ?: (inferredRowNumber + 1)
                  inferredRowNumber = rowNumber
                  currentCells = ArrayList()
                  rowEmitted = false
                }
                "c" -> {
                  inCell = true
                  cellAddress = parser.getAttributeValue(null, "r").orEmpty()
                  cellType = parser.getAttributeValue(null, "t")
                  raw = StringBuilder()
                  formula = StringBuilder()
                }
                "v" -> if (inCell) inValue = true
                "f" -> if (inCell) inFormula = true
                "is" -> if (inCell) inlineDepth++
                "t" -> if (inCell && inlineDepth > 0) inInlineText = true
              }
              END_TAG -> when (localName(parser.name)) {
                "v" -> inValue = false
                "f" -> inFormula = false
                "t" -> inInlineText = false
                "is" -> if (inlineDepth > 0) inlineDepth--
                "c" -> if (inCell) {
                  if (cellCount >= maxCells || charCount >= maxChars) {
                    truncated = true
                  } else {
                    val rawText = raw.toString()
                    val resolved = when (cellType) {
                      "s" -> shared.getOrNull(rawText.trim().toIntOrNull() ?: -1).orEmpty()
                      "inlineStr" -> rawText
                      else -> rawText
                    }
                    charCount += resolved.length
                    if (charCount > maxChars) {
                      truncated = true
                    } else {
                      currentCells.add(
                        StructuredXlsxCell(
                          address = cellAddress,
                          type = cellType,
                          rawValue = rawText,
                          value = resolved,
                          formula = formula.toString().ifEmpty { null },
                        ),
                      )
                      cellCount++
                    }
                  }
                  inCell = false
                }
                "row" -> {
                  val row = StructuredXlsxRow(rowNumber, currentCells.toList())
                  onRow?.invoke(sheetName, row)
                  if (collectRows) rows.add(row)
                  rowEmitted = true
                }
              }
              TEXT -> if (inCell) {
                when {
                  inValue -> raw.append(parser.text)
                  inFormula -> formula.append(parser.text)
                  inInlineText -> raw.append(parser.text)
                }
              }
            }
            event = parser.next()
          }
          // If a safety cap stopped the parser halfway through a row, keep and report the cells already read.
          if (!rowEmitted && currentCells.isNotEmpty()) {
            val partialRow = StructuredXlsxRow(rowNumber, currentCells.toList())
            onRow?.invoke(sheetName, partialRow)
            if (collectRows) rows.add(partialRow)
          }
        }
        output.add(StructuredXlsxSheet(sheetName, if (collectRows) rows else emptyList()))
        if (truncated) break
      }
      if (archive.hitLimit) truncated = true
      return StructuredXlsxWorkbook(output, truncated)
    }
  }

  private fun readRelationships(archive: Archive, newParser: () -> XmlPullParser): Map<String, String> {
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
            result[id] = OfficeText.resolvePath("xl", target)
          }
        }
        event = p.next()
      }
    }
    return result
  }

  private fun readSheets(
    archive: Archive,
    newParser: () -> XmlPullParser,
    relationships: Map<String, String>,
  ): List<Pair<String, String>> {
    val result = ArrayList<Pair<String, String>>()
    parse(archive, "xl/workbook.xml", newParser) { p ->
      var event = p.eventType
      while (event != END_DOCUMENT) {
        if (event == START_TAG && localName(p.name) == "sheet") {
          val name = p.getAttributeValue(null, "name").orEmpty()
          val id = p.relId()
          val part = id?.let { relationships[it] }
          if (part != null && archive.has(part)) result.add(name to part)
        }
        event = p.next()
      }
    }
    if (result.isNotEmpty()) return result
    return archive.names()
      .filter { Regex("xl/worksheets/sheet\\d+\\.xml").matches(it) }
      .sortedBy { Regex("\\d+").find(it.substringAfterLast('/'))?.value?.toIntOrNull() ?: 0 }
      .map { "" to it }
  }

  private fun readSharedStrings(
    archive: Archive,
    newParser: () -> XmlPullParser,
    tick: () -> Unit,
  ): Pair<List<String>, Boolean> {
    val strings = ArrayList<String>()
    var truncated = false
    parse(archive, "xl/sharedStrings.xml", newParser) { p ->
      val value = StringBuilder()
      var inString = false
      var inText = false
      var phoneticDepth = 0
      var totalChars = 0
      var events = 0
      var event = p.eventType
      while (event != END_DOCUMENT && !truncated) {
        if ((++events and 0x3FF) == 0) tick()
        when (event) {
          START_TAG -> when (localName(p.name)) {
            "si" -> {
              if (totalChars >= ExtractLimits.MAX_SHARED_STRING_CHARS) {
                truncated = true
              } else {
                inString = true
                value.setLength(0)
              }
            }
            "t" -> if (inString && phoneticDepth == 0) inText = true
            "rPh" -> phoneticDepth++
          }
          END_TAG -> when (localName(p.name)) {
            "t" -> inText = false
            "rPh" -> phoneticDepth--
            "si" -> {
              inString = false
              totalChars += value.length
              strings.add(value.toString())
            }
          }
          TEXT -> if (inText) {
            if (totalChars + value.length + p.text.length > ExtractLimits.MAX_SHARED_STRING_CHARS) {
              truncated = true
            } else {
              value.append(p.text)
            }
          }
        }
        event = p.next()
      }
    }
    return strings to truncated
  }

  private fun <T> parse(
    archive: Archive,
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
