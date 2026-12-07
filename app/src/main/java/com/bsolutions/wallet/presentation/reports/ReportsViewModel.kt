package com.bsolutions.wallet.presentation.reports

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.bsolutions.wallet.core.common.CategoryPlaceholders
import com.bsolutions.wallet.domain.model.Category
import com.bsolutions.wallet.domain.model.Transaction
import com.bsolutions.wallet.domain.repository.CategoryRepository
import com.bsolutions.wallet.domain.repository.TransactionRepository
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import java.time.Instant
import java.time.YearMonth
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import javax.inject.Inject

data class CategoryReportItem(
    val category: Category,
    val currency: String,
    val amount: Long,
    val percentage: Int,
    val transactions: List<Transaction> = emptyList()
)

data class MonthlyBarData(
    val monthName: String,
    val currencyTotals: List<MonthlyCurrencyTotal>,
    val transactions: List<Transaction>
)

data class MonthlyCurrencyTotal(
    val currency: String,
    val incomeAmount: Long,
    val expenseAmount: Long
) {
    val balance: Long get() = incomeAmount - expenseAmount
}

data class ReportsUiState(
    val categories: Map<String, Category> = emptyMap(),
    val monthlyDataList: List<MonthlyBarData> = emptyList()
)

@HiltViewModel
class ReportsViewModel @Inject constructor(
    private val transactionRepository: TransactionRepository,
    private val categoryRepository: CategoryRepository
) : ViewModel() {

    val uiState: StateFlow<ReportsUiState> = combine(
        transactionRepository.getTransactions(),
        categoryRepository.getCategories()
    ) { transactions, categories ->
        val categoryMap = categories.associateBy { it.id }

        ReportsUiState(
            categories = categoryMap,
            monthlyDataList = buildMonthlyComparison(transactions)
        )
    }.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5000),
        initialValue = ReportsUiState()
    )
}

internal fun buildMonthlyComparison(
    transactions: List<Transaction>,
    nowMillis: Long = System.currentTimeMillis(),
    zoneId: ZoneId = ZoneId.systemDefault(),
    monthCount: Int = 6
): List<MonthlyBarData> {
    require(monthCount > 0) { "La cantidad de meses debe ser mayor que cero." }
    val currentMonth = YearMonth.from(Instant.ofEpochMilli(nowMillis).atZone(zoneId))
    val locale = Locale.forLanguageTag("es-DO")
    val formatter = DateTimeFormatter.ofPattern("MMMM yyyy", locale)
    val byMonth = transactions
        .filter(Transaction::isConsumption)
        .groupBy { transaction ->
            YearMonth.from(Instant.ofEpochMilli(transaction.date).atZone(zoneId))
        }

    return List(monthCount) { index ->
        val month = currentMonth.minusMonths((monthCount - 1L) - index)
        val monthTransactions = byMonth[month].orEmpty().sortedByDescending(Transaction::date)
        val currencyTotals = monthTransactions
            .groupBy { it.currency.uppercase(Locale.ROOT) }
            .map { (currency, movements) ->
                MonthlyCurrencyTotal(
                    currency = currency,
                    incomeAmount = movements.filter { it.type == "INCOME" }.sumOf { it.amount },
                    expenseAmount = movements.filter { it.type == "EXPENSE" }.sumOf { it.amount }
                )
            }
            .filter { it.incomeAmount != 0L || it.expenseAmount != 0L }
            .sortedBy(MonthlyCurrencyTotal::currency)

        MonthlyBarData(
            monthName = formatter.format(month).replaceFirstChar { it.titlecase(locale) },
            currencyTotals = currencyTotals,
            transactions = monthTransactions
        )
    }
}

internal fun buildCategoryReport(
    transactions: List<Transaction>,
    categoryMap: Map<String, Category>,
    type: String
): List<CategoryReportItem> {
    val matching = transactions.filter { it.isConsumption && it.type == type }
    val totalsByCurrency = matching.groupBy { it.currency.uppercase(Locale.ROOT) }
        .mapValues { (_, movements) -> movements.sumOf(Transaction::amount) }

    return matching
        .groupBy { transaction ->
            CategoryPlaceholders.aggregateId(transaction.categoryId, categoryMap) to
                transaction.currency.uppercase(Locale.ROOT)
        }
        .map { (key, categoryTransactions) ->
            val (categoryId, currency) = key
            val amount = categoryTransactions.sumOf(Transaction::amount)
            val total = totalsByCurrency[currency].orEmpty()
            CategoryReportItem(
                category = categoryMap[categoryId] ?: CategoryPlaceholders.uncategorized(),
                currency = currency,
                amount = amount,
                percentage = if (total > 0L) ((amount.toDouble() / total) * 100).toInt() else 0,
                transactions = categoryTransactions.sortedByDescending(Transaction::date)
            )
        }
        .sortedWith(compareBy<CategoryReportItem> { it.currency }.thenByDescending { it.amount })
}

private fun Long?.orEmpty(): Long = this ?: 0L
