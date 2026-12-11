package ma.amin.aisearch.core.xlsx

import java.io.BufferedReader
import java.io.File
import java.io.InputStreamReader
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.Charset
import java.nio.charset.CodingErrorAction

/**
 * Streams a delimited text file (CSV, semicolon CSV as French Excel writes it, TSV, pipe) as worksheet rows, one at a time.
 * Quotes follow RFC 4180 (a field may hold the delimiter, doubled quotes and line breaks). The delimiter and the encoding
 * (UTF-8 with or without BOM, UTF-16 with BOM, else Windows-1256, which also keeps French accents) are detected from the head.
 */
object CsvReader {
  private const val SNIFF_BYTES = 64 * 1024

  fun read(file: File, tick: () -> Unit = {}, onRow: (StructuredXlsxRow) -> Unit) {
    val head = file.inputStream().use { input ->
      val buf = ByteArray(SNIFF_BYTES)
      var n = 0
      while (n < buf.size) {
        val r = input.read(buf, n, buf.size - n)
        if (r < 0) break
        n += r
      }
      buf.copyOf(n)
    }
    val (charset, bomBytes) = detectCharset(head)
    val sample = String(head, bomBytes, head.size - bomBytes, charset)
    val delimiter = detectDelimiter(sample)

    file.inputStream().use { raw ->
      var skipped = 0L
      while (skipped < bomBytes) skipped += raw.skip(bomBytes - skipped).coerceAtLeast(1)
      val reader = BufferedReader(InputStreamReader(raw, charset), 1 shl 16)
      parse(reader, delimiter, tick, onRow)
    }
  }

  internal fun parse(reader: java.io.Reader, delimiter: Char, tick: () -> Unit = {}, onRow: (StructuredXlsxRow) -> Unit) {
    val field = StringBuilder()
    val cells = ArrayList<StructuredXlsxCell>()
    var rowNumber = 1
    var column = 0
    var inQuotes = false
    var fieldStarted = false
    var pendingQuote = false

    fun endField() {
      val value = field.toString()
      if (value.isNotEmpty()) {
        val address = StructuredXlsxReader.columnName(column) + rowNumber
        cells += StructuredXlsxCell(address, "s", value, value)
      }
      field.setLength(0)
      column++
      fieldStarted = false
    }

    fun endRow() {
      endField()
      if (cells.isNotEmpty()) onRow(StructuredXlsxRow(rowNumber, ArrayList(cells)))
      cells.clear()
      column = 0
      rowNumber++
      if (rowNumber % 2000 == 0) tick()
    }

    var c = reader.read()
    var lastWasCr = false
    var any = false
    while (c >= 0) {
      val ch = c.toChar()
      any = true
      if (inQuotes) {
        if (pendingQuote) {
          pendingQuote = false
          if (ch == '"') {
            field.append('"')
            c = reader.read(); continue
          }
          inQuotes = false
          // fall through: this character is handled outside quotes
        } else if (ch == '"') {
          pendingQuote = true
          c = reader.read(); continue
        } else {
          field.append(ch)
          c = reader.read(); continue
        }
      }
      when {
        ch == '"' && !fieldStarted && field.isEmpty() -> { inQuotes = true; fieldStarted = true }
        ch == delimiter -> endField()
        ch == '\n' -> { if (!lastWasCr) endRow() }
        ch == '\r' -> endRow()
        else -> { field.append(ch); fieldStarted = true }
      }
      lastWasCr = ch == '\r'
      c = reader.read()
    }
    if (any && (field.isNotEmpty() || cells.isNotEmpty() || column > 0)) endRow()
  }

  internal fun detectCharset(head: ByteArray): Pair<Charset, Int> {
    if (head.size >= 3 && head[0] == 0xEF.toByte() && head[1] == 0xBB.toByte() && head[2] == 0xBF.toByte()) return Charsets.UTF_8 to 3
    if (head.size >= 2 && head[0] == 0xFF.toByte() && head[1] == 0xFE.toByte()) return Charsets.UTF_16LE to 2
    if (head.size >= 2 && head[0] == 0xFE.toByte() && head[1] == 0xFF.toByte()) return Charsets.UTF_16BE to 2
    // A sniff window can end inside a UTF-8 sequence: ignore up to 3 trailing bytes when checking.
    val decoder = Charsets.UTF_8.newDecoder()
      .onMalformedInput(CodingErrorAction.REPORT)
      .onUnmappableCharacter(CodingErrorAction.REPORT)
    val checkLength = if (head.size == SNIFF_BYTES) (head.size - 3).coerceAtLeast(0) else head.size
    return try {
      decoder.decode(ByteBuffer.wrap(head, 0, checkLength))
      Charsets.UTF_8 to 0
    } catch (e: CharacterCodingException) {
      (runCatching { Charset.forName("windows-1256") }.getOrNull() ?: Charsets.ISO_8859_1) to 0
    }
  }

  /** The candidate that splits the first lines into the same number (> 1) of fields most consistently. */
  internal fun detectDelimiter(sample: String): Char {
    val lines = sample.lineSequence().filter { it.isNotBlank() }.take(20).toList()
    if (lines.isEmpty()) return ','
    var best = ','
    var bestScore = -1
    for (d in charArrayOf(',', ';', '\t', '|')) {
      // The usual field count (title lines above the header have fewer) and how many lines agree with it.
      val counts = lines.map { line -> countOutsideQuotes(line, d) }.filter { it > 0 }
      if (counts.isEmpty()) continue
      val (usual, consistent) = counts.groupingBy { it }.eachCount().maxWith(compareBy({ it.value }, { it.key })).toPair()
      val score = consistent * 100 + usual
      if (score > bestScore) {
        bestScore = score
        best = d
      }
    }
    return best
  }

  private fun countOutsideQuotes(line: String, d: Char): Int {
    var n = 0
    var q = false
    for (ch in line) {
      if (ch == '"') q = !q else if (ch == d && !q) n++
    }
    return n
  }
}
