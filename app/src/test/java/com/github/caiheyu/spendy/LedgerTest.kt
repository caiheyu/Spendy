package com.github.caiheyu.spendy

import com.github.caiheyu.spendy.domain.*
import com.github.caiheyu.spendy.ui.keypad
import org.junit.Assert.*
import org.junit.Test
import java.time.LocalDate

class LedgerTest {
    private fun base() = Ledger.seed().let { it.copy(accounts = listOf(
        it.accounts.first().copy(openedOn = "2020-01-01", openingBalanceMinor = 100_000),
        Account(id = "b", name = "银行卡", openedOn = "2020-01-01"))) }
    private fun expense() = Entry(id = "expense", amountMinor = 10_000, date = "2024-01-20", accountId = "a-cash", categoryId = "c-food", tagIds = listOf("t-work"), reimbursable = true)
    private fun refund(kind: String = "refund", amount: Long = -3000) = Entry(id = newId(), kind = kind, amountMinor = amount,
        date = "2024-02-10", accountId = "b", categoryId = "c-food", tagIds = listOf("t-work"), originalId = "expense")
    private fun fails(block: () -> Unit) { assertThrows(IllegalArgumentException::class.java) { block() } }

    @Test fun moneyUsesExactMinorUnits() { assertEquals(29L, Money.parse("0.29")); assertEquals(30L, Money.evaluate("0.1+0.2")); assertEquals(1750L, Money.evaluate("20-2.50")); assertEquals("-1.25", Money.decimal(-125)) }
    @Test fun moneyRejectsExcessPrecisionAndExponent() { listOf("1.001", "1e3", "NaN", "", "9999999999999").forEach { raw -> fails { Money.parse(raw) } } }
    @Test fun calculatorHandlesDecimalAndOperations() { assertEquals("0.", keypad("", ".")); assertEquals("1-", keypad("1+", "−")); assertEquals("0.12", keypad("0.12", "3")); assertEquals(100L, Money.evaluate("1.")); assertEquals(50L, Money.evaluate("1-0.50")) }
    @Test fun draftRetryHasStableId() { val d = EntryDraft(expression = "10", accountId = "a-cash"); assertEquals(d.toEntry().id, d.toEntry().id) }
    @Test fun negativeAdjustmentCanBeEdited() { val e = Entry(type = "adjustment", amountMinor = -1234, accountId = "a-cash"); assertEquals(-1234L, EntryDraft.from(e).toEntry().amountMinor) }
    @Test fun transferOnlyReducesNetByFee() {
        val s = Ledger.save(base(), Entry(type = "transfer", amountMinor = 20_000, feeMinor = 100, feeCategoryId = "c-fee", date = "2024-01-01", accountId = "a-cash", toAccountId = "b"))
        assertEquals(99_900L, Ledger.net(s)); assertEquals(79_900L, Ledger.balance(s, "a-cash")); assertEquals(20_000L, Ledger.balance(s, "b"))
        assertEquals(Totals(100, 0), Ledger.totals(s, "2024-01-01", "2024-12-31"))
    }
    @Test fun transferFeeCannotBeExcludedAsOrdinarySpending() {
        val s = Ledger.save(base(), Entry(type = "transfer", amountMinor = 1000, feeMinor = 10, feeCategoryId = "c-fee", countInStats = false, date = "2024-01-01", accountId = "a-cash", toAccountId = "b"))
        assertEquals(10L, Ledger.project(s).single().amount)
    }
    @Test fun sameAccountTransferRejected() { fails { Ledger.save(base(), Entry(type = "transfer", amountMinor = 1000, date = "2024-01-01", accountId = "a-cash", toAccountId = "a-cash")) } }
    @Test fun excludedExpenseStillChangesBalance() {
        val s = Ledger.save(base(), expense().copy(countInStats = false)); assertEquals(90_000L, Ledger.net(s)); assertEquals(Totals(), Ledger.totals(s, "2024-01-01", "2024-12-31"))
    }
    @Test fun crossMonthRefundOffsetsTheOriginalPeriod() {
        val s = Ledger.save(Ledger.save(base(), expense()), refund())
        assertEquals(7_000L, Ledger.totals(s, "2024-01-01", "2024-01-31").expense)
        assertEquals(0L, Ledger.totals(s, "2024-02-01", "2024-02-29").expense)
        assertEquals(0L, Ledger.totals(s, "2024-02-01", "2024-02-29").income)
        assertEquals(93_000L, Ledger.net(s)); assertEquals(3000L, Ledger.balance(s, "b"))
    }
    @Test fun refundAndReimbursementShareOneLimit() {
        var s = Ledger.save(base(), expense()); s = Ledger.save(s, refund()); s = Ledger.save(s, refund("reimbursement", -7000))
        assertEquals(0L, Ledger.pending(s, expense())); val final = s
        fails { Ledger.save(final, refund(amount = -1)) }
    }
    @Test fun reimbursementRequiresEligibility() { val s = Ledger.save(base(), expense().copy(reimbursable = false)); fails { Ledger.save(s, refund("reimbursement")) } }
    @Test fun eligibilityCannotBeRemovedAfterRecovery() { var s = Ledger.save(base(), expense()); s = Ledger.save(s, refund("reimbursement")); val result = s; fails { Ledger.save(result, expense().copy(reimbursable = false)) } }
    @Test fun originalChangesPropagateToRecovery() {
        var s = Ledger.save(base(), expense()); s = Ledger.save(s, refund())
        s = Ledger.save(s, expense().copy(categoryId = "c-shop", tagIds = listOf("t-online"), countInStats = false))
        val linked = s.transactions.first { it.originalId != null }; assertEquals("c-shop", linked.categoryId); assertEquals(listOf("t-online"), linked.tagIds); assertFalse(linked.countInStats)
    }
    @Test fun recoveryCannotPrecedeOriginal() { fails { Ledger.save(Ledger.save(base(), expense()), refund().copy(date = "2024-01-01")) } }
    @Test fun shrinkingOriginalBelowRecoveryRejected() { val s = Ledger.save(Ledger.save(base(), expense()), refund()); fails { Ledger.save(s, expense().copy(amountMinor = 1000)) } }
    @Test fun deletingOriginalCascadesToBothKinds() {
        var s = Ledger.save(base(), expense()); s = Ledger.save(s, refund()); s = Ledger.save(s, refund("reimbursement"))
        val deleted = Ledger.delete(s, setOf("expense")); assertTrue(deleted.transactions.isEmpty()); assertEquals(100_000L, Ledger.net(deleted))
    }
    @Test fun dateAndOpeningBoundariesEnforced() {
        assertEquals(0L, Ledger.balance(base(), "a-cash", "2019-12-31"))
        fails { Ledger.save(base(), expense().copy(date = "2019-12-31")) }; fails { Ledger.save(base(), expense().copy(date = LocalDate.now().plusDays(1).toString())) }
    }
    @Test fun zeroOpeningAccountsAllowHistoricalIncomeAndExpenses() {
        val date = LocalDate.now().minusDays(2).toString()
        var s = Ledger.save(Ledger.seed(), expense().copy(date = date))
        assertEquals(-10_000L, Ledger.balance(s, "a-cash", date))
        s = Ledger.save(s, Entry(type = "income", amountMinor = 25_000, date = date, accountId = "a-cash", categoryId = "c-salary"))
        assertEquals(15_000L, Ledger.balance(s, "a-cash", date))
        assertEquals(15_000L, Ledger.net(s))
        assertEquals(0L, Ledger.balance(s, "a-cash", LocalDate.parse(date).minusDays(1).toString()))
        assertEquals(Totals(10_000, 25_000), Ledger.totals(s, date, date))
    }
    @Test fun existingEntryCanBeMovedBeforeZeroOpeningDate() {
        val today = LocalDate.now().toString()
        val earlier = LocalDate.now().minusDays(2).toString()
        val entry = expense().copy(date = today)
        val s = Ledger.save(Ledger.save(Ledger.seed(), entry), EntryDraft.from(entry).copy(date = earlier).toEntry())
        assertEquals(1, s.transactions.size)
        assertEquals(earlier, s.entry(entry.id)?.date)
        assertEquals(-10_000L, Ledger.balance(s, "a-cash", earlier))
        assertEquals(Totals(), Ledger.totals(s, today, today))
    }
    @Test fun historicalTransferIncludesBothZeroOpeningAccountsAndFee() {
        val date = LocalDate.now().minusDays(2).toString()
        val seed = Ledger.seed().let { it.copy(accounts = it.accounts + Account(id = "b", name = "卡")) }
        val s = Ledger.save(seed, Entry(type = "transfer", amountMinor = 10_000, date = date,
            accountId = "a-cash", toAccountId = "b", feeMinor = 100, feeCategoryId = "c-fee"))
        assertEquals(-10_100L, Ledger.balance(s, "a-cash", date))
        assertEquals(10_000L, Ledger.balance(s, "b", date))
        assertEquals(-100L, Ledger.net(s, date))
    }
    @Test fun historicalTransferCannotPrecedeNonzeroTargetOpeningBalance() {
        val seed = Ledger.seed().let { it.copy(accounts = it.accounts + Account(id = "b", name = "卡", openingBalanceMinor = 1000)) }
        val error = assertThrows(IllegalArgumentException::class.java) {
            Ledger.save(seed, Entry(type = "transfer", amountMinor = 100, date = LocalDate.now().minusDays(2).toString(), accountId = "a-cash", toAccountId = "b"))
        }
        assertTrue(error.message!!.contains("卡"))
        assertTrue(error.message!!.contains("期初生效日"))
    }
    @Test fun historicalDatesStillRespectSupportedRange() {
        val entry = expense().copy(date = "1900-01-01")
        assertEquals(-10_000L, Ledger.balance(Ledger.save(Ledger.seed(), entry), "a-cash", entry.date))
        fails { Ledger.save(Ledger.seed(), entry.copy(date = "1899-12-31")) }
    }
    @Test fun negativeBalancesAreLegitimate() { val s = Ledger.save(base(), expense().copy(amountMinor = 200_000)); assertEquals(-100_000L, Ledger.net(s)) }
    @Test fun archivedReferenceCanBePreservedButNotNewlyAssigned() {
        var s = Ledger.save(base(), expense()); s = s.copy(categories = s.categories.map { if (it.id == "c-food") it.copy(archived = true) else it })
        assertEquals("更正", Ledger.save(s, expense().copy(note = "更正")).entry("expense")?.note)
        val archived = s; fails { Ledger.save(archived, expense().copy(id = "new")) }
    }
    @Test fun integrityRejectsMissingEntitiesAndDuplicateIds() {
        fails { Ledger.validate(base().copy(accounts = base().accounts + base().accounts.first())) }
        fails { Ledger.save(base(), expense().copy(categoryId = "missing")) }
        fails { Ledger.save(base(), expense().copy(subcategoryId = "s-shop-0")) }
    }
    @Test fun sourceIdsAreUniqueBySource() {
        val e = expense().copy(externalSource = "csv", externalId = "source1")
        val s = Ledger.save(base(), e); fails { Ledger.save(s, e.copy(id = "other")) }
    }
    @Test fun searchSupportsAllAndAnyTagsAndAmountAbsoluteValue() {
        var s = Ledger.save(base(), expense().copy(tagIds = listOf("t-work", "t-travel"))); s = Ledger.save(s, refund())
        assertEquals(1, Ledger.filter(s, EntryFilter(tagIds = setOf("t-work", "t-travel"))).size)
        assertEquals(0, Ledger.filter(s, EntryFilter(tagIds = setOf("t-work", "t-online"))).size)
        assertEquals(1, Ledger.filter(s, EntryFilter(tagIds = setOf("t-work", "t-online"), matchAllTags = false)).size)
        assertEquals(1, Ledger.filter(s, EntryFilter(min = 2500, max = 3500)).size)
    }
    @Test fun adjustmentExcludedFilterOnlyShowsOrdinaryExcludedItems() {
        var s = Ledger.save(base(), expense().copy(countInStats = false))
        s = Ledger.save(s, Entry(type = "adjustment", amountMinor = -100, accountId = "a-cash", countInStats = false))
        assertEquals(1, Ledger.filter(s, EntryFilter(excludedOnly = true)).size)
    }
    @Test fun transferFeeFallsBackWhenFeeCategoryWasRemoved() {
        fun without(s: LedgerState, vararg ids: String) = s.copy(categories = s.categories.filterNot { it.id in ids })
        val draft = EntryDraft(type = "transfer", expression = "20", accountId = "a-cash", toAccountId = "b", fee = "1")
        val removed = without(base(), "c-fee", "c-other-expense")
        assertEquals("c-fee", Ledger.save(base(), draft.toEntry()).entry(draft.newEntryId)?.feeCategoryId)
        assertEquals("c-other-expense", Ledger.save(without(base(), "c-fee"), draft.toEntry()).entry(draft.newEntryId)?.feeCategoryId)
        assertEquals("mine", Ledger.save(removed.let { it.copy(categories = it.categories + Category(id = "mine", name = "手续费", type = "expense")) }, draft.toEntry()).entry(draft.newEntryId)?.feeCategoryId)
        val archived = base().let { it.copy(categories = it.categories.map { if (it.id == "c-fee") it.copy(archived = true) else it }) }
        assertEquals("c-fee", Ledger.save(archived, draft.toEntry()).entry(draft.newEntryId)?.feeCategoryId)
        assertTrue(assertThrows(IllegalArgumentException::class.java) { Ledger.save(removed, draft.toEntry()) }.message!!.contains("整理常用分类与标签"))
    }
    @Test fun removedCategoryIsReportedBeforeTypeMismatch() {
        val removed = base().let { it.copy(categories = it.categories.filterNot { it.id == "c-food" }) }
        assertTrue(assertThrows(IllegalArgumentException::class.java) { Ledger.save(removed, expense()) }.message!!.contains("重新选择"))
    }
    @Test fun netSeriesMatchesNetAtEveryDate() {
        var s = Ledger.save(base(), expense()); s = Ledger.save(s, refund())
        val dates = listOf("2024-02-10", "2019-12-31", "2024-01-20", "2024-01-20", "2024-01-19", "2024-02-09")
        val series = Ledger.netSeries(s, dates)
        assertEquals(5, series.size); assertEquals(0L, series["2019-12-31"]); assertEquals(93_000L, series["2024-02-10"])
        dates.forEach { assertEquals(Ledger.net(s, it), series[it]) }
    }
    @Test fun recoveryOffsetsItsBillInStatisticsButNotInCashFlow() {
        val s = Ledger.save(Ledger.save(base(), expense()), refund())
        val points = Ledger.project(s)
        assertEquals(listOf(10_000L, -3000L), points.map { it.amount })
        assertTrue(points.all { it.date == "2024-01-20" && it.accountId == "a-cash" && it.categoryId == "c-food" })
        assertEquals(0L, Ledger.balance(s, "b", "2024-02-09")); assertEquals(3000L, Ledger.balance(s, "b", "2024-02-10"))
    }
    @Test fun recoveriesAreListedWithTheirBill() {
        val s = Ledger.save(Ledger.save(base(), expense()), refund())
        fun ids(f: EntryFilter) = Ledger.filter(s, f).map { it.id }
        assertEquals(listOf("expense"), ids(EntryFilter()))
        assertEquals(listOf("expense"), ids(EntryFilter(type = "refund")))
        assertEquals(listOf("expense"), ids(EntryFilter(min = 2500, max = 3500)))
        assertEquals(listOf("expense"), ids(EntryFilter(accountId = "b")))
        assertTrue(ids(EntryFilter(start = "2024-02-01", end = "2024-02-29")).isEmpty()); assertTrue(ids(EntryFilter(type = "income")).isEmpty())
        assertEquals(listOf(s.transactions.first { it.originalId != null }), Ledger.recoveries(s)["expense"])
    }
    @Test fun tagDistributionCountsBillsWithoutTags() {
        var s = Ledger.save(base(), expense().copy(tagIds = listOf("t-work", "t-travel")))
        s = Ledger.save(s, expense().copy(id = "bare", amountMinor = 5000, tagIds = emptyList()))
        s = Ledger.save(s, refund(amount = -2000))
        // The refund carries both tags, and the rows add up to the net spending of 130.00.
        assertEquals(listOf("t-work" to 8000L, "t-travel" to 8000L, null to 5000L), Statistics.tagDistribution(Ledger.project(s)))
        assertEquals(listOf("bare"), Ledger.filter(s, EntryFilter(withoutTags = true)).map { it.id })
        assertTrue(Ledger.filter(s, EntryFilter(withoutTags = true, tagIds = setOf("t-work"))).isEmpty())
    }
    @Test fun chartAxisUsesRoundGridlinesAndOneUnit() {
        assertEquals(listOf(0L, 40_000L, 80_000L, 120_000L, 160_000L, 200_000L), Statistics.axisTicks(listOf(183_500)))
        assertEquals(listOf(0L, 2_000L, 4_000L, 6_000L, 8_000L, 10_000L), Statistics.axisTicks(listOf(10_000)))
        assertEquals(listOf(0L, 100_000L, 200_000L, 300_000L, 400_000L, 500_000L, 600_000L), Statistics.axisTicks(listOf(600_000)))
        assertEquals(listOf(-50_000L, 0L, 50_000L, 100_000L, 150_000L, 200_000L), Statistics.axisTicks(listOf(-50_000L, 183_500L)))
        assertEquals(listOf(0L, 2_000L, 4_000L, 6_000L, 8_000L, 10_000L), Statistics.axisTicks(emptyList()))
        assertEquals(listOf("0", "400", "800", "1200", "1600", "2000"), Statistics.axisLabels(Statistics.axisTicks(listOf(183_500))))
        assertEquals(listOf("0", "2", "4", "6", "8", "10", "12", "14"), Statistics.axisLabels(Statistics.axisTicks(listOf(1_350L))))
        assertEquals(listOf("0", "0.2万", "0.4万", "0.6万", "0.8万", "1万", "1.2万", "1.4万"), Statistics.axisLabels(Statistics.axisTicks(listOf(1_234_567))))
        assertEquals(listOf("0", "20万", "40万", "60万", "80万", "100万", "120万", "140万"), Statistics.axisLabels(Statistics.axisTicks(listOf(123_456_789))))
        assertEquals(listOf("−2500", "−2000", "−1500", "−1000", "−500", "0"), Statistics.axisLabels(Statistics.axisTicks(listOf(-242_030L))))
        // Eight cells label every second line, so the texts cannot touch.
        assertEquals(listOf(0, 2, 4, 6, 8), Statistics.axisLabelIndices(Statistics.axisTicks(listOf(80_000L))))
        assertEquals(listOf("0", "200", "400", "600", "800"), Statistics.axisLabels(Statistics.axisTicks(listOf(80_000L))))
        assertEquals(listOf("0", "0.4", "0.8", "1.2", "1.6"), Statistics.axisLabels(Statistics.axisTicks(listOf(150L))))
        // Between five and eight cells, and labels short enough for one line on any scale.
        listOf(150L, 1_350L, 183_500L, 1_234_567L, 123_456_789L, -242_030L).forEach { value ->
            val ticks = Statistics.axisTicks(listOf(value))
            assertTrue("$value: $ticks", ticks.size in 6..9)
            Statistics.axisLabels(ticks).forEach { assertTrue("$it from $value", it.length <= 5) }
        }
    }
    @Test fun chartXLabelsFollowTheCalendarAndNameBothEnds() {
        val days = List(31) { 21f }
        // A month is dated every fifth day, from the first to the last.
        assertEquals(listOf(0, 5, 10, 15, 20, 25, 30), Statistics.xLabelIndices(307f / 30, days, 10f))
        // In a shorter month the regular label next to the last day gives way to it.
        assertEquals(listOf(0, 5, 10, 15, 20, 27), Statistics.xLabelIndices(307f / 27, List(28) { 21f }, 10f))
        // A week names every day.
        assertEquals((0..6).toList(), Statistics.xLabelIndices(307f / 6, List(7) { 21f }, 10f))
        val months = List(12) { if (it < 9) 14f else 19f }
        assertEquals(listOf(0, 2, 4, 6, 8, 11), Statistics.xLabelIndices(307f / 11, months, 10f))
        assertEquals((0..11).toList(), Statistics.xLabelIndices(430f / 11, months, 10f))
        // A narrower chart keeps to the quarters and the year end.
        assertEquals(listOf(0, 3, 6, 11), Statistics.xLabelIndices(120f / 11, months, 10f))
        // However narrow the chart, the first and the last point stay dated.
        assertEquals(listOf(0, 11), Statistics.xLabelIndices(40f / 11, months, 10f))
        assertEquals(listOf(0, 1), Statistics.xLabelIndices(100f, List(2) { 21f }, 10f))
        assertEquals(listOf(0), Statistics.xLabelIndices(100f, listOf(21f), 10f))
        listOf(days, List(28) { 21f }, months, List(45) { 21f }).forEach { widths ->
            (20..900).map { it.toFloat() * (widths.size - 1) }.forEach { plot ->
                val shown = Statistics.xLabelIndices(plot / (widths.size - 1), widths, 10f)
                assertTrue("$plot: $shown", shown.first() == 0 && shown.last() == widths.lastIndex && shown.distinct() == shown)
                // Neighbouring texts keep the gap; the end ones are flush with the plot edges.
                shown.zipWithNext().forEach { (a, b) ->
                    val right = a * plot / (widths.size - 1) + if (a == 0) widths[a] else widths[a] / 2
                    val left = b * plot / (widths.size - 1) - if (b == widths.lastIndex) widths[b] else widths[b] / 2
                    assertTrue("$plot: $shown", right + 10f <= left + 0.01f)
                }
            }
        }
    }
}
