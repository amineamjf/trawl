package ma.amin.aisearch.core.data

/** What a question asks for. */
enum class Intent { LIST, COUNT, GROUP_COUNT, DUPLICATES, AGGREGATE }

/**
 * A question turned into a query. Everything the parser understood is here, so the app can show it ("I understood: ...")
 * and the person can check it; words it could not place are in [unplaced].
 */
data class ParsedQuestion(
  val text: String,
  val intent: Intent,
  val conditions: List<Condition>,
  /** Columns the person asked to see ("the phone of ..."): shown first on result cards. */
  val show: List<ColumnRef> = emptyList(),
  val sort: List<SortSpec> = emptyList(),
  val limit: Int? = null,
  val groupBy: ColumnRef? = null,
  val aggregate: AggregateFn? = null,
  val aggregateColumn: ColumnRef? = null,
  val duplicateColumn: ColumnRef? = null,
  val unplaced: List<String> = emptyList(),
) {
  val isEmpty: Boolean
    get() = conditions.isEmpty() && intent == Intent.LIST && sort.isEmpty() && show.isEmpty()
}

/**
 * Reads questions written the way people ask them, in Arabic (Fusha and Moroccan Darija), French or English, and turns them
 * into a [ParsedQuestion] against the columns that actually exist in the imported files:
 *
 *  - "ما هو هاتف محمد العلوي" → show the phone column of rows containing "محمد العلوي"
 *  - "كم عدد العدادات في حي السلام" → count rows whose region contains "السلام"
 *  - "العدادات المكررة" → duplicates of the meter column
 *  - "الزبناء الذين ليس لهم هاتف" → rows whose phone is empty
 *  - "الاستهلاك أكبر من 500 في قطاع 3 مرتبة حسب الاسم" → numeric condition + region + sort
 *  - "شحال من عداد ف كل حي" → count per region
 *
 * It runs entirely on the phone, with fixed rules and the files' own column names: nothing is sent anywhere.
 */
class QuestionParser(private val columns: List<ColumnInfo>) {

  private enum class Kw {
    COUNT, GROUP, DUPLICATE, SORT, DESC, ASC, TOP, BOTTOM, SUM, AVG,
    GT, GTE, LT, LTE, BETWEEN, EQ, STARTS, ENDS, CONTAINS, NOT, EMPTY, HAS, OR, AND, ASK, IN,
  }

  private sealed class Tok(val start: Int, val end: Int) {
    class Column(start: Int, end: Int, val ref: ColumnRef, val numeric: Boolean) : Tok(start, end)
    class Key(start: Int, end: Int, val kw: Kw) : Tok(start, end)
    class Num(start: Int, end: Int, val text: String) : Tok(start, end)
    class Word(start: Int, end: Int, val text: String) : Tok(start, end)
    class Stop(start: Int, end: Int) : Tok(start, end)
  }

  private class Phrase(val tokens: List<String>, val ref: ColumnRef, val numeric: Boolean)

  private val vocabulary: List<Phrase> = buildVocabulary()

  fun parse(text: String): ParsedQuestion {
    val original = splitOriginal(text)
    val folded = original.map { MeterText.key(it) }
    val toks = annotate(original, folded)

    var intent = Intent.LIST
    val conditions = ArrayList<Condition>()
    val show = ArrayList<ColumnRef>()
    val sort = ArrayList<SortSpec>()
    var limit: Int? = null
    var groupBy: ColumnRef? = null
    var aggregate: AggregateFn? = null
    var aggregateColumn: ColumnRef? = null
    var duplicate = false
    var duplicateColumn: ColumnRef? = null
    val unplaced = ArrayList<String>()

    // Whole-question keywords.
    if (toks.any { it is Tok.Key && it.kw == Kw.COUNT }) intent = Intent.COUNT
    if (toks.any { it is Tok.Key && it.kw == Kw.DUPLICATE }) duplicate = true

    var currentColumn: Tok.Column? = null
    var columnHasValue = false
    var pendingOp: Kw? = null
    var negate = false
    var orNext = false
    var context: Kw? = null // GROUP, SORT, TOP, BOTTOM, SUM, AVG, NOT, EMPTY, HAS waiting for a column
    var askedBefore = false
    var desc: Boolean? = null
    var lastConditionColumn: ColumnRef? = null
    var lastNumericColumn: ColumnRef? = null
    var pendingNumber: String? = null

    fun closeColumn() {
      val col = currentColumn ?: return
      if (!columnHasValue) {
        if (duplicate && duplicateColumn == null) duplicateColumn = col.ref else if (col.ref !in show) show += col.ref
      }
      currentColumn = null
      columnHasValue = false
    }

    fun addCondition(c: Condition) {
      // "X or Y" on the same column: one condition with both values.
      val previous = conditions.lastOrNull()
      if (orNext && previous != null && previous.column == c.column) {
        val merged = when {
          previous.op in setOf(CondOp.EQUALS, CondOp.ANY_OF) && c.op == CondOp.EQUALS ->
            previous.copy(op = CondOp.ANY_OF, values = previous.values.ifEmpty { listOf(previous.value) } + c.value)
          previous.op in setOf(CondOp.CONTAINS, CondOp.CONTAINS_ANY) && c.op == CondOp.CONTAINS ->
            previous.copy(op = CondOp.CONTAINS_ANY, values = previous.values.ifEmpty { listOf(previous.value) } + c.value)
          else -> null
        }
        if (merged != null) {
          conditions[conditions.lastIndex] = merged
          orNext = false
          return
        }
      }
      orNext = false
      conditions += c
      lastConditionColumn = c.column
    }

    fun textCondition(column: ColumnRef, phrase: String) {
      val op = when (pendingOp) {
        Kw.STARTS -> CondOp.STARTS_WITH
        Kw.ENDS -> CondOp.ENDS_WITH
        Kw.EQ -> CondOp.EQUALS
        else -> CondOp.CONTAINS
      }
      val finalOp = if (negate) (if (op == CondOp.EQUALS) CondOp.NOT_EQUALS else CondOp.NOT_CONTAINS) else op
      addCondition(Condition(column, finalOp, phrase))
      pendingOp = null
      negate = false
    }

    fun numberCondition(number: String) {
      val numericOp = when (pendingOp) {
        Kw.GT -> CondOp.GREATER
        Kw.GTE -> CondOp.GREATER_OR_EQUAL
        Kw.LT -> CondOp.LESS
        Kw.LTE -> CondOp.LESS_OR_EQUAL
        Kw.BETWEEN -> CondOp.BETWEEN
        else -> null
      }
      if (numericOp != null) {
        val column = currentColumn?.ref ?: lastNumericColumn ?: currentColumn?.ref ?: ColumnRef.ANY
        if (numericOp == CondOp.BETWEEN) {
          val first = pendingNumber
          if (first == null) {
            pendingNumber = number
            return
          }
          addCondition(Condition(column, CondOp.BETWEEN, first, number))
          pendingNumber = null
        } else {
          addCondition(Condition(column, numericOp, number))
        }
        if (currentColumn != null) columnHasValue = true
        pendingOp = null
        negate = false
        return
      }
      val col = currentColumn
      when {
        col != null && !columnHasValue -> {
          val op = when (pendingOp) { Kw.STARTS -> CondOp.STARTS_WITH; Kw.ENDS -> CondOp.ENDS_WITH; Kw.CONTAINS -> CondOp.CONTAINS; else -> CondOp.EQUALS }
          addCondition(Condition(col.ref, if (negate) CondOp.NOT_EQUALS else op, number))
          columnHasValue = true
        }
        else -> {
          // A bare number: a meter, contract, phone or customer number, whichever column holds it.
          val op = when (pendingOp) { Kw.STARTS -> CondOp.STARTS_WITH; Kw.ENDS -> CondOp.ENDS_WITH; Kw.CONTAINS -> CondOp.CONTAINS; else -> CondOp.EQUALS }
          addCondition(Condition(ColumnRef.ANY, if (negate) CondOp.NOT_EQUALS else op, number))
        }
      }
      pendingOp = null
      negate = false
    }

    var i = 0
    while (i < toks.size) {
      val t = toks[i]
      when (t) {
        is Tok.Key -> when (t.kw) {
          Kw.ASK -> askedBefore = true
          Kw.COUNT, Kw.DUPLICATE -> Unit
          Kw.GROUP, Kw.SORT, Kw.TOP, Kw.BOTTOM, Kw.SUM, Kw.AVG -> { closeColumn(); context = t.kw }
          Kw.DESC, Kw.ASC -> {
            desc = t.kw == Kw.DESC
            // "sorted by X descending": the direction can come after the column.
            if (sort.isNotEmpty()) sort[sort.lastIndex] = sort.last().copy(descending = desc == true)
          }
          Kw.GT, Kw.GTE, Kw.LT, Kw.LTE, Kw.BETWEEN -> {
            pendingOp = t.kw
            // "between 10 and 20": the "and" belongs to the range.
          }
          Kw.EQ, Kw.STARTS, Kw.ENDS, Kw.CONTAINS -> pendingOp = t.kw
          Kw.NOT -> { negate = true; context = Kw.NOT }
          Kw.EMPTY -> {
            // "... phone empty": the column just named has no value.
            val col = currentColumn
            if (col != null && !columnHasValue) {
              addCondition(Condition(col.ref, CondOp.EMPTY))
              columnHasValue = true
              negate = false
            } else context = Kw.EMPTY
          }
          Kw.HAS -> context = if (negate) Kw.NOT else Kw.HAS
          Kw.OR -> orNext = true
          Kw.AND -> Unit
          Kw.IN -> Unit
        }
        is Tok.Column -> {
          val ctx = context
          when (ctx) {
            Kw.GROUP -> { groupBy = t.ref; context = null; if (intent == Intent.LIST) intent = Intent.GROUP_COUNT }
            Kw.SORT -> { sort += SortSpec(t.ref, desc ?: false); context = null }
            Kw.TOP, Kw.BOTTOM -> { sort += SortSpec(t.ref, ctx == Kw.TOP); if (limit == null) limit = 1; context = null; if (t.ref !in show) show += t.ref }
            Kw.SUM, Kw.AVG -> { aggregate = if (ctx == Kw.SUM) AggregateFn.SUM else AggregateFn.AVG; aggregateColumn = t.ref; context = null }
            Kw.NOT, Kw.EMPTY -> {
              // "without a phone", "ليس له هاتف": empty, unless a value follows ("not in sector 3").
              val next = toks.getOrNull(i + 1)
              if (ctx == Kw.EMPTY || next == null || next is Tok.Key || next is Tok.Column || next is Tok.Stop) {
                closeColumn()
                addCondition(Condition(t.ref, CondOp.EMPTY))
                negate = false
                context = null
              } else {
                closeColumn()
                currentColumn = t
                columnHasValue = false
                context = null
              }
            }
            Kw.HAS -> {
              val next = toks.getOrNull(i + 1)
              closeColumn()
              if (next == null || next is Tok.Key || next is Tok.Column || next is Tok.Stop) {
                addCondition(Condition(t.ref, CondOp.NOT_EMPTY))
              } else {
                currentColumn = t
                columnHasValue = false
              }
              context = null
            }
            else -> {
              if (duplicate && duplicateColumn == null && isNextToDuplicateKeyword(toks, i)) {
                duplicateColumn = t.ref
              } else {
                closeColumn()
                currentColumn = t
                columnHasValue = false
                if (t.numeric) lastNumericColumn = t.ref
                // "ما هو هاتف ..." / "اعطني عنوان ...": the column right after a question word is what is asked for.
                if (askedBefore && isRightAfterAsk(toks, i)) {
                  if (t.ref !in show) show += t.ref
                  columnHasValue = true
                }
              }
            }
          }
        }
        is Tok.Num -> {
          if (context == Kw.TOP || context == Kw.BOTTOM) {
            limit = t.text.toIntOrNull()?.coerceIn(1, 10_000)
          } else {
            numberCondition(t.text)
          }
        }
        is Tok.Word -> {
          // Consecutive words form one value ("محمد العلوي", "حي السلام").
          val words = ArrayList<String>()
          var j = i
          while (j < toks.size && toks[j] is Tok.Word) {
            words += (toks[j] as Tok.Word).text
            j++
          }
          val phrase = words.joinToString(" ")
          val col = currentColumn
          val orColumn = lastConditionColumn
          when {
            orNext && orColumn != null && (col == null || columnHasValue) -> textCondition(orColumn, phrase)
            col != null && !columnHasValue && !col.numeric -> {
              textCondition(col.ref, phrase)
              columnHasValue = true
            }
            col != null && !columnHasValue && col.numeric -> {
              // "هاتف محمد": a number column followed by words is what is asked for, the words find the row.
              if (col.ref !in show) show += col.ref
              columnHasValue = true
              textCondition(ColumnRef.ANY, phrase)
            }
            context == Kw.NOT -> {
              negate = true
              textCondition(lastConditionColumn?.takeIf { orNext } ?: ColumnRef.ANY, phrase)
              context = null
            }
            else -> textCondition(ColumnRef.ANY, phrase)
          }
          i = j
          continue
        }
        is Tok.Stop -> Unit
      }
      i++
    }
    closeColumn()
    pendingNumber?.let { conditions += Condition(lastNumericColumn ?: ColumnRef.ANY, CondOp.EQUALS, it) }

    if (duplicate) {
      intent = Intent.DUPLICATES
      if (duplicateColumn == null) {
        duplicateColumn = show.firstOrNull() ?: columns.firstOrNull { it.field == MeterField.METER }?.ref
          ?: columns.firstOrNull()?.ref
        show.remove(duplicateColumn)
      }
    } else if (aggregate != null) {
      intent = Intent.AGGREGATE
    } else if (groupBy != null) {
      intent = Intent.GROUP_COUNT
    }
    // A group/duplicate/aggregate column named before its keyword ("الأحياء حسب العدد") is not a column to show.
    show.removeAll { it == groupBy || it == aggregateColumn }

    return ParsedQuestion(
      text = text, intent = intent, conditions = conditions, show = show.distinct(), sort = sort, limit = limit,
      groupBy = groupBy, aggregate = aggregate, aggregateColumn = aggregateColumn, duplicateColumn = duplicateColumn,
      unplaced = unplaced,
    )
  }

  private fun isNextToDuplicateKeyword(toks: List<Tok>, i: Int): Boolean {
    for (d in listOf(-2, -1, 1, 2)) {
      val t = toks.getOrNull(i + d)
      if (t is Tok.Key && t.kw == Kw.DUPLICATE) return true
    }
    return false
  }

  private fun isRightAfterAsk(toks: List<Tok>, i: Int): Boolean {
    var j = i - 1
    while (j >= 0 && toks[j] is Tok.Stop) j--
    val t = toks.getOrNull(j)
    return t is Tok.Key && t.kw == Kw.ASK
  }

  // --- Tokens ---

  /** Words and numbers of the question as typed (digits of any script; "0612-34" stays one number only if joined). */
  private fun splitOriginal(text: String): List<String> {
    val out = ArrayList<String>()
    val cur = StringBuilder()
    for (ch in text) {
      if (ch.isLetterOrDigit() || ch == 'ـ' || (ch in 'ً'..'ٟ')) cur.append(ch)
      else if (cur.isNotEmpty() && (ch == '.' || ch == ',') && cur.last().isDigit()) cur.append(ch) // 12.5 / 1,5
      else {
        if (cur.isNotEmpty()) out += cur.toString().trimEnd('.', ',')
        cur.setLength(0)
        when (ch) {
          '>' -> out += ">"
          '<' -> out += "<"
          '=' -> out += "="
        }
      }
    }
    if (cur.isNotEmpty()) out += cur.toString().trimEnd('.', ',')
    return out.filter { it.isNotEmpty() }
  }

  private fun annotate(original: List<String>, folded: List<String>): List<Tok> {
    val out = ArrayList<Tok>()
    var i = 0
    while (i < folded.size) {
      // Longest keyword phrase first, then the longest column phrase.
      val kw = matchKeyword(folded, i)
      if (kw != null) {
        out += Tok.Key(i, i + kw.second, kw.first)
        i += kw.second
        continue
      }
      val col = matchColumn(folded, i)
      if (col != null) {
        out += Tok.Column(i, i + col.first.tokens.size.coerceAtLeast(col.second), col.first.ref, col.first.numeric)
        i += col.second
        continue
      }
      val raw = original[i]
      val f = folded[i]
      when {
        raw == ">" -> out += Tok.Key(i, i + 1, Kw.GT)
        raw == "<" -> out += Tok.Key(i, i + 1, Kw.LT)
        raw == "=" -> out += Tok.Key(i, i + 1, Kw.EQ)
        f.isEmpty() -> Unit
        f.length > 1 && f[0] == 'و' && f.substring(1).all { it.isDigit() } -> out += Tok.Num(i, i + 1, f.substring(1)) // "و20"
        MeterText.number(raw) != null && f.any { it.isDigit() } && f.all { it.isDigit() } -> {
          // Keep the typed digits (with leading zeros), in Latin digits.
          out += Tok.Num(i, i + 1, MeterText.foldText(raw).filter { it.isDigit() || it == '.' || it == ',' })
        }
        f.any { it.isDigit() } && f.any { it.isLetter() } -> out += Tok.Num(i, i + 1, f) // "A12345", "c-123"
        stem(f) in STOP || f in STOP -> out += Tok.Stop(i, i + 1)
        else -> out += Tok.Word(i, i + 1, raw)
      }
      i++
    }
    return out
  }

  private fun matchKeyword(folded: List<String>, i: Int): Pair<Kw, Int>? {
    var best: Pair<Kw, Int>? = null
    for ((phrase, kw) in KEYWORDS) {
      if (i + phrase.size > folded.size) continue
      var ok = true
      for (k in phrase.indices) {
        val token = folded[i + k]
        if (token != phrase[k] && stripConjunction(token) != phrase[k]) { ok = false; break }
      }
      if (ok && (best == null || phrase.size > best.second)) best = kw to phrase.size
    }
    return best
  }

  private fun matchColumn(folded: List<String>, i: Int): Pair<Phrase, Int>? {
    var best: Pair<Phrase, Int>? = null
    for (p in vocabulary) {
      if (i + p.tokens.size > folded.size) continue
      var ok = true
      for (k in p.tokens.indices) {
        if (stem(folded[i + k]) != p.tokens[k]) { ok = false; break }
      }
      if (ok && (best == null || p.tokens.size > best.second)) best = p to p.tokens.size
    }
    return best
  }

  // --- Vocabulary: the files' own column names, plus the usual words for the recognised fields ---

  private fun buildVocabulary(): List<Phrase> {
    val out = ArrayList<Phrase>()
    val tokenColumns = HashMap<String, MutableSet<String>>() // stem -> columns using it, to find distinctive words
    for (c in columns) {
      val id = c.field?.key ?: c.nameKey
      for (t in MeterText.tokens(c.name).map(::stem)) tokenColumns.getOrPut(t) { HashSet() } += id
    }
    for (c in columns) {
      val numeric = c.numericShare >= 0.8
      val tokens = MeterText.tokens(c.name).map(::stem).filter { it.isNotEmpty() }
      if (tokens.isNotEmpty()) out += Phrase(tokens, c.ref, numeric)
      // Without generic words ("رقم الهاتف" → "هاتف"), and any word that names this column only.
      val meaningful = tokens.filter { it !in GENERIC_HEADER_WORDS }
      if (meaningful.isNotEmpty() && meaningful != tokens) out += Phrase(meaningful, c.ref, numeric)
      for (t in meaningful) {
        if (t.length >= 3 && tokenColumns[t]?.size == 1) out += Phrase(listOf(t), c.ref, numeric)
      }
    }
    for ((field, words) in FIELD_WORDS) {
      val column = columns.firstOrNull { it.field == field } ?: continue
      val numeric = column.numericShare >= 0.8
      for (w in words) out += Phrase(w.split(' ').map { stem(MeterText.key(it)) }, column.ref, numeric)
    }
    return out.distinctBy { it.tokens to it.ref }
  }

  companion object {
    /** Light Arabic stemming: article and attached prepositions off the front, plural and feminine endings off the back. */
    fun stem(token: String): String {
      var t = token
      for (p in listOf("وال", "بال", "فال", "كال", "لل", "ال")) {
        if (t.startsWith(p) && t.length - p.length >= 2) { t = t.substring(p.length); break }
      }
      if (t.length >= 5 && t[0] in "وبفل" && t.substring(1).let { r -> r.startsWith("ال") }) t = t.substring(3)
      for (s in listOf("ات", "ين", "ون", "ه")) {
        if (t.length - s.length >= 3 && t.endsWith(s)) { t = t.substring(0, t.length - s.length); break }
      }
      return t
    }

    private fun stripConjunction(token: String): String =
      if (token.length >= 3 && (token[0] == 'و' || token[0] == 'ف')) token.substring(1) else token

    private fun k(s: String) = MeterText.key(s)

    private val GENERIC_HEADER_WORDS = setOf("رقم", "n", "no", "num", "numero", "code", "de", "du", "la", "le", "des", "nom", "اسم", "id")
      .map { stem(k(it)) }.toSet()

    /** Everyday words for the recognised fields (stemmed when matched). */
    private val FIELD_WORDS: Map<MeterField, List<String>> = mapOf(
      MeterField.METER to listOf("عداد", "عدادات", "رقم العداد", "كونتور", "compteur", "compteurs", "meter", "meters"),
      MeterField.CONTRACT to listOf("عقد", "عقود", "رقم العقد", "اشتراك", "contrat", "contrats", "contract", "police"),
      MeterField.CUSTOMER to listOf(
        "اسم", "الاسم", "اسماء", "الاسماء", "زبون", "زبناء", "زبائن", "مشترك", "مشتركين", "عميل", "عملاء", "صاحب", "client", "clients", "nom",
        "customer", "name",
      ),
      MeterField.PHONE to listOf("هاتف", "رقم الهاتف", "تلفون", "تليفون", "جوال", "نمرة", "portable", "telephone", "tel", "gsm", "phone"),
      MeterField.ID_NUMBER to listOf("بطاقة", "البطاقة الوطنية", "رقم البطاقة", "cin", "carte"),
      MeterField.ADDRESS to listOf("عنوان", "adresse", "address", "زنقة", "شارع"),
      MeterField.REGION to listOf("حي", "احياء", "منطقة", "مناطق", "مدينة", "قطاع", "جماعة", "secteur", "quartier", "zone", "ville", "region"),
      MeterField.METER_TYPE to listOf("نوع", "صنف", "type", "calibre", "عيار"),
    )

    private val KEYWORDS: List<Pair<List<String>, Kw>> = listOf(
      "كم" to Kw.COUNT, "شحال" to Kw.COUNT, "عدد" to Kw.COUNT, "count" to Kw.COUNT, "combien" to Kw.COUNT, "how many" to Kw.COUNT,
      "حسب" to Kw.GROUP, "لكل" to Kw.GROUP, "في كل" to Kw.GROUP, "ف كل" to Kw.GROUP, "par" to Kw.GROUP,
      "per" to Kw.GROUP, "by" to Kw.GROUP, "توزيع" to Kw.GROUP,
      "مكرر" to Kw.DUPLICATE, "مكررة" to Kw.DUPLICATE, "المكررة" to Kw.DUPLICATE, "المكرر" to Kw.DUPLICATE, "المكررين" to Kw.DUPLICATE,
      "مكررين" to Kw.DUPLICATE, "تكرار" to Kw.DUPLICATE, "التكرار" to Kw.DUPLICATE, "متكرر" to Kw.DUPLICATE, "متكررة" to Kw.DUPLICATE,
      "مزدوج" to Kw.DUPLICATE, "doublon" to Kw.DUPLICATE, "doublons" to Kw.DUPLICATE, "duplicate" to Kw.DUPLICATE,
      "duplicates" to Kw.DUPLICATE, "يتكرر" to Kw.DUPLICATE, "تتكرر" to Kw.DUPLICATE,
      "رتب حسب" to Kw.SORT, "مرتبة حسب" to Kw.SORT, "مرتب حسب" to Kw.SORT, "ترتيب حسب" to Kw.SORT, "رتب" to Kw.SORT, "مرتبة" to Kw.SORT,
      "trier par" to Kw.SORT, "trie par" to Kw.SORT, "sort by" to Kw.SORT, "order by" to Kw.SORT,
      "تنازلي" to Kw.DESC, "تنازليا" to Kw.DESC, "desc" to Kw.DESC, "decroissant" to Kw.DESC,
      "تصاعدي" to Kw.ASC, "تصاعديا" to Kw.ASC, "asc" to Kw.ASC, "croissant" to Kw.ASC,
      "اعلى" to Kw.TOP, "اكبر" to Kw.TOP, "اكثر" to Kw.TOP, "اقصى" to Kw.TOP, "top" to Kw.TOP, "highest" to Kw.TOP,
      "اقل" to Kw.BOTTOM, "اصغر" to Kw.BOTTOM, "ادنى" to Kw.BOTTOM, "lowest" to Kw.BOTTOM,
      "مجموع" to Kw.SUM, "اجمالي" to Kw.SUM, "total" to Kw.SUM, "somme" to Kw.SUM, "sum" to Kw.SUM,
      "متوسط" to Kw.AVG, "معدل" to Kw.AVG, "moyenne" to Kw.AVG, "average" to Kw.AVG,
      "اكبر من" to Kw.GT, "اكثر من" to Kw.GT, "اعلى من" to Kw.GT, "فوق" to Kw.GT, "يفوق" to Kw.GT, "يتجاوز" to Kw.GT, "تتجاوز" to Kw.GT,
      "superieur a" to Kw.GT, "plus de" to Kw.GT, "more than" to Kw.GT, "greater than" to Kw.GT, "over" to Kw.GT,
      "اقل من" to Kw.LT, "اصغر من" to Kw.LT, "ادنى من" to Kw.LT, "تحت" to Kw.LT, "دون" to Kw.LT,
      "inferieur a" to Kw.LT, "moins de" to Kw.LT, "less than" to Kw.LT, "under" to Kw.LT,
      "على الاقل" to Kw.GTE, "at least" to Kw.GTE, "au moins" to Kw.GTE,
      "على الاكثر" to Kw.LTE, "at most" to Kw.LTE, "au plus" to Kw.LTE,
      "بين" to Kw.BETWEEN, "ما بين" to Kw.BETWEEN, "between" to Kw.BETWEEN, "entre" to Kw.BETWEEN,
      "يساوي" to Kw.EQ, "تساوي" to Kw.EQ, "هو بالضبط" to Kw.EQ, "equals" to Kw.EQ,
      "يبدا ب" to Kw.STARTS, "يبدا" to Kw.STARTS, "تبدا" to Kw.STARTS, "تبدا ب" to Kw.STARTS, "commence par" to Kw.STARTS,
      "starts with" to Kw.STARTS, "begins with" to Kw.STARTS,
      "ينتهي ب" to Kw.ENDS, "ينتهي" to Kw.ENDS, "تنتهي" to Kw.ENDS, "ends with" to Kw.ENDS, "finit par" to Kw.ENDS,
      "يحتوي على" to Kw.CONTAINS, "يحتوي" to Kw.CONTAINS, "تحتوي" to Kw.CONTAINS, "يتضمن" to Kw.CONTAINS, "contient" to Kw.CONTAINS,
      "contains" to Kw.CONTAINS,
      "ليس" to Kw.NOT, "ليست" to Kw.NOT, "لا" to Kw.NOT, "غير" to Kw.NOT, "بدون" to Kw.NOT, "بلا" to Kw.NOT, "ما عندوش" to Kw.NOT,
      "ماعندوش" to Kw.NOT, "ما عندهمش" to Kw.NOT, "sans" to Kw.NOT, "without" to Kw.NOT, "not" to Kw.NOT,
      "لا يوجد" to Kw.NOT, "ليس له" to Kw.NOT, "ليس لهم" to Kw.NOT, "ليس لها" to Kw.NOT, "ليس لديه" to Kw.NOT, "ليس لديهم" to Kw.NOT,
      "فارغ" to Kw.EMPTY, "فارغة" to Kw.EMPTY, "ناقص" to Kw.EMPTY, "ناقصة" to Kw.EMPTY, "غير موجود" to Kw.EMPTY, "vide" to Kw.EMPTY,
      "empty" to Kw.EMPTY, "missing" to Kw.EMPTY, "manquant" to Kw.EMPTY,
      "له" to Kw.HAS, "لهم" to Kw.HAS, "لها" to Kw.HAS, "لديه" to Kw.HAS, "لديهم" to Kw.HAS, "عنده" to Kw.HAS, "عندهم" to Kw.HAS,
      "with" to Kw.HAS, "avec" to Kw.HAS,
      "او" to Kw.OR, "أو" to Kw.OR, "ou" to Kw.OR, "or" to Kw.OR,
      "ما هو" to Kw.ASK, "ما هي" to Kw.ASK, "ماهو" to Kw.ASK, "ماهي" to Kw.ASK, "ما" to Kw.ASK, "اعطني" to Kw.ASK, "اعطيني" to Kw.ASK,
      "عطيني" to Kw.ASK, "اعرض" to Kw.ASK, "اظهر" to Kw.ASK, "شنو" to Kw.ASK, "اشنو" to Kw.ASK, "شنو هو" to Kw.ASK, "شنو هي" to Kw.ASK,
      "بغيت" to Kw.ASK, "اريد" to Kw.ASK, "جيب" to Kw.ASK, "quel est" to Kw.ASK, "quelle est" to Kw.ASK, "what is" to Kw.ASK,
      "show" to Kw.ASK, "donne moi" to Kw.ASK, "affiche" to Kw.ASK, "ابحث عن" to Kw.ASK,
      "في" to Kw.IN, "ف" to Kw.IN, "dans" to Kw.IN, "in" to Kw.IN,
    ).map { (phrase, kw) -> phrase.split(' ').map { k(it) } to kw }

    /** Words that carry no condition: question words, "records", "the", connectives. */
    private val STOP: Set<String> = listOf(
      "من", "هل", "واش", "اين", "فين", "هو", "هي", "هم", "الذي", "التي", "الذين", "اللي", "لي", "ديال", "ديال", "عن", "على", "الى",
      "ل", "ب", "و", "ثم", "مع", "جميع", "الكل", "سجل", "سجلات", "صف", "صفوف", "بيانات", "معلومات", "تفاصيل", "قائمه", "لائحه",
      "يوجد", "توجد", "كاين", "كاينين", "ابحث", "بحث", "قلب", "عليه", "عليها", "منه", "منها", "the", "a", "an", "of", "for", "le", "la",
      "les", "des", "de", "du", "un", "une", "et", "and", "is", "are", "all", "tous", "toutes", "liste", "list", "records", "rows",
      "lignes", "nombre", "number", "ذات", "ذو",
    ).map { stem(k(it)) }.toSet() + setOf("و")
  }
}
