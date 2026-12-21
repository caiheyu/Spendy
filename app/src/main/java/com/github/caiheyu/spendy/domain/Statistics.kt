package com.github.caiheyu.spendy.domain

import java.time.*
import java.time.temporal.ChronoUnit
import java.math.BigDecimal
import kotlin.math.*

data class DateRange(val start: LocalDate, val end: LocalDate) {
    val startText get() = start.toString()
    val endText get() = end.toString()
}
data class TrendBucket(val start: String, val end: String, val label: String,
    val expense: Long?, val recovery: Long?, val income: Long?) {
    val netExpense get() = expense?.minus(recovery ?: 0)
    val balance get() = income?.minus(netExpense ?: 0)
}

object Statistics {
    fun range(mode: String, anchor: LocalDate): DateRange = when (mode) {
        "week" -> anchor.minusDays((anchor.dayOfWeek.value - 1).toLong()).let { DateRange(it, it.plusDays(6)) }
        "year" -> DateRange(LocalDate.of(anchor.year, 1, 1), LocalDate.of(anchor.year, 12, 31))
        else -> YearMonth.from(anchor).let { DateRange(it.atDay(1), it.atEndOfMonth()) }
    }
    fun shift(mode: String, anchor: LocalDate, amount: Long): LocalDate = when (mode) {
        "week" -> anchor.plusWeeks(amount); "year" -> anchor.withDayOfYear(1).plusYears(amount)
        else -> anchor.withDayOfMonth(1).plusMonths(amount)
    }
    fun buckets(s: LedgerState, range: DateRange, mode: String, today: LocalDate = LocalDate.now()): List<TrendBucket> {
        val points = Ledger.project(s).filter { it.date in range.startText..range.endText }
        val days = ChronoUnit.DAYS.between(range.start, range.end) + 1
        val unit = if (mode == "year" || days > 186) "month" else if (mode == "custom" && days > 62) "week" else "day"
        val result = mutableListOf<TrendBucket>()
        var start = range.start
        while (start <= range.end) {
            val end = minOf(range.end, when (unit) { "month" -> YearMonth.from(start).atEndOfMonth(); "week" -> start.plusDays(6); else -> start })
            val part = points.filter { it.date in start.toString()..end.toString() }
            result += TrendBucket(start.toString(), end.toString(), if (unit == "month") "${start.monthValue}月" else "${start.monthValue}/${start.dayOfMonth}",
                if (start > today) null else part.filter { it.type == "expense" && it.amount > 0 }.sumOf { it.amount },
                if (start > today) null else -part.filter { it.type == "expense" && it.amount < 0 }.sumOf { it.amount },
                if (start > today) null else part.filter { it.type == "income" }.sumOf { it.amount })
            start = end.plusDays(1)
        }
        return result
    }
    fun comparison(s: LedgerState, r: DateRange, mode: String, type: String, today: LocalDate = LocalDate.now()): String {
        if (r.start > today) return "尚未开始"
        val cutoff = minOf(r.end, today)
        val current = Ledger.project(s).filter { it.type == type && it.date in r.startText..cutoff.toString() }.sumOf { it.amount }
        val previous = when (mode) {
            "month" -> DateRange(r.start.minusMonths(1), minOf(r.start.minusDays(1), cutoff.minusMonths(1)))
            "year" -> DateRange(r.start.minusYears(1), cutoff.minusYears(1))
            "week" -> DateRange(r.start.minusWeeks(1), cutoff.minusWeeks(1))
            else -> { val duration = ChronoUnit.DAYS.between(r.start, r.end) + 1; DateRange(r.start.minusDays(duration), cutoff.minusDays(duration)) }
        }
        val prev = Ledger.project(s).filter { it.type == type && it.date in previous.startText..previous.endText }.sumOf { it.amount }
        if (prev <= 0) return "上期基数不足，暂不比较"
        val delta = current - prev
        return (if (mode == "year") "同比" else "较上期") + (if (delta > 0) " ↑ " else " ↓ ") + Money.percent(kotlin.math.abs(delta), prev) + if (cutoff < r.end) " · 同进度" else ""
    }
    /** Amount per tag, largest first; bills without any tag are totalled under a null key. A bill with several tags counts under each of them. */
    fun tagDistribution(points: List<StatPoint>): List<Pair<String?, Long>> =
        points.flatMap { p -> (if (p.tagIds.isEmpty()) listOf<String?>(null) else p.tagIds).map { it to p.amount } }
            .groupBy({ it.first }, { it.second }).map { it.key to it.value.sumOf { v -> v } }.filter { it.second != 0L }.sortedByDescending { kotlin.math.abs(it.second) }
    // Steps that read well on an axis, in minor units.
    private val NiceSteps = (0..15).flatMap { n -> val scale = 10.0.pow(n).toLong(); listOf(1L, 2L, 4L, 5L).map { it * scale } }
    /** Gridline values in minor units for a chart: round steps, giving five to eight cells from zero or below up to the largest value. */
    fun axisTicks(values: List<Long>): List<Long> {
        val high = maxOf(0L, values.maxOrNull() ?: 0L)
        val low = minOf(0L, values.minOrNull() ?: 0L)
        if (high == low) return listOf(0L, 2_000L, 4_000L, 6_000L, 8_000L, 10_000L)
        fun bottom(step: Long) = Math.floorDiv(low, step) * step
        fun cells(step: Long): Int {
            val base = bottom(step)
            var top = (high + step - 1) / step * step
            if (top <= base) top = base + step
            return ((top - base) / step).toInt()
        }
        // The coarsest step that still shows five cells; one step up would show at most four.
        var i = NiceSteps.lastIndex
        while (i > 0 && cells(NiceSteps[i]) < 5) i--
        val step = NiceSteps[i]
        return List(cells(step) + 1) { bottom(step) + it * step }
    }
    /** Gridlines that carry a label: all of them, or every second one from eight cells on, so the texts cannot touch. */
    fun axisLabelIndices(ticks: List<Long>): List<Int> {
        val stride = if (ticks.size > 8) 2 else 1
        return ticks.indices.filter { (it - (ticks.size - 1) % stride) % stride == 0 }
    }
    /** Gridline text in one unit for the whole axis, so no label is long enough to wrap: yuan, then 万, then 亿. */
    fun axisLabels(ticks: List<Long>, indices: List<Int> = axisLabelIndices(ticks)): List<String> {
        val largest = ticks.maxOfOrNull { kotlin.math.abs(it) } ?: 0L
        val (unit, suffix) = when { largest >= 10_000_000_000L -> 10_000_000_000L to "亿"; largest >= 1_000_000L -> 1_000_000L to "万"; else -> 100L to "" }
        return indices.map { tick -> if (ticks[tick] == 0L) "0" else BigDecimal(ticks[tick]).divide(BigDecimal(unit)).stripTrailingZeros().toPlainString().replace('-', '−') + suffix }
    }
    // Steps between x labels that follow the calendar: a few days, a week, ten days, half a month.
    private val XSteps = listOf(1, 2, 3, 5, 7, 10, 14, 15, 20, 30)
    /** Points that get an x label: every n-th from the first as densely as the label [widths] allow at [spacing] pixels per point, and always the last. */
    fun xLabelIndices(spacing: Float, widths: List<Float>, gap: Float): List<Int> {
        val count = widths.size
        if (count <= 2) return (0 until count).toList()
        // The end labels sit flush against the plot edges instead of hanging over them.
        fun fits(a: Int, b: Int) = (b - a) * spacing >= (if (a == 0) widths[a] else widths[a] / 2) + (if (b == count - 1) widths[b] else widths[b] / 2) + gap
        return XSteps.asSequence().map { step ->
            val regular = (0 until count - 1 step step).toList()
            // The last point is named even off the rhythm; a regular label it crowds out gives way.
            val kept = if (step > 1 && regular.size > 1 && !fits(regular.last(), count - 1)) regular.dropLast(1) else regular
            kept + (count - 1)
        }.firstOrNull { it.zipWithNext().all { (a, b) -> fits(a, b) } } ?: listOf(0, count - 1)
    }
}
