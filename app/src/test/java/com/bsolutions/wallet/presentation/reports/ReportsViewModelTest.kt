package com.bsolutions.wallet.presentation.reports

import com.bsolutions.wallet.domain.model.Transaction
import com.bsolutions.wallet.domain.model.Category
import org.junit.Assert.assertEquals
import org.junit.Test
import java.time.LocalDateTime
import java.time.ZoneOffset

class ReportsViewModelTest {
    @Test
    fun `compara seis meses y mantiene cada moneda separada`() {
        val transactions = listOf(
            transaction("dop-income", "INCOME", 50_000, "DOP", 2026, 8, 15),
            transaction("dop-expense", "EXPENSE", 20_000, "DOP", 2026, 8, 20),
            transaction("usd-expense", "EXPENSE", 1_000, "USD", 2026, 8, 21),
            transaction("previous-income", "INCOME", 30_000, "DOP", 2026, 7, 10)
        )

        val result = buildMonthlyComparison(
            transactions = transactions,
            nowMillis = epochMillis(2026, 9, 1),
            zoneId = ZoneOffset.UTC
        )

        assertEquals(6, result.size)
        assertEquals("Septiembre 2026", result.last().monthName)
        val august = result[result.lastIndex - 1]
        assertEquals(listOf("DOP", "USD"), august.currencyTotals.map { it.currency })
        assertEquals(30_000L, august.currencyTotals.first().balance)
        assertEquals(-1_000L, august.currencyTotals.last().balance)
    }

    @Test
    fun `excluye transferencias y movimientos de deuda`() {
        val transactions = listOf(
            transaction("transfer", "TRANSFER", 90_000, "DOP", 2026, 9, 1, "cat_transferencias"),
            transaction("debt", "EXPENSE", 40_000, "DOP", 2026, 9, 1, debtId = "debt-1")
        )

        val current = buildMonthlyComparison(
            transactions = transactions,
            nowMillis = epochMillis(2026, 9, 1),
            zoneId = ZoneOffset.UTC
        ).last()

        assertEquals(emptyList<MonthlyCurrencyTotal>(), current.currencyTotals)
    }

    @Test
    fun `detalle mensual separa ingresos de gastos y monedas`() {
        val categories = mapOf(
            "service" to Category("service", "Servicios", "payments", "#000000"),
            "salary" to Category("salary", "Salario", "work", "#000000")
        )
        val transactions = listOf(
            transaction("hosting", "EXPENSE", 10_000, "DOP", 2026, 8, 1, "service"),
            transaction("hosting-usd", "EXPENSE", 1_000, "USD", 2026, 8, 2, "service"),
            transaction("payroll", "INCOME", 50_000, "DOP", 2026, 8, 3, "salary")
        )

        val expenses = buildCategoryReport(transactions, categories, "EXPENSE")
        val incomes = buildCategoryReport(transactions, categories, "INCOME")

        assertEquals(listOf("DOP", "USD"), expenses.map { it.currency })
        assertEquals(listOf("Servicios", "Servicios"), expenses.map { it.category.name })
        assertEquals(1, incomes.size)
        assertEquals("Salario", incomes.single().category.name)
        assertEquals(50_000L, incomes.single().amount)
    }

    private fun transaction(
        id: String,
        type: String,
        amount: Long,
        currency: String,
        year: Int,
        month: Int,
        day: Int,
        categoryId: String = "cat",
        debtId: String? = null
    ) = Transaction(
        id = id,
        accountId = "account",
        amount = amount,
        type = type,
        categoryId = categoryId,
        date = epochMillis(year, month, day),
        note = id,
        currency = currency,
        debtId = debtId
    )

    private fun epochMillis(year: Int, month: Int, day: Int): Long =
        LocalDateTime.of(year, month, day, 12, 0).toInstant(ZoneOffset.UTC).toEpochMilli()
}
