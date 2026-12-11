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

    /** The field a header names, or null for any other column. */
    fun detect(header: String): MeterField? {
      val k = MeterText.key(header)
      if (k.isEmpty()) return null
      // Readings, dates and amounts mention the meter ("Index compteur") but are not its number.
      if (NOT_A_FIELD.any { k.contains(it) }) return null
      for ((field, words) in RULES) {
        for (w in words) {
          // Two-letter Arabic words ("حي") only as the whole header, so they do not fire inside longer words.
          if (w.length <= 2) { if (k == w || k == "ال$w") return field } else if (k.contains(w)) return field
        }
      }
      return null
    }
  }
}
