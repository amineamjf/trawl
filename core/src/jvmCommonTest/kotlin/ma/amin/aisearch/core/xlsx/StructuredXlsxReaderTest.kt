package ma.amin.aisearch.core.xlsx

import ma.amin.aisearch.core.xlsx.ZipFixtures.R
import ma.amin.aisearch.core.xlsx.ZipFixtures.SS
import ma.amin.aisearch.core.xlsx.ZipFixtures.parser
import ma.amin.aisearch.core.xlsx.ZipFixtures.zip
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class StructuredXlsxReaderTest {
  @get:Rule val tmp = TemporaryFolder()

  private fun workbook(sheetXml: String) = zip(
    tmp.root,
    "meters.xlsx",
    "xl/workbook.xml" to """<workbook $SS $R><sheets><sheet name="Meters" sheetId="1" r:id="rId1"/></sheets></workbook>""",
    "xl/_rels/workbook.xml.rels" to """<Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships">
      <Relationship Id="rId1" Type="worksheet" Target="worksheets/sheet1.xml"/></Relationships>""",
    "xl/sharedStrings.xml" to """<sst $SS><si><t>N° Contrat</t></si><si><t>Nom Client</t></si><si><t>Amine</t></si></sst>""",
    "xl/worksheets/sheet1.xml" to """<worksheet $SS><sheetData>$sheetXml</sheetData></worksheet>""",
  )

  @Test fun keepsSheetRowCellAddressAndResolvedAndRawValues() {
    val file = workbook(
      """<row r="1"><c r="A1" t="s"><v>0</v></c><c r="B1" t="s"><v>1</v></c></row>
        <row r="4"><c r="A4" t="inlineStr"><is><t>000012345</t></is></c><c r="C4" t="s"><v>2</v></c>
        <c r="D4"><f>10+5</f><v>15</v></c></row>""",
    )

    val result = StructuredXlsxReader.read(file, parser)

    assertFalse(result.truncated)
    assertEquals("Meters", result.sheets.single().name)
    assertEquals(listOf(1, 4), result.sheets.single().rows.map { it.rowNumber })
    val row = result.sheets.single().rows[1]
    assertEquals(listOf("A4", "C4", "D4"), row.cells.map { it.address })
    assertEquals("000012345", row.cells[0].value)
    assertEquals("000012345", row.cells[0].rawValue)
    assertEquals("Amine", row.cells[1].value)
    assertEquals("15", row.cells[2].value)
    assertEquals("10+5", row.cells[2].formula)
  }

  @Test fun preservesBlankCellsThatExistInWorksheetXml() {
    val file = workbook("""<row r="2"><c r="A2" t="s"><v>2</v></c><c r="B2"/><c r="C2"><v>42</v></c></row>""")
    val row = StructuredXlsxReader.read(file, parser).sheets.single().rows.single()
    assertEquals(listOf("A2", "B2", "C2"), row.cells.map { it.address })
    assertEquals("", row.cells[1].value)
  }


  @Test fun streamsRowsWithoutRetainingTheWorkbookInMemory() {
    val file = workbook(
      """<row r="1"><c r="A1" t="s"><v>0</v></c></row>
        <row r="3"><c r="A3" t="s"><v>2</v></c></row>""",
    )
    val streamed = ArrayList<Pair<String, StructuredXlsxRow>>()

    val result = StructuredXlsxReader.read(
      file,
      parser,
      collectRows = false,
      onRow = { sheet, row -> streamed += sheet to row },
    )

    assertFalse(result.truncated)
    assertTrue(result.sheets.single().rows.isEmpty())
    assertEquals(listOf(1, 3), streamed.map { it.second.rowNumber })
    assertEquals(listOf("N° Contrat", "Amine"), streamed.map { it.second.cells.single().value })
  }

  @Test fun reportsTruncationInsteadOfClaimingACompleteImport() {
    val file = workbook("""<row r="1"><c r="A1"><v>1</v></c><c r="B1"><v>2</v></c><c r="C1"><v>3</v></c></row>""")
    val result = StructuredXlsxReader.read(file, parser, maxCells = 2)
    assertTrue(result.truncated)
    assertEquals(2, result.sheets.single().rows.single().cells.size)
  }

  @Test fun infersReferencesThatSomeExportersOmit() {
    val file = workbook(
      """<row><c t="inlineStr"><is><t>a</t></is></c><c t="inlineStr"><is><t>b</t></is></c></row>
        <row><c r="C2" t="inlineStr"><is><t>c</t></is></c><c t="inlineStr"><is><t>d</t></is></c></row>""",
    )
    val rows = StructuredXlsxReader.read(file, parser).sheets.single().rows
    assertEquals(listOf(1, 2), rows.map { it.rowNumber })
    assertEquals(listOf("A1", "B1"), rows[0].cells.map { it.address })
    assertEquals(listOf("C2", "D2"), rows[1].cells.map { it.address })
  }

  @Test fun anExpansionCapGivesAPartialResultNotAFailure() {
    val big = (1..2000).joinToString("") { """<row r="$it"><c r="A$it" t="inlineStr"><is><t>meter $it</t></is></c></row>""" }
    val file = workbook(big)
    val tiny = StructuredXlsxReader.Limits(maxEntryBytes = 4096)
    val result = StructuredXlsxReader.read(file, parser, limits = tiny)
    assertTrue(result.truncated)
    val rows = result.sheets.single().rows
    assertTrue(rows.isNotEmpty() && rows.size < 2000)
  }

  @Test fun sharedStringsCanLiveOutsideTheHeap() {
    val stored = HashMap<Int, String>()
    val table = object : SharedStringTable {
      override fun add(value: String) { stored[stored.size] = value }
      override fun get(index: Int): String? = stored[index]
    }
    val file = workbook("""<row r="1"><c r="A1" t="s"><v>2</v></c></row>""")
    val row = StructuredXlsxReader.read(file, parser, sharedStrings = table).sheets.single().rows.single()
    assertEquals("Amine", row.cells.single().value)
    assertEquals(3, stored.size)
  }

  @Test fun columnLettersRoundTrip() {
    for (i in listOf(0, 25, 26, 51, 701, 702, 16383)) {
      assertEquals(i, StructuredXlsxReader.columnIndex(StructuredXlsxReader.columnName(i) + "1"))
    }
    assertEquals("XFD", StructuredXlsxReader.columnName(16383))
  }
}
