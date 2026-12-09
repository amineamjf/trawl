package com.craneai.findr.extract

import com.craneai.findr.extract.ZipFixtures.R
import com.craneai.findr.extract.ZipFixtures.SS
import com.craneai.findr.extract.ZipFixtures.parser
import com.craneai.findr.extract.ZipFixtures.zip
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
}
