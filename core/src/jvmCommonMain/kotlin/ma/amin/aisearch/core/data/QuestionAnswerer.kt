package ma.amin.aisearch.core.data

/** The answer to one question, with the query it was understood as. */
sealed class Answer {
  abstract val question: ParsedQuestion

  /** Matching records. [relaxed] means nothing matched as asked, so column-specific words were looked for in any column. */
  data class Records(override val question: ParsedQuestion, val page: RecordPage, val relaxed: Boolean = false) : Answer()
  data class Count(override val question: ParsedQuestion, val count: Int, val relaxed: Boolean = false) : Answer()
  data class Groups(override val question: ParsedQuestion, val report: GroupReport) : Answer()
  data class Duplicates(override val question: ParsedQuestion, val result: DuplicateResult) : Answer()
  data class Aggregate(override val question: ParsedQuestion, val result: AggregateResult) : Answer()
}

/** Runs a [ParsedQuestion] against the imported records. */
class QuestionAnswerer(private val engine: RecordQueryEngine) {

  fun answer(question: ParsedQuestion, importIds: Set<Long> = emptySet(), pageSize: Int = 50): Answer {
    val filter = RecordFilter(question.conditions, importIds)
    return when (question.intent) {
      Intent.COUNT -> {
        val n = engine.count(filter)
        if (n == 0) relax(question)?.let { r -> engine.count(RecordFilter(r.conditions, importIds)).takeIf { it > 0 }?.let { return Answer.Count(r, it, true) } }
        Answer.Count(question, n)
      }
      Intent.GROUP_COUNT -> Answer.Groups(question, engine.groups(question.groupBy ?: ColumnRef.ANY, filter))
      Intent.DUPLICATES -> Answer.Duplicates(question, engine.duplicates(question.duplicateColumn ?: ColumnRef.of(MeterField.METER), filter))
      Intent.AGGREGATE -> Answer.Aggregate(
        question,
        engine.aggregate(question.aggregate ?: AggregateFn.SUM, question.aggregateColumn ?: ColumnRef.ANY, filter),
      )
      Intent.LIST -> {
        val limit = (question.limit ?: pageSize).coerceIn(1, 5000)
        val page = engine.page(filter, question.sort, 0, limit)
        val capped = if (question.limit != null) page.copy(total = minOf(page.total, question.limit)) else page
        if (capped.total == 0) {
          val r = relax(question)
          if (r != null) {
            val p = engine.page(RecordFilter(r.conditions, importIds), r.sort, 0, limit)
            if (p.total > 0) return Answer.Records(r, if (r.limit != null) p.copy(total = minOf(p.total, r.limit)) else p, true)
          }
        }
        Answer.Records(question, capped)
      }
    }
  }

  /**
   * A looser reading when the strict one finds nothing: words tied to a column are looked for in any column, exact values
   * become "contains". Returns null when there is nothing to loosen.
   */
  fun relax(question: ParsedQuestion): ParsedQuestion? {
    var changed = false
    val loosened = question.conditions.map { c ->
      when {
        c.op == CondOp.CONTAINS && !c.column.isAny -> { changed = true; c.copy(column = ColumnRef.ANY) }
        c.op == CondOp.EQUALS && c.column.isAny -> { changed = true; c.copy(op = CondOp.CONTAINS) }
        c.op == CondOp.EQUALS && !c.column.isAny && MeterText.key(c.value).any { it.isLetter() } -> {
          changed = true
          c.copy(op = CondOp.CONTAINS)
        }
        else -> c
      }
    }
    if (!changed) return null
    // A column whose value was not found may have been what the person wanted to see ("عنوان محمد العلوي").
    val shown = question.show + question.conditions.filter { it.op == CondOp.CONTAINS && !it.column.isAny }.map { it.column }
    return question.copy(conditions = loosened, show = shown.distinct())
  }
}
