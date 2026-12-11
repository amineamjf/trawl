package ma.amin.aisearch.core.data

/**
 * Text rules shared by import and search, so a value is always compared the way it was stored.
 *
 * - Arabic-Indic (٠-٩) and Eastern Arabic-Indic (۰-۹) digits become Latin digits; leading zeros are never removed.
 * - Letters are lower-cased; Arabic letter variants are folded (أ إ آ ٱ → ا, ة → ه, ى → ي, ؤ → و, ئ → ي) and
 *   diacritics/tatweel are dropped, so "أمين" and "امين" match. Latin accents are folded (é → e).
 */
object MeterText {
  /** Letters and digits only: "N° 000-123" → "n000123". Used for exact and prefix matching. */
  fun key(value: String): String = buildString(value.length) {
    for (ch in fold(value)) if (ch.isLetterOrDigit()) append(ch)
  }

  /** Folded text that keeps word boundaries (anything not a letter or digit becomes one space), for word search. */
  fun words(value: String): String {
    val out = StringBuilder(value.length)
    var space = true
    for (ch in fold(value)) {
      if (ch.isLetterOrDigit()) {
        out.append(ch)
        space = false
      } else if (!space) {
        out.append(' ')
        space = true
      }
    }
    if (out.isNotEmpty() && out[out.length - 1] == ' ') out.setLength(out.length - 1)
    return out.toString()
  }

  fun isAllDigits(value: String): Boolean = value.isNotEmpty() && value.all { it in '0'..'9' }

  /**
   * The keys a number may be stored under: as typed, without leading zeros, and for Moroccan-style phone numbers the
   * national (06...), bare (6...) and international (2126...) forms, so "0612345678" finds "+212 6 12 34 56 78".
   */
  fun numberVariants(key: String): Set<String> {
    if (!isAllDigits(key)) return setOf(key)
    val out = LinkedHashSet<String>()
    out += key
    val stripped = key.trimStart('0').ifEmpty { "0" }
    out += stripped
    // "123" also finds "000123": the same number stored with leading zeros (up to 16 digits in all).
    for (zeros in 1..(16 - stripped.length).coerceAtMost(12)) out += "0".repeat(zeros) + stripped
    val national = when {
      key.startsWith("00212") && key.length == 14 -> key.substring(5)
      key.startsWith("212") && key.length == 12 -> key.substring(3)
      key.startsWith("0") && key.length == 10 -> key.substring(1)
      else -> null
    }
    if (national != null) {
      out += national
      out += "0$national"
      out += "212$national"
      out += "00212$national"
    }
    return out
  }

  /** The value as a number when it is one ("1 250,5" → 1250.5), else null. */
  fun number(value: String): Double? {
    val t = buildString { for (ch in fold(value)) if (ch != ' ' && ch != '\u00A0') append(ch) }
    if (t.isEmpty() || t.length > 30) return null
    val normalized = if (t.count { it == ',' } == 1 && '.' !in t) t.replace(',', '.') else t.replace(",", "")
    return normalized.toDoubleOrNull()
  }

  /** Tokens of folded text (letters and digits runs). */
  fun tokens(value: String): List<String> = words(value).split(' ').filter { it.isNotEmpty() }

  /** Folded text: Arabic-Indic digits, letter variants, case and accents folded; everything else kept. */
  fun foldText(value: String): String = fold(value)

  /** True when a cell holds a number rather than words (used to tell a header row from a data row). */
  fun looksNumeric(value: String): Boolean {
    val k = key(value)
    if (k.isEmpty()) return false
    val digits = k.count { it in '0'..'9' }
    return digits * 2 >= k.length
  }

  private fun fold(value: String): String {
    val out = StringBuilder(value.length)
    for (original in value) {
      val ch = when (original) {
        in '٠'..'٩' -> '0' + (original - '٠')
        in '۰'..'۹' -> '0' + (original - '۰')
        'أ', 'إ', 'آ', 'ٱ' -> 'ا'
        'ة' -> 'ه'
        'ى' -> 'ي'
        'ؤ' -> 'و'
        'ئ' -> 'ي'
        'ـ' -> continue // tatweel
        else -> original
      }
      if (ch in 'ً'..'ٟ' || ch == 'ٰ') continue // Arabic diacritics
      val lower = ch.lowercaseChar()
      out.append(LATIN_FOLD[lower] ?: lower)
    }
    return out.toString()
  }

  private val LATIN_FOLD: Map<Char, Char> = buildMap {
    for (c in "àáâãäå") put(c, 'a')
    for (c in "èéêë") put(c, 'e')
    for (c in "ìíîï") put(c, 'i')
    for (c in "òóôõö") put(c, 'o')
    for (c in "ùúûü") put(c, 'u')
    put('ç', 'c'); put('ñ', 'n'); put('ÿ', 'y')
  }
}

/**
 * The fields a meter file usually has, whatever each file calls the column. A header is mapped to a field by the words in it
 * (French, Arabic and English), so "N° Compteur", "رقم العداد" and "Meter No" are all [METER].
 */
enum class MeterField(val key: String) {
  METER("meter"),
  CONTRACT("contract"),
  CUSTOMER("customer"),
  PHONE("phone"),
  ID_NUMBER("id_number"),
  ADDRESS("address"),
  REGION("region"),
  METER_TYPE("meter_type");

  companion object {
    fun fromKey(key: String?): MeterField? = entries.firstOrNull { it.key == key }

    private val NOT_A_FIELD = listOf(
      "index", "releve", "consommation", "consumption", "reading", "date", "montant", "amount", "solde",
      "قراءه", "استهلاك", "تاريخ", "مبلغ", "رصيد",
    )

    // Checked in this order: the first rule whose word appears in the header wins ("type compteur" is a type, not a meter number).
    private val RULES: List<Pair<MeterField, List<String>>> = listOf(
      METER_TYPE to listOf(
        "type", "نوع", "calibre", "عيار", "marque", "modele", "model", "phase", "technolog", "specification", "مواصفات",
        "puissance", "قدره", "amperage", "tension",
      ),
      PHONE to listOf("telephone", "phone", "gsm", "mobile", "portable", "هاتف", "جوال", "محمول", "tel", "fixe"),
      ID_NUMBER to listOf("cin", "cni", "identite", "بطاقه", "التعريف", "passeport", "passport", "nationalid"),
      METER to listOf("compteur", "عداد", "meter", "cpt", "nserie", "numeroserie", "serial"),
      CONTRACT to listOf("contrat", "contract", "عقد", "police", "abonnement", "اشتراك"),
      ADDRESS to listOf("adresse", "address", "عنوان", "rue", "زنقه", "شارع"),
      REGION to listOf(
        "secteur", "region", "zone", "ville", "city", "commune", "quartier", "district", "agence", "localite", "tournee",
        "منطقه", "مدينه", "جهه", "قطاع", "دائره", "جماعه", "حي",
      ),
      CUSTOMER to listOf(
        "client", "customer", "abonne", "titulaire", "raisonsociale", "nom", "name", "زبون", "عميل", "مشترك", "اسم", "الاسم",
      ),
    )

    private val PREFIX_ONLY = setOf("tel", "cin", "cni", "fixe")

    /** The field a header names, or null for any other column. */
    fun detect(header: String): MeterField? {
      val k = MeterText.key(header)
      if (k.isEmpty()) return null
      // Readings, dates and amounts mention the meter ("Index compteur") but are not its number.
      if (NOT_A_FIELD.any { k.contains(it) }) return null
      for ((field, words) in RULES) {
        for (w in words) {
          // Short words ("حي", "tel", "cin") only as the whole header or its start, so they do not fire inside longer words.
          when {
            w.length <= 2 -> if (k == w || k == "ال$w") return field
            w in PREFIX_ONLY -> if (k.startsWith(w)) return field
            k.contains(w) -> return field
          }
        }
      }
      return null
    }
  }
}
