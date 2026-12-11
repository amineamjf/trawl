package ma.amin.aisearch.core.data

import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import ma.amin.aisearch.core.db.Db
import java.io.File
import java.nio.file.Files
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/** Arabic (and Darija/French) questions against a small customer file, checked against the answers a person would expect. */
class QuestionTest {
  private lateinit var dir: File
  private lateinit var db: Db
  private lateinit var store: MeterWorkbookStore
  private lateinit var engine: RecordQueryEngine
  private lateinit var answerer: QuestionAnswerer
  private lateinit var parser: QuestionParser

  private val csv = """
    قائمة المشتركين 2026
    رقم العداد;رقم العقد;اسم الزبون;الهاتف;الحي;الاستهلاك;النوع
    000123;C-1001;أمين العلوي;0612345678;حي السلام;520;أحادي
    000124;C-1002;فاطمة التازي;;حي النصر;130;ثلاثي
    000125;C-1003;يوسف بنعلي;+212 661 00 11 22;حي السلام;780;أحادي
    000126;C-1004;أمين العلوي;0612345678;حي الأمل;95;أحادي
    000127;C-1005;سعاد المريني;;حي السلام;300;مسبق الدفع
    000123;C-1006;خالد الإدريسي;0700112233;حي النصر;610;ثلاثي
  """.trimIndent()

  @Before fun setUp() {
    dir = Files.createTempDirectory("questions").toFile()
    db = Db(BundledSQLiteDriver().open(File(dir, "q.db").path))
    store = MeterWorkbookStore(db)
    val file = File(dir, "customers.csv").apply { writeText(csv) }
    val result = store.importCsv(file, "test://customers")
    assertEquals(8, result.rowCount)
    engine = RecordQueryEngine(db, store)
    answerer = QuestionAnswerer(engine)
    parser = QuestionParser(engine.columns())
  }

  @After fun tearDown() {
    db.close()
    dir.deleteRecursively()
  }

  private fun ask(q: String): Answer = answerer.answer(parser.parse(q))

  private fun records(q: String): List<MeterRowRecord> {
    val a = ask(q)
    assertTrue("$q → $a", a is Answer.Records)
    return (a as Answer.Records).page.rows
  }

  private fun meters(q: String) = records(q).map { it.valueOf(MeterField.METER) }.sortedBy { it }

  @Test fun columnsAreRecognisedFromArabicHeaders() {
    val fields = engine.columns().mapNotNull { it.field }.toSet()
    assertTrue(fields.containsAll(listOf(MeterField.METER, MeterField.CONTRACT, MeterField.CUSTOMER, MeterField.PHONE, MeterField.REGION)))
  }

  @Test fun phoneOfANamedCustomer() {
    val q = parser.parse("ما هو هاتف أمين العلوي")
    assertEquals(listOf(MeterField.PHONE), q.show.mapNotNull { it.field })
    assertEquals(listOf("000123", "000126"), meters("ما هو هاتف أمين العلوي"))
  }

  @Test fun meterNumberWithOrWithoutZeros() {
    assertEquals(listOf("000123", "000123"), meters("العداد 123"))
    assertEquals(listOf("000124"), meters("رقم العداد ٠٠٠١٢٤"))
  }

  @Test fun phoneNumberInAnyForm() {
    assertEquals(listOf("000125"), meters("0661001122"))
    assertEquals(listOf("000123", "000126"), meters("الهاتف 212612345678"))
  }

  @Test fun countInARegion() {
    val a = ask("كم عدد العدادات في حي السلام")
    assertTrue(a.toString(), a is Answer.Count)
    assertEquals(3, (a as Answer.Count).count)
    assertEquals(3, (ask("شحال من عداد ف حي السلام") as Answer.Count).count)
  }

  @Test fun countPerRegion() {
    val a = ask("كم عدد العدادات في كل حي")
    assertTrue(a.toString(), a is Answer.Groups)
    val groups = (a as Answer.Groups).report.groups.associate { it.value to it.count }
    assertEquals(mapOf("حي السلام" to 3, "حي النصر" to 2, "حي الأمل" to 1), groups)
  }

  @Test fun numericConditionAndRegionTogether() {
    assertEquals(listOf("000123", "000125"), meters("الاستهلاك أكبر من 500 في حي السلام"))
    assertEquals(listOf("000124", "000126"), meters("الاستهلاك أقل من 200"))
    assertEquals(listOf("000127"), meters("الاستهلاك بين 200 و 400"))
  }

  @Test fun customersWithoutAPhone() {
    assertEquals(listOf("000124", "000127"), meters("الزبناء الذين ليس لهم هاتف"))
    assertEquals(listOf("000124", "000127"), meters("بدون هاتف"))
  }

  @Test fun duplicatedMeters() {
    val a = ask("العدادات المكررة")
    assertTrue(a.toString(), a is Answer.Duplicates)
    val d = (a as Answer.Duplicates).result
    assertEquals(1, d.totalGroups)
    assertEquals("000123", d.groups.single().value)
    assertEquals(2, d.groups.single().count)
    val names = ask("الأسماء المكررة") as Answer.Duplicates
    assertEquals("أمين العلوي", names.result.groups.single().value)
  }

  @Test fun sortAndTop() {
    val top = records("أعلى استهلاك")
    assertEquals(listOf("000125"), top.map { it.valueOf(MeterField.METER) })
    val sorted = records("حي النصر مرتبة حسب الاستهلاك تنازلي").map { it.valueOf(MeterField.METER) }
    assertEquals(listOf("000123", "000124"), sorted)
  }

  @Test fun sumOfConsumption() {
    val a = ask("مجموع الاستهلاك في حي السلام")
    assertTrue(a.toString(), a is Answer.Aggregate)
    assertTrue(kotlin.math.abs((a as Answer.Aggregate).result.value!! - 1600.0) < 0.001)
  }

  @Test fun orBetweenRegions() {
    assertEquals(listOf("000123", "000124", "000126"), meters("الحي النصر أو الأمل"))
    assertEquals(listOf("000123", "000124", "000126"), meters("حي النصر أو حي الأمل"))
  }

  @Test fun typeAndRegion() {
    assertEquals(listOf("000123", "000125"), meters("عدادات أحادي في حي السلام"))
  }

  @Test fun relaxedWhenTheColumnGuessIsWrong() {
    // "عنوان" is not a column here; the words are found anyway.
    val a = ask("فاطمة التازي") as Answer.Records
    assertEquals(listOf("000124"), a.page.rows.map { it.valueOf(MeterField.METER) })
  }

  @Test fun frenchQuestion() {
    assertEquals(2, (ask("combien de compteurs dans quartier النصر") as Answer.Count).count)
  }

  @Test fun csvDelimiterAndQuotes() {
    val f = File(dir, "q.csv").apply { writeText("a,b,c\n\"x, y\",\"he said \"\"hi\"\"\",3\n\"multi\nline\",2,\n") }
    val rows = ArrayList<List<String>>()
    ma.amin.aisearch.core.xlsx.CsvReader.read(f) { r -> rows += r.cells.map { it.value } }
    assertEquals(listOf(listOf("a", "b", "c"), listOf("x, y", "he said \"hi\"", "3"), listOf("multi\nline", "2")), rows)
  }
}
