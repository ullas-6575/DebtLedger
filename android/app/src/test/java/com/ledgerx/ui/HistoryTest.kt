package com.ledgerx.ui

import com.ledgerx.data.entities.MonthlySummaryEntity
import com.ledgerx.data.entities.TransactionEntity
import com.ledgerx.data.repository.LedgerSnapshot
import org.junit.Assert.*
import org.junit.Test
import java.time.Instant
import java.time.YearMonth

class HistoryTest {
    private fun transaction(id: String, timestamp: String, type: String = "EXPENSE") = TransactionEntity(
        id, "owner", type, 100, "CASH", null, "food", "", Instant.parse(timestamp).toEpochMilli(),
        "SYNCED", "ACTIVE", null, null, null, 1, 0, 0
    )

    @Test fun currentMonthExcludesTrashAndUsesDhakaMonthBoundaries() {
        val first = transaction("first", "2026-10-31T18:00:00Z")
        val last = transaction("last", "2026-11-30T17:59:59.999Z")
        val rows = listOf(
            transaction("previous", "2026-10-31T17:59:59.999Z"), first, last,
            transaction("next", "2026-11-30T18:00:00Z"), first.copy(id = "trashed", summaryStatus = "TRASHED")
        )
        assertEquals(listOf("first", "last"), transactionsInMonth(rows, YearMonth.of(2026, 11)).map { it.id })
    }

    @Test fun monthlyExpensesCombineAccountsWithoutCountingTrashTwice() {
        val food = MonthlySummaryEntity("cash-food", "owner", 2026, 10, "food", "CASH", 0, 1500, 1, 0, 1)
        val summaries = listOf(
            food, food.copy(id = "bank-food", account = "BANK", expenseMinor = 2500),
            food.copy(id = "transport", categoryId = "transport", expenseMinor = 700),
            food.copy(id = "other-month", month = 9, expenseMinor = 9999)
        )
        val pending = transaction("pending", "2026-10-15T06:00:00Z").copy(amountMinor = 500, syncStatus = "PENDING")
        val trashed = pending.copy(id = "trashed", amountMinor = 4000, summaryStatus = "TRASHED", summaryId = food.id)
        val snapshot = LedgerSnapshot(summaries = summaries, transactions = listOf(pending, trashed))
        val expected = mapOf("food" to 4500L, "transport" to 700L)
        assertEquals(expected, expensesForMonth(snapshot, YearMonth.of(2026, 10)))
        assertEquals(expected, expensesForMonth(snapshot.copy(transactions = listOf(pending)), YearMonth.of(2026, 10)))
        assertTrue(expensesForMonth(snapshot, YearMonth.of(2026, 11)).isEmpty())
    }

    @Test fun incomeAndTransfersAreExcludedFromMonthlyExpenses() {
        val rows = listOf(
            transaction("income", "2026-11-10T06:00:00Z", "INCOME"),
            transaction("transfer", "2026-11-10T06:00:00Z", "TRANSFER").copy(destination = "BANK", categoryId = null)
        )
        val income = MonthlySummaryEntity("income", "owner", 2026, 11, "food", "CASH", 10000, 0, 1, 0, 1, transferInMinor = 3000)
        assertTrue(expensesForMonth(LedgerSnapshot(transactions = rows, summaries = listOf(income)), YearMonth.of(2026, 11)).isEmpty())
    }
    @Test fun removalConfirmationIdentifiesTheTargetTransaction() {
        val target=transaction("target","2026-11-10T06:00:00Z").copy(amountMinor=2500,description="Groceries")
        val other=target.copy(id="other",amountMinor=5000,description="Different purchase")
        val description=recordDescription(LedgerState(snapshot=LedgerSnapshot(transactions=listOf(other,target))),"TRANSACTION",target.id)
        assertTrue(description.contains("Groceries"))
        assertTrue(description.contains("৳25.00"))
        assertTrue(description.contains("10 Nov 2026"))
        assertFalse(description.contains("Different purchase"))
    }
}
