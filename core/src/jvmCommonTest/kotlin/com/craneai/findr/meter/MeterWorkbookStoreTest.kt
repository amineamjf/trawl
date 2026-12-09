package com.craneai.findr.meter

import com.craneai.findr.extract.ZipFixtures
import com.craneai.findr.index.IndexStore
import java.io.File
import java.nio.file.Files
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class MeterWorkbookStoreTest {
  private lateinit var dir: File
  private lateinit var store: IndexStore
  private lateinit var xlsx: File

  @Before fun setUp() {
    dir = Files.createTempDirectory("meter-workbook").toFile()
    store = IndexStore.open(dir, log = {})
    xlsx = ZipFixtures.zip(
      dir,
      "meters.xlsx",
      "xl/workbook.xml" to """<workbook ${ZipFixtures.SS} ${ZipFixtures.R}><sheets><sheet name="Meters" sheetId="1" r:id="rId1"/></sheets></workbook>""",
      "xl/_rels/workbook.xml.rels" to """<Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships">
        <Relationship Id="rId1" Type="worksheet" Target="worksheets/sheet1.xml"/></Relationships>""",
      "xl/sharedStrings.xml" to """<sst ${ZipFixtures.SS}><si><t>N° Contrat</t></si><si><t>Nom Client</t></si><si><t>Amine</t></si></sst>""",
      "xl/worksheets/sheet1.xml" to """<worksheet ${ZipFixtures.SS}><sheetData>
        <row r="1"><c r="A1" t="s"><v>0</v></c><c r="B1" t="s"><v>1</v></c></row>
        <row r="4"><c r="A4" t="inlineStr"><is><t>000012345</t></is></c><c r="B4" t="s"><v>2</v></c></row>
        </sheetData></worksheet>""",
    )
  }

  @After fun tearDown() {
    store.close()
    dir.deleteRecursively()
  }

  @Test fun importsStructuredCellsAndSearchesByHeaderAndValue() {
    val result = store.write { db ->
      MeterWorkbookStore(db).importXlsx(
        file = xlsx,
        sourceKey = "content://meter/source/1",
        newParser = ZipFixtures.parser,
      )
    }

    assertTrue(result.complete)
    assertEquals(1, result.sheetCount)
    assertEquals(2, result.rowCount)
    assertEquals(4, result.cellCount)

    val hits = store.write { db -> MeterWorkbookStore(db).searchExact("N° Contrat", "٠٠٠٠١٢٣٤٥") }
    assertEquals(1, hits.size)
    assertEquals("Meters", hits.single().sheetName)
    assertEquals(4, hits.single().rowNumber)
    assertEquals("A4", hits.single().cellAddress)
    assertEquals("000012345", hits.single().value)
    assertEquals("meters.xlsx", hits.single().sourceName)

    val records = store.read { db -> MeterWorkbookStore(db).searchRowsExact("N° Contrat", "000012345") }
    assertEquals(1, records.size)
    assertEquals(listOf("000012345", "Amine"), records.single().cells.map { it.value })
    assertEquals(listOf("N° Contrat", "Nom Client"), records.single().cells.map { it.columnName })
    val headerOnly = store.read { db -> MeterWorkbookStore(db).searchRowsExact("N° Contrat", "N° Contrat") }
    assertTrue(headerOnly.isEmpty())
  }

  @Test fun importingTheSameSourceKeyReplacesItsPreviousCopy() {
    val first = store.write { db ->
      MeterWorkbookStore(db).importXlsx(xlsx, "same-source", newParser = ZipFixtures.parser)
    }
    val second = store.write { db ->
      MeterWorkbookStore(db).importXlsx(xlsx, "same-source", newParser = ZipFixtures.parser)
    }

    assertTrue(first.complete)
    assertTrue(second.complete)
    assertEquals(1L, store.read { it.long("SELECT COUNT(*) FROM meter_imports") })
    assertEquals(2L, store.read { it.long("SELECT COUNT(*) FROM meter_rows") })
    assertTrue(second.complete)
  }

  @Test fun safetyLimitMarksTheImportPartial() {
    val result = store.write { db ->
      MeterWorkbookStore(db).importXlsx(
        file = xlsx,
        sourceKey = "limited",
        newParser = ZipFixtures.parser,
        maxCells = 1,
      )
    }
    assertFalse(result.complete)
    assertEquals(1, result.cellCount)
  }
}
