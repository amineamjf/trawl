package ma.amin.aisearch.data

import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface
import android.graphics.pdf.PdfDocument
import android.text.Layout
import android.text.StaticLayout
import android.text.TextDirectionHeuristics
import android.text.TextPaint
import ma.amin.aisearch.core.data.MeterExportLabels
import java.io.OutputStream

/**
 * Writes records to a PDF with Android's own PdfDocument (no library): a table on landscape A4 pages when the columns fit,
 * otherwise one card per record on portrait pages. Arabic is shaped by the system's text layout, and the column order follows
 * the reading direction.
 */
object PdfExporter {
  /** A PDF is for reading and printing; past this many records the export says to use Excel and stops. */
  const val MAX_RECORDS = 20_000

  private const val MARGIN = 28f

  fun write(
    title: String,
    header: List<String>,
    rowCount: Int,
    rows: Sequence<List<String>>,
    out: OutputStream,
    labels: MeterExportLabels,
    generatedAt: String,
    asCards: Boolean,
  ) {
    val doc = PdfDocument()
    try {
      val writer = if (asCards) CardWriter(doc, header, labels.rtl) else TableWriter(doc, header, labels.rtl)
      writer.title(title, listOfNotNull(generatedAt.takeIf { it.isNotEmpty() }?.let { "${labels.generated}: $it" }, "${labels.records}: $rowCount").joinToString("   ·   "))
      var written = 0
      for (row in rows) {
        if (written >= MAX_RECORDS) break
        writer.row(row)
        written++
      }
      writer.finish()
      doc.writeTo(out)
    } finally {
      doc.close()
    }
  }

  private abstract class PageWriter(private val doc: PdfDocument, val width: Int, val height: Int) {
    private var page: PdfDocument.Page? = null
    private var pageNumber = 0
    protected var y = MARGIN
    protected val canvas: Canvas get() = page!!.canvas
    protected val text = TextPaint(Paint.ANTI_ALIAS_FLAG).apply { textSize = 9f; color = Color.BLACK }
    protected val bold = TextPaint(text).apply { typeface = Typeface.DEFAULT_BOLD }
    protected val line = Paint().apply { color = Color.rgb(190, 190, 190); strokeWidth = 0.6f }
    protected val shade = Paint().apply { color = Color.rgb(232, 238, 247) }
    private var titleText = ""

    fun title(title: String, meta: String) {
      titleText = title
      newPage()
      val big = TextPaint(bold).apply { textSize = 16f }
      y += draw(title, MARGIN, y, width - 2 * MARGIN, big) + 4
      y += draw(meta, MARGIN, y, width - 2 * MARGIN, TextPaint(text).apply { color = Color.DKGRAY }) + 10
      afterTitle()
    }

    open fun afterTitle() {}
    abstract fun row(values: List<String>)

    fun finish() {
      page?.let { doc.finishPage(it) }
      page = null
    }

    protected fun ensure(space: Float): Boolean {
      if (y + space <= height - MARGIN) return false
      newPage()
      return true
    }

    private fun newPage() {
      page?.let { doc.finishPage(it) }
      pageNumber++
      page = doc.startPage(PdfDocument.PageInfo.Builder(width, height, pageNumber).create())
      y = MARGIN
      val foot = TextPaint(text).apply { textSize = 7f; color = Color.GRAY }
      canvas.drawText("$titleText — $pageNumber", MARGIN, height - 12f, foot)
    }

    protected fun layout(s: String, w: Float, paint: TextPaint): StaticLayout =
      StaticLayout.Builder.obtain(s, 0, s.length, paint, w.toInt().coerceAtLeast(10))
        .setAlignment(Layout.Alignment.ALIGN_NORMAL)
        .setTextDirection(TextDirectionHeuristics.FIRSTSTRONG_LTR)
        .setMaxLines(12)
        .setEllipsize(android.text.TextUtils.TruncateAt.END)
        .build()

    /** Draws [s] wrapped into [w] at (x, y); returns its height. */
    protected fun draw(s: String, x: Float, y: Float, w: Float, paint: TextPaint): Float {
      val l = layout(s, w, paint)
      canvas.save()
      canvas.translate(x, y)
      l.draw(canvas)
      canvas.restore()
      return l.height.toFloat()
    }
  }

  private class TableWriter(doc: PdfDocument, private val header: List<String>, private val rtl: Boolean) :
    PageWriter(doc, 842, 595) {
    private val pad = 3f
    private val columnWidth = (width - 2 * MARGIN) / header.size.coerceAtLeast(1)

    private fun xOf(i: Int): Float = if (rtl) width - MARGIN - (i + 1) * columnWidth else MARGIN + i * columnWidth

    override fun afterTitle() = drawHeader()

    private fun drawHeader() {
      val h = header.indices.maxOfOrNull { layout(header[it], columnWidth - 2 * pad, bold).height.toFloat() } ?: 10f
      canvas.drawRect(MARGIN, y, width - MARGIN, y + h + 2 * pad, shade)
      for ((i, name) in header.withIndex()) draw(name, xOf(i) + pad, y + pad, columnWidth - 2 * pad, bold)
      y += h + 2 * pad
      canvas.drawLine(MARGIN, y, width - MARGIN, y, line)
    }

    override fun row(values: List<String>) {
      val layouts = header.indices.map { layout(values.getOrElse(it) { "" }, columnWidth - 2 * pad, text) }
      val h = (layouts.maxOfOrNull { it.height } ?: 10).toFloat() + 2 * pad
      if (ensure(h)) drawHeader()
      for ((i, l) in layouts.withIndex()) {
        canvas.save()
        canvas.translate(xOf(i) + pad, y + pad)
        l.draw(canvas)
        canvas.restore()
      }
      y += h
      canvas.drawLine(MARGIN, y, width - MARGIN, y, line)
    }
  }

  private class CardWriter(doc: PdfDocument, private val header: List<String>, private val rtl: Boolean) :
    PageWriter(doc, 595, 842) {
    private val pad = 4f
    private val keyWidth = (width - 2 * MARGIN) * 0.35f
    private val valueWidth = (width - 2 * MARGIN) - keyWidth

    override fun row(values: List<String>) {
      val pairs = header.indices.mapNotNull { i -> values.getOrNull(i)?.takeIf { it.isNotBlank() }?.let { header[i] to it } }
      if (pairs.isEmpty()) return
      val heights = pairs.map { (k, v) -> maxOf(layout(k, keyWidth - 2 * pad, bold).height, layout(v, valueWidth - 2 * pad, text).height).toFloat() + 2 * pad }
      val total = heights.sum() + 8f
      ensure(minOf(total, height - 2 * MARGIN))
      val top = y
      for ((i, pair) in pairs.withIndex()) {
        if (ensure(heights[i])) Unit
        val keyX = if (rtl) width - MARGIN - keyWidth else MARGIN
        val valueX = if (rtl) MARGIN else MARGIN + keyWidth
        canvas.drawRect(keyX, y, keyX + keyWidth, y + heights[i], shade)
        draw(pair.first, keyX + pad, y + pad, keyWidth - 2 * pad, bold)
        draw(pair.second, valueX + pad, y + pad, valueWidth - 2 * pad, text)
        y += heights[i]
        canvas.drawLine(MARGIN, y, width - MARGIN, y, line)
      }
      if (y > top) canvas.drawLine(MARGIN, top, width - MARGIN, top, line)
      y += 8f
    }
  }
}
