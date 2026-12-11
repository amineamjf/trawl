package ma.amin.aisearch.core.data

import ma.amin.aisearch.core.xlsx.StructuredXlsxReader
import java.io.OutputStream
import java.io.OutputStreamWriter
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/** A flat table for export: one header line and rows of text. */
data class MeterExportTable(val title: String, val header: List<String>, val rows: List<List<String>>)

/** A sheet written row by row: [rows] is read once, so the whole result never has to be in memory. */
class MeterExportSheet(val title: String, val header: List<String>, val rowCount: Int, val rows: Sequence<List<String>>)

/** Labels for the export's location columns and report texts, in the app's language. */
data class MeterExportLabels(
  val file: String = "File",
  val sheet: String = "Sheet",
  val row: String = "Row",
  val generated: String = "Generated",
  val records: String = "Records",
  val rtl: Boolean = false,
)

/**
 * Writes search results as XLSX, DOCX, CSV or a printable HTML report, with no third-party library. Every value is written as
 * text, so leading zeros of meter and contract numbers survive, and every record keeps its source (file, sheet, row).
 */
object MeterExport {
  /** Records from different files and sheets merged into one table: location columns first, then the union of their columns. */
  fun table(title: String, records: List<MeterRowRecord>, labels: MeterExportLabels = MeterExportLabels()): MeterExportTable {
    val columns = LinkedHashMap<String, String>() // key -> display name
    for (r in records) for (c in r.cells) {
      val name = c.columnName.ifBlank { c.cellAddress.takeWhile { it.isLetter() } }
      val key = c.field?.key ?: ("col:" + MeterText.key(name).ifEmpty { name })
      columns.putIfAbsent(key, name)
    }
    val keys = columns.keys.toList()
    val header = listOf(labels.file, labels.sheet, labels.row) + keys.map { columns.getValue(it) }
    val rows = records.map { r ->
      val byKey = HashMap<String, String>()
      for (c in r.cells) {
        val name = c.columnName.ifBlank { c.cellAddress.takeWhile { it.isLetter() } }
        val key = c.field?.key ?: ("col:" + MeterText.key(name).ifEmpty { name })
        byKey.putIfAbsent(key, c.value)
      }
      listOf(r.sourceName, r.sheetName, r.rowNumber.toString()) + keys.map { byKey[it].orEmpty() }
    }
    return MeterExportTable(title, header, rows)
  }

  fun writeCsv(table: MeterExportTable, out: OutputStream) {
    val w = OutputStreamWriter(out, Charsets.UTF_8)
    w.write("﻿") // Excel opens UTF-8 CSV with Arabic correctly only with a BOM
    for (line in listOf(table.header) + table.rows) {
      w.write(line.joinToString(",") { v -> if (v.any { it == ',' || it == '"' || it == '\n' || it == '\r' }) "\"" + v.replace("\"", "\"\"") + "\"" else v })
      w.write("\r\n")
    }
    w.flush()
  }

  fun writeXlsx(tables: List<MeterExportTable>, out: OutputStream, rtl: Boolean = false) =
    writeXlsxSheets(tables.map { MeterExportSheet(it.title, it.header, it.rows.size, it.rows.asSequence()) }, out, rtl)

  /** CSV (UTF-8 with BOM, so Excel shows Arabic), written row by row. */
  fun writeCsvRows(header: List<String>, rows: Sequence<List<String>>, out: OutputStream) {
    val w = OutputStreamWriter(out, Charsets.UTF_8)
    w.write("\uFEFF")
    for (line in sequenceOf(header) + rows) {
      w.write(line.joinToString(",") { v -> if (v.any { it == ',' || it == '"' || it == '\n' || it == '\r' }) "\"" + v.replace("\"", "\"\"") + "\"" else v })
      w.write("\r\n")
    }
    w.flush()
  }

  fun writeXlsxSheets(tables: List<MeterExportSheet>, out: OutputStream, rtl: Boolean = false) {
    require(tables.isNotEmpty()) { "nothing to export" }
    val zip = ZipOutputStream(out)
    fun entry(name: String, text: String) {
      zip.putNextEntry(ZipEntry(name))
      zip.write(text.toByteArray(Charsets.UTF_8))
      zip.closeEntry()
    }
    val names = sheetNames(tables.map { it.title })
    entry(
      "[Content_Types].xml",
      """<?xml version="1.0" encoding="UTF-8" standalone="yes"?>
<Types xmlns="http://schemas.openxmlformats.org/package/2006/content-types"><Default Extension="rels" ContentType="application/vnd.openxmlformats-package.relationships+xml"/><Default Extension="xml" ContentType="application/xml"/><Override PartName="/xl/workbook.xml" ContentType="application/vnd.openxmlformats-officedocument.spreadsheetml.sheet.main+xml"/><Override PartName="/xl/styles.xml" ContentType="application/vnd.openxmlformats-officedocument.spreadsheetml.styles+xml"/>""" +
        tables.indices.joinToString("") { """<Override PartName="/xl/worksheets/sheet${it + 1}.xml" ContentType="application/vnd.openxmlformats-officedocument.spreadsheetml.worksheet+xml"/>""" } +
        "</Types>",
    )
    entry(
      "_rels/.rels",
      """<?xml version="1.0" encoding="UTF-8" standalone="yes"?>
<Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships"><Relationship Id="rId1" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/officeDocument" Target="xl/workbook.xml"/></Relationships>""",
    )
    entry(
      "xl/workbook.xml",
      """<?xml version="1.0" encoding="UTF-8" standalone="yes"?>
<workbook xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main" xmlns:r="http://schemas.openxmlformats.org/officeDocument/2006/relationships"><sheets>""" +
        names.withIndex().joinToString("") { (i, n) -> """<sheet name="${xml(n)}" sheetId="${i + 1}" r:id="rId${i + 1}"/>""" } +
        "</sheets></workbook>",
    )
    entry(
      "xl/_rels/workbook.xml.rels",
      """<?xml version="1.0" encoding="UTF-8" standalone="yes"?>
<Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships">""" +
        tables.indices.joinToString("") { """<Relationship Id="rId${it + 1}" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/worksheet" Target="worksheets/sheet${it + 1}.xml"/>""" } +
        """<Relationship Id="rId${tables.size + 1}" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/styles" Target="styles.xml"/></Relationships>""",
    )
    // Style 1: bold header. Style 2: text format "@", so Excel never turns 000123 into 123 when a cell is edited.
    entry(
      "xl/styles.xml",
      """<?xml version="1.0" encoding="UTF-8" standalone="yes"?>
<styleSheet xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main"><fonts count="2"><font><sz val="11"/><name val="Calibri"/></font><font><b/><sz val="11"/><name val="Calibri"/></font></fonts><fills count="2"><fill><patternFill patternType="none"/></fill><fill><patternFill patternType="gray125"/></fill></fills><borders count="1"><border/></borders><cellStyleXfs count="1"><xf/></cellStyleXfs><cellXfs count="3"><xf/><xf fontId="1" applyFont="1" numFmtId="49" applyNumberFormat="1"/><xf numFmtId="49" applyNumberFormat="1"/></cellXfs><cellStyles count="1"><cellStyle name="Normal" xfId="0" builtinId="0"/></cellStyles></styleSheet>""",
    )
    for ((i, t) in tables.withIndex()) {
      zip.putNextEntry(ZipEntry("xl/worksheets/sheet${i + 1}.xml"))
      val w = OutputStreamWriter(zip, Charsets.UTF_8)
      w.write("""<?xml version="1.0" encoding="UTF-8" standalone="yes"?>""")
      w.write("""<worksheet xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main">""")
      w.write("""<sheetViews><sheetView workbookViewId="0"${if (rtl) " rightToLeft=\"1\"" else ""}><pane ySplit="1" topLeftCell="A2" activePane="bottomLeft" state="frozen"/></sheetView></sheetViews>""")
      w.write("<sheetData>")
      for ((r, line) in (sequenceOf(t.header) + t.rows).withIndex()) {
        val rowNumber = r + 1
        w.write("<row r=\"$rowNumber\">")
        for ((c, v) in line.withIndex()) {
          if (v.isEmpty()) continue
          val style = if (r == 0) 1 else 2
          w.write("<c r=\"${StructuredXlsxReader.columnName(c)}$rowNumber\" t=\"inlineStr\" s=\"$style\"><is><t xml:space=\"preserve\">${xml(v)}</t></is></c>")
        }
        w.write("</row>")
      }
      w.write("</sheetData>")
      if (t.header.isNotEmpty()) w.write("<autoFilter ref=\"A1:${StructuredXlsxReader.columnName(t.header.size - 1)}${t.rowCount + 1}\"/>")
      w.write("</worksheet>")
      w.flush()
      zip.closeEntry()
    }
    zip.finish()
  }

  /**
   * A Word document: a title, then one block per record (a card: its source line, then each column and value), which prints
   * cleanly and stays readable with many columns.
   */
  fun writeDocx(title: String, records: List<MeterRowRecord>, out: OutputStream, labels: MeterExportLabels = MeterExportLabels(), generatedAt: String = "") {
    val zip = ZipOutputStream(out)
    fun entry(name: String, text: String) {
      zip.putNextEntry(ZipEntry(name))
      zip.write(text.toByteArray(Charsets.UTF_8))
      zip.closeEntry()
    }
    entry(
      "[Content_Types].xml",
      """<?xml version="1.0" encoding="UTF-8" standalone="yes"?>
<Types xmlns="http://schemas.openxmlformats.org/package/2006/content-types"><Default Extension="rels" ContentType="application/vnd.openxmlformats-package.relationships+xml"/><Default Extension="xml" ContentType="application/xml"/><Override PartName="/word/document.xml" ContentType="application/vnd.openxmlformats-officedocument.wordprocessingml.document.main+xml"/></Types>""",
    )
    entry(
      "_rels/.rels",
      """<?xml version="1.0" encoding="UTF-8" standalone="yes"?>
<Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships"><Relationship Id="rId1" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/officeDocument" Target="word/document.xml"/></Relationships>""",
    )
    val bidi = if (labels.rtl) "<w:bidi/>" else ""
    val rtlRun = if (labels.rtl) "<w:rtl/>" else ""
    fun para(text: String, bold: Boolean = false, size: Int = 22, shade: Boolean = false): String =
      "<w:p><w:pPr>$bidi${if (shade) "<w:shd w:val=\"clear\" w:color=\"auto\" w:fill=\"E7E6E6\"/>" else ""}<w:spacing w:after=\"40\"/></w:pPr>" +
        "<w:r><w:rPr>$rtlRun${if (bold) "<w:b/>" else ""}<w:sz w:val=\"$size\"/></w:rPr><w:t xml:space=\"preserve\">${xml(text)}</w:t></w:r></w:p>"
    val body = StringBuilder()
    body.append(para(title, bold = true, size = 32))
    if (generatedAt.isNotEmpty()) body.append(para("${labels.generated}: $generatedAt", size = 18))
    body.append(para("${labels.records}: ${records.size}", size = 18))
    for (r in records) {
      body.append(para("${labels.file}: ${r.sourceName} · ${labels.sheet}: ${r.sheetName} · ${labels.row}: ${r.rowNumber}", bold = true, size = 20, shade = true))
      body.append("<w:tbl><w:tblPr>${if (labels.rtl) "<w:bidiVisual/>" else ""}<w:tblW w:w=\"5000\" w:type=\"pct\"/><w:tblBorders>")
      for (side in listOf("top", "left", "bottom", "right", "insideH", "insideV")) body.append("<w:$side w:val=\"single\" w:sz=\"4\" w:color=\"BFBFBF\"/>")
      body.append("</w:tblBorders></w:tblPr><w:tblGrid><w:gridCol w:w=\"3000\"/><w:gridCol w:w=\"6000\"/></w:tblGrid>")
      for (c in r.cells) {
        body.append("<w:tr><w:tc><w:tcPr><w:tcW w:w=\"3000\" w:type=\"dxa\"/></w:tcPr>").append(para(c.columnName.ifBlank { c.cellAddress }, bold = true, size = 20)).append("</w:tc>")
        body.append("<w:tc><w:tcPr><w:tcW w:w=\"6000\" w:type=\"dxa\"/></w:tcPr>").append(para(c.value, size = 20)).append("</w:tc></w:tr>")
      }
      body.append("</w:tbl>").append(para(""))
    }
    entry(
      "word/document.xml",
      """<?xml version="1.0" encoding="UTF-8" standalone="yes"?>
<w:document xmlns:w="http://schemas.openxmlformats.org/wordprocessingml/2006/main"><w:body>$body<w:sectPr><w:pgSz w:w="11906" w:h="16838"/><w:pgMar w:top="1000" w:right="1000" w:bottom="1000" w:left="1000" w:header="500" w:footer="500" w:gutter="0"/></w:sectPr></w:body></w:document>""",
    )
    zip.finish()
  }

  /**
   * A Word document written row by row: a table with a repeated header row (landscape when there are many columns), or, with
   * [asCards], one small two-column table per record (column name, value), which stays readable with many columns.
   */
  fun writeDocxRows(
    title: String,
    header: List<String>,
    rowCount: Int,
    rows: Sequence<List<String>>,
    out: OutputStream,
    labels: MeterExportLabels = MeterExportLabels(),
    generatedAt: String = "",
    asCards: Boolean = header.size > 7,
  ) {
    val zip = ZipOutputStream(out)
    fun entry(name: String, text: String) {
      zip.putNextEntry(ZipEntry(name))
      zip.write(text.toByteArray(Charsets.UTF_8))
      zip.closeEntry()
    }
    entry(
      "[Content_Types].xml",
      """<?xml version="1.0" encoding="UTF-8" standalone="yes"?>
<Types xmlns="http://schemas.openxmlformats.org/package/2006/content-types"><Default Extension="rels" ContentType="application/vnd.openxmlformats-package.relationships+xml"/><Default Extension="xml" ContentType="application/xml"/><Override PartName="/word/document.xml" ContentType="application/vnd.openxmlformats-officedocument.wordprocessingml.document.main+xml"/></Types>""",
    )
    entry(
      "_rels/.rels",
      """<?xml version="1.0" encoding="UTF-8" standalone="yes"?>
<Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships"><Relationship Id="rId1" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/officeDocument" Target="word/document.xml"/></Relationships>""",
    )
    val bidi = if (labels.rtl) "<w:bidi/>" else ""
    val rtlRun = if (labels.rtl) "<w:rtl/>" else ""
    fun para(text: String, bold: Boolean = false, size: Int = 20, shade: Boolean = false): String =
      "<w:p><w:pPr>$bidi${if (shade) "<w:shd w:val=\"clear\" w:color=\"auto\" w:fill=\"E7E6E6\"/>" else ""}<w:spacing w:after=\"20\"/></w:pPr>" +
        "<w:r><w:rPr>$rtlRun${if (bold) "<w:b/>" else ""}<w:sz w:val=\"$size\"/></w:rPr><w:t xml:space=\"preserve\">${xml(text)}</w:t></w:r></w:p>"
    val borders = buildString {
      append("<w:tblBorders>")
      for (side in listOf("top", "left", "bottom", "right", "insideH", "insideV")) append("<w:$side w:val=\"single\" w:sz=\"4\" w:color=\"BFBFBF\"/>")
      append("</w:tblBorders>")
    }
    val landscape = !asCards && header.size > 5
    val pageWidth = if (landscape) 16838 else 11906
    val usable = pageWidth - 1600

    zip.putNextEntry(ZipEntry("word/document.xml"))
    val w = OutputStreamWriter(zip, Charsets.UTF_8)
    w.write("""<?xml version="1.0" encoding="UTF-8" standalone="yes"?><w:document xmlns:w="http://schemas.openxmlformats.org/wordprocessingml/2006/main"><w:body>""")
    w.write(para(title, bold = true, size = 32))
    if (generatedAt.isNotEmpty()) w.write(para("${labels.generated}: $generatedAt", size = 18))
    w.write(para("${labels.records}: $rowCount", size = 18))
    if (asCards) {
      for (line in rows) {
        w.write("<w:tbl><w:tblPr>${if (labels.rtl) "<w:bidiVisual/>" else ""}<w:tblW w:w=\"5000\" w:type=\"pct\"/>$borders</w:tblPr>")
        w.write("<w:tblGrid><w:gridCol w:w=\"${usable / 3}\"/><w:gridCol w:w=\"${usable * 2 / 3}\"/></w:tblGrid>")
        for ((i, v) in line.withIndex()) {
          if (v.isBlank()) continue
          w.write("<w:tr><w:trPr><w:cantSplit/></w:trPr><w:tc><w:tcPr><w:shd w:val=\"clear\" w:color=\"auto\" w:fill=\"F2F2F2\"/></w:tcPr>")
          w.write(para(header.getOrElse(i) { "" }, bold = true))
          w.write("</w:tc><w:tc>")
          w.write(para(v))
          w.write("</w:tc></w:tr>")
        }
        w.write("</w:tbl>")
        w.write(para(""))
      }
    } else {
      val col = (usable / header.size.coerceAtLeast(1))
      w.write("<w:tbl><w:tblPr>${if (labels.rtl) "<w:bidiVisual/>" else ""}<w:tblW w:w=\"5000\" w:type=\"pct\"/>$borders</w:tblPr><w:tblGrid>")
      repeat(header.size) { w.write("<w:gridCol w:w=\"$col\"/>") }
      w.write("</w:tblGrid>")
      w.write("<w:tr><w:trPr><w:tblHeader/><w:cantSplit/></w:trPr>")
      for (h in header) w.write("<w:tc><w:tcPr><w:shd w:val=\"clear\" w:color=\"auto\" w:fill=\"D9E2F3\"/></w:tcPr>${para(h, bold = true, size = 18)}</w:tc>")
      w.write("</w:tr>")
      for (line in rows) {
        w.write("<w:tr><w:trPr><w:cantSplit/></w:trPr>")
        for (i in header.indices) w.write("<w:tc>${para(line.getOrElse(i) { "" }, size = 18)}</w:tc>")
        w.write("</w:tr>")
      }
      w.write("</w:tbl>")
    }
    val size = if (landscape) "<w:pgSz w:w=\"16838\" w:h=\"11906\" w:orient=\"landscape\"/>" else "<w:pgSz w:w=\"11906\" w:h=\"16838\"/>"
    w.write("<w:sectPr>$size<w:pgMar w:top=\"800\" w:right=\"800\" w:bottom=\"800\" w:left=\"800\" w:header=\"400\" w:footer=\"400\" w:gutter=\"0\"/></w:sectPr></w:body></w:document>")
    w.flush()
    zip.closeEntry()
    zip.finish()
  }

  /** A self-contained printable HTML report (record cards), for Android's print dialog ("Save as PDF" or a printer). */
  fun html(title: String, records: List<MeterRowRecord>, labels: MeterExportLabels = MeterExportLabels(), generatedAt: String = ""): String {
    val sb = StringBuilder()
    sb.append("<!doctype html><html dir=\"${if (labels.rtl) "rtl" else "ltr"}\"><head><meta charset=\"utf-8\"><title>${xml(title)}</title><style>")
    sb.append(
      "body{font-family:sans-serif;margin:16px;color:#111}h1{font-size:20px;margin:0 0 4px}.meta{color:#555;font-size:12px;margin-bottom:12px}" +
        ".card{border:1px solid #bbb;border-radius:6px;margin:0 0 10px;page-break-inside:avoid;break-inside:avoid}" +
        ".src{background:#eee;padding:6px 8px;font-size:12px;font-weight:bold;border-bottom:1px solid #bbb}" +
        "table{width:100%;border-collapse:collapse;font-size:13px}td{padding:4px 8px;border-top:1px solid #e3e3e3;vertical-align:top}" +
        "td.k{width:35%;font-weight:bold;color:#333}",
    )
    sb.append("</style></head><body><h1>${xml(title)}</h1><div class=\"meta\">")
    if (generatedAt.isNotEmpty()) sb.append(xml("${labels.generated}: $generatedAt")).append(" · ")
    sb.append(xml("${labels.records}: ${records.size}")).append("</div>")
    for (r in records) {
      sb.append("<div class=\"card\"><div class=\"src\">")
        .append(xml("${labels.file}: ${r.sourceName} · ${labels.sheet}: ${r.sheetName} · ${labels.row}: ${r.rowNumber}"))
        .append("</div><table>")
      for (c in r.cells) {
        sb.append("<tr><td class=\"k\">").append(xml(c.columnName.ifBlank { c.cellAddress })).append("</td><td>").append(xml(c.value)).append("</td></tr>")
      }
      sb.append("</table></div>")
    }
    sb.append("</body></html>")
    return sb.toString()
  }

  /** Excel sheet names: at most 31 characters, none of []:*?/\ and unique. */
  internal fun sheetNames(titles: List<String>): List<String> {
    val used = HashSet<String>()
    return titles.mapIndexed { i, t ->
      val clean = t.map { if (it in "[]:*?/\\") ' ' else it }.joinToString("").trim().ifEmpty { "Sheet${i + 1}" }.take(31)
      var name = clean
      var n = 2
      while (!used.add(name.lowercase())) name = clean.take(28) + " ($n)".also { n++ }
      name
    }
  }

  private fun xml(s: String): String {
    val sb = StringBuilder(s.length + 16)
    for (ch in s) {
      when (ch) {
        '&' -> sb.append("&amp;")
        '<' -> sb.append("&lt;")
        '>' -> sb.append("&gt;")
        '"' -> sb.append("&quot;")
        '\'' -> sb.append("&apos;")
        else -> if (ch.code < 0x20 && ch != '\t' && ch != '\n' && ch != '\r') Unit else sb.append(ch)
      }
    }
    return sb.toString()
  }
}
