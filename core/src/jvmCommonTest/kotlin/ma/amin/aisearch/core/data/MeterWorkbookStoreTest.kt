package ma.amin.aisearch.core.data

import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import ma.amin.aisearch.core.xlsx.ZipFixtures
import ma.amin.aisearch.core.db.Db
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.file.Files
import java.util.zip.ZipInputStream
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class MeterWorkbookStoreTest {
  private lateinit var dir: File
  private lateinit var db: Db
  private lateinit var store: MeterWorkbookStore

  private val wb = """xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main" ${ZipFixtures.R}"""
  private val rels = """<Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships">
    <Relationship Id="rId1" Type="worksheet" Target="worksheets/sheet1.xml"/>
    <Relationship Id="rId2" Type="worksheet" Target="worksheets/sheet2.xml"/></Relationships>"""

  private fun cell(ref: String, v: String) = """<c r="$ref" t="inlineStr"><is><t>$v</t></is></c>"""
  private fun row(n: Int, vararg values: String) =
    "<row r=\"$n\">" + values.withIndex().joinToString("") { (i, v) -> if (v.isEmpty()) "" else cell("${'A' + i}$n", v) } + "</row>"

  /** Sheet 1: a title line, a blank line, then the header on row 3. Sheet 2: other column names, header on row 1. */
  private fun workbook(name: String = "meters.xlsx", extraRow: String = ""): File = ZipFixtures.zip(
    dir,
    name,
    "xl/workbook.xml" to """<workbook $wb><sheets><sheet name="Compteurs" sheetId="1" r:id="rId1"/><sheet name="Feuil2" sheetId="2" r:id="rId2"/></sheets></workbook>""",
    "xl/_rels/workbook.xml.rels" to rels,
    "xl/worksheets/sheet1.xml" to "<worksheet ${ZipFixtures.SS}><sheetData>" +
      row(1, "Rapport des compteurs - Secteur Nord") +
      row(3, "N° Compteur", "N° Contrat", "Nom Client", "Adresse", "Secteur", "Type Compteur") +
      row(4, "000123", "0045001", "أمين العلوي", "زنقة 5 رقم 12", "فاس", "Monophasé") +
      row(5, "٠٠٠١٢٤", "0045002", "Fatima Tazi", "Rue 7", "Agadir", "Triphasé") +
      row(6, "000125", "0045003", "يوسف بنعلي", "زنقة 9", "فاس", "Prépaiement") +
      row(7, "000123", "0045999", "أمين العلوي", "زنقة أخرى", "فاس", "Monophasé") +
      extraRow +
      "</sheetData></worksheet>",
    "xl/worksheets/sheet2.xml" to "<worksheet ${ZipFixtures.SS}><sheetData>" +
      row(1, "رقم العداد", "رقم العقد", "اسم الزبون", "العنوان", "المنطقة") +
      row(2, "000125", "0045003", "يوسف بنعلي", "زنقة 9", "فاس") +
      """<row r="3"><c r="A3"><v>123456</v></c>${cell("C3", "Omar Alami")}</row>""" +
      "</sheetData></worksheet>",
  )

  @Before fun setUp() {
    dir = Files.createTempDirectory("meter-workbook").toFile()
    db = Db(BundledSQLiteDriver().open(File(dir, "meters.db").path))
    store = MeterWorkbookStore(db)
  }

  @After fun tearDown() {
    db.close()
    dir.deleteRecursively()
  }

  private fun import(file: File = workbook(), key: String = "content://meter/source/1") =
    store.importXlsx(file = file, sourceKey = key, newParser = ZipFixtures.parser)

  @Test fun findsTheHeaderRowEvenBelowTitleLines() {
    val result = import()
    assertTrue(result.complete)
    assertEquals(2, result.sheetCount)
    assertEquals(mapOf("Compteurs" to 3, "Feuil2" to 1), result.headerRows)
  }

  @Test fun searchesAKnownFieldAcrossDifferentlyNamedColumns() {
    import()
    val rows = store.search(MeterQuery("000125", field = MeterField.METER)).rows
    assertEquals(setOf("Compteurs" to 6, "Feuil2" to 2), rows.map { it.sheetName to it.rowNumber }.toSet())
    val first = rows.first { it.sheetName == "Compteurs" }
    assertEquals("meters.xlsx", first.sourceName)
    assertEquals("A6", first.cells.first().cellAddress)
    assertEquals("N° Compteur", first.cells.first().columnName)
    assertEquals("يوسف بنعلي", first.valueOf(MeterField.CUSTOMER))
  }

  @Test fun keepsLeadingZerosAndFoldsArabicIndicDigits() {
    import()
    val rows = store.search(MeterQuery("000124", field = MeterField.METER)).rows
    assertEquals(1, rows.size)
    assertEquals("٠٠٠١٢٤", rows.single().valueOf(MeterField.METER))
    assertEquals("0045002", rows.single().valueOf(MeterField.CONTRACT))
    // A number stored without zeros is found when typed with them.
    assertEquals(1, store.search(MeterQuery("000123456", field = MeterField.METER)).rows.size)
  }

  @Test fun nameSearchIgnoresHamzaAndWordOrder() {
    import()
    val rows = store.search(MeterQuery("العلوي امين", field = MeterField.CUSTOMER, mode = MeterMatchMode.CONTAINS)).rows
    assertEquals(listOf(4, 7), rows.map { it.rowNumber })
  }

  @Test fun prefixAndAnyColumnSearch() {
    import()
    assertEquals(5, store.search(MeterQuery("0045", field = MeterField.CONTRACT, mode = MeterMatchMode.PREFIX)).rows.size)
    assertEquals(4, store.search(MeterQuery("فاس")).rows.size)
    assertEquals(1, store.search(MeterQuery("triphase", field = MeterField.METER_TYPE)).rows.size)
  }

  @Test fun headerRowsAreNeverReturnedAsRecords() {
    import()
    assertTrue(store.searchRowsExact("N° Contrat", "N° Contrat").isEmpty())
    assertTrue(store.search(MeterQuery("Compteur", mode = MeterMatchMode.CONTAINS)).rows.isEmpty())
  }

  @Test fun legacyLookupsByHeaderName() {
    import()
    val hit = store.searchExact("N° Contrat", "٠٠٤٥٠٠٢").single()
    assertEquals("B5", hit.cellAddress)
    assertEquals("Compteurs", hit.sheetName)
    assertEquals(5, hit.rowNumber)
    assertEquals(listOf("٠٠٠١٢٤", "0045002", "Fatima Tazi", "Rue 7", "Agadir", "Triphasé"), store.searchRowsExact("N° Contrat", "0045002").single().cells.map { it.value })
  }

  @Test fun duplicatesAndConflicts() {
    import()
    val report = store.findDuplicates(MeterField.METER)
    assertEquals(2, report.totalGroups)
    val repeated = report.groups.single { it.value == "000123" }
    assertEquals(2, repeated.rows.size)
    assertTrue(repeated.conflicts.containsAll(listOf(MeterField.CONTRACT, MeterField.ADDRESS)))
    assertTrue(report.groups.single { it.value == "000125" }.conflicts.isEmpty())
  }

  @Test fun comparesTwoFiles() {
    val first = import(workbook("january.xlsx"), "jan")
    val second = import(
      workbook("february.xlsx", row(8, "000999", "0049999", "New Customer", "Rue 1", "Oujda", "Électronique")),
      "feb",
    )
    // Same meters, plus 000999 only in February; nothing changed for the shared ones.
    val report = store.compare(first.importId, second.importId, MeterField.METER)
    assertEquals(0, report.onlyInFirst)
    assertEquals(1, report.onlyInSecond)
    assertEquals("000999", report.onlyInSecondSamples.single().valueOf(MeterField.METER))
    assertEquals(0, report.changed)
  }

  @Test fun importingTheSameSourceReplacesItsPreviousCopy() {
    import()
    import()
    assertEquals(1, store.imports().size)
    assertEquals(2, store.search(MeterQuery("000123", field = MeterField.METER)).rows.size)
    assertEquals(2L, db.long("SELECT COUNT(*) FROM meter_rows_fts WHERE meter_rows_fts MATCH 'بنعلي'"))
  }

  @Test fun aCancelledImportLeavesThePreviousCopyIntact() {
    import()
    var ticks = 0
    val failed = runCatching {
      store.importXlsx(workbook(), "content://meter/source/1", newParser = ZipFixtures.parser, tick = { if (++ticks > 1) throw IllegalStateException("cancelled") })
    }
    assertTrue(failed.isFailure)
    assertEquals(1, store.imports().size)
    assertEquals(2, store.search(MeterQuery("000123", field = MeterField.METER)).rows.size)
  }

  @Test fun deletingAnImportRemovesOnlyItsCopy() {
    val a = import(workbook("a.xlsx"), "a")
    import(workbook("b.xlsx"), "b")
    store.deleteImport(a.importId)
    assertEquals(listOf("b.xlsx"), store.imports().map { it.sourceName })
    assertTrue(store.search(MeterQuery("000123", field = MeterField.METER)).rows.all { it.sourceName == "b.xlsx" })
  }

  @Test fun safetyLimitMarksTheImportPartial() {
    val result = store.importXlsx(file = workbook(), sourceKey = "limited", newParser = ZipFixtures.parser, maxCells = 1)
    assertFalse(result.complete)
    assertEquals(1, result.cellCount)
    assertFalse(store.imports().single().complete)
  }

  @Test fun noHeaderMeansColumnsAreNamedByLetter() {
    val file = ZipFixtures.zip(
      dir, "plain.xlsx",
      "xl/workbook.xml" to """<workbook $wb><sheets><sheet name="S" sheetId="1" r:id="rId1"/></sheets></workbook>""",
      "xl/_rels/workbook.xml.rels" to rels,
      "xl/worksheets/sheet1.xml" to "<worksheet ${ZipFixtures.SS}><sheetData>" +
        row(1, "000111", "0051111", "12") + row(2, "000112", "0051112", "15") + "</sheetData></worksheet>",
    )
    val result = import(file, "plain")
    assertNull(result.headerRows["S"])
    val rows = store.search(MeterQuery("000111")).rows
    assertEquals(listOf("A", "B", "C"), rows.single().cells.map { it.columnName })
  }

  @Test fun exportsKeepLeadingZerosAndSource() {
    import()
    val records = store.search(MeterQuery("فاس", field = MeterField.REGION)).rows
    val table = MeterExport.table("Results", records)
    assertEquals(listOf("File", "Sheet", "Row"), table.header.take(3))
    // "N° Compteur" and "رقم العداد" are the same field: one column.
    assertEquals(1, table.header.count { it == "N° Compteur" || it == "رقم العداد" })
    assertTrue(table.rows.any { it.contains("000123") })

    val xlsx = ByteArrayOutputStream().also { MeterExport.writeXlsx(listOf(table), it) }.toByteArray()
    val sheet = entries(xlsx).getValue("xl/worksheets/sheet1.xml")
    assertTrue(sheet.contains(">000123<"))
    assertTrue(sheet.contains("t=\"inlineStr\""))
    val docx = ByteArrayOutputStream().also { MeterExport.writeDocx("Report", records, it) }.toByteArray()
    assertTrue(entries(docx).getValue("word/document.xml").contains("000123"))
    assertTrue(MeterExport.html("Report", records).contains("meters.xlsx"))
  }

  private fun entries(zip: ByteArray): Map<String, String> {
    val out = HashMap<String, String>()
    ZipInputStream(zip.inputStream()).use { z ->
      while (true) {
        val e = z.nextEntry ?: break
        out[e.name] = z.readBytes().toString(Charsets.UTF_8)
      }
    }
    return out
  }
}
