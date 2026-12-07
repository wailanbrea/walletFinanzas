package com.bsolutions.wallet.presentation.reports

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ExpandLess
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material.icons.filled.Menu
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.PrimaryTabRow
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Tab
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import com.bsolutions.wallet.R
import com.bsolutions.wallet.core.common.MoneyFormat
import com.bsolutions.wallet.presentation.common.parseHexColor
import kotlinx.coroutines.launch
import java.text.DateFormat
import java.util.Date
import java.util.Locale

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ReportsScreen(
    onOpenDrawer: () -> Unit = {},
    viewModel: ReportsViewModel = hiltViewModel()
) {
    val uiState by viewModel.uiState.collectAsState()
    var selectedMonthIndex by rememberSaveable { mutableIntStateOf(-1) }
    var expandedCategoryKey by remember { mutableStateOf<String?>(null) }
    val pagerState = rememberPagerState(initialPage = EXPENSE_PAGE, pageCount = { 2 })
    val scope = rememberCoroutineScope()

    LaunchedEffect(uiState.monthlyDataList.size) {
        if (selectedMonthIndex !in uiState.monthlyDataList.indices) {
            selectedMonthIndex = uiState.monthlyDataList.lastIndex
        }
    }
    LaunchedEffect(selectedMonthIndex, pagerState.currentPage) {
        expandedCategoryKey = null
    }

    val selectedMonth = uiState.monthlyDataList.getOrNull(selectedMonthIndex)
    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(stringResource(R.string.drawer_monthly_comparison), fontWeight = FontWeight.Bold) },
                navigationIcon = {
                    IconButton(onClick = onOpenDrawer) {
                        Icon(Icons.Default.Menu, contentDescription = stringResource(R.string.common_open_menu))
                    }
                },
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = MaterialTheme.colorScheme.primary,
                    titleContentColor = MaterialTheme.colorScheme.onPrimary,
                    navigationIconContentColor = MaterialTheme.colorScheme.onPrimary
                )
            )
        }
    ) { innerPadding ->
        Column(
            Modifier.fillMaxSize().padding(innerPadding).padding(horizontal = 16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Text(
                text = stringResource(R.string.reports_subtitle),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(top = 8.dp)
            )
            MonthSelector(
                months = uiState.monthlyDataList,
                selectedIndex = selectedMonthIndex,
                onSelect = { selectedMonthIndex = it }
            )
            Text(
                text = selectedMonth?.let {
                    stringResource(R.string.reports_viewing_month, it.monthName)
                } ?: stringResource(R.string.reports_month_without_movements),
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.Bold
            )
            PrimaryTabRow(selectedTabIndex = pagerState.currentPage) {
                Tab(
                    selected = pagerState.currentPage == INCOME_PAGE,
                    onClick = { scope.launch { pagerState.animateScrollToPage(INCOME_PAGE) } },
                    text = { Text(stringResource(R.string.dashboard_income)) }
                )
                Tab(
                    selected = pagerState.currentPage == EXPENSE_PAGE,
                    onClick = { scope.launch { pagerState.animateScrollToPage(EXPENSE_PAGE) } },
                    text = { Text(stringResource(R.string.dashboard_expenses)) }
                )
            }
            HorizontalPager(state = pagerState, modifier = Modifier.fillMaxWidth().weight(1f)) { page ->
                val pageType = if (page == INCOME_PAGE) "INCOME" else "EXPENSE"
                val pageItems = selectedMonth?.let {
                    buildCategoryReport(it.transactions, uiState.categories, pageType)
                }.orEmpty()
                CategoryDetailList(
                    items = pageItems,
                    heading = stringResource(
                        if (pageType == "INCOME") R.string.reports_income_distribution
                        else R.string.reports_expense_distribution
                    ),
                    expandedCategoryKey = expandedCategoryKey,
                    onCategoryClick = { key ->
                        expandedCategoryKey = if (expandedCategoryKey == key) null else key
                    }
                )
            }
        }
    }
}

@Composable
private fun MonthSelector(
    months: List<MonthlyBarData>,
    selectedIndex: Int,
    onSelect: (Int) -> Unit
) {
    LazyRow(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        itemsIndexed(months, key = { _, month -> month.monthName }) { index, month ->
            val selected = index == selectedIndex
            Card(
                modifier = Modifier.width(210.dp).clickable { onSelect(index) },
                colors = CardDefaults.cardColors(
                    containerColor = if (selected) MaterialTheme.colorScheme.primaryContainer
                    else MaterialTheme.colorScheme.surfaceContainerLowest
                ),
                border = BorderStroke(
                    if (selected) 2.dp else 1.dp,
                    if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outlineVariant
                ),
                shape = RoundedCornerShape(16.dp)
            ) {
                Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(month.monthName, fontWeight = FontWeight.Bold)
                    if (month.currencyTotals.isEmpty()) {
                        Text(
                            stringResource(R.string.reports_month_without_movements),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    } else {
                        month.currencyTotals.forEach { total ->
                            Text(
                                stringResource(
                                    R.string.reports_month_summary,
                                    MoneyFormat.formatCompact(total.incomeAmount, total.currency),
                                    MoneyFormat.formatCompact(total.expenseAmount, total.currency)
                                ),
                                style = MaterialTheme.typography.bodySmall
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun CategoryDetailList(
    items: List<CategoryReportItem>,
    heading: String,
    expandedCategoryKey: String?,
    onCategoryClick: (String) -> Unit
) {
    Column(Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        DonutCharts(items = items, heading = heading)
        LazyColumn(
            modifier = Modifier.fillMaxWidth().weight(1f),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            if (items.isEmpty()) {
                item {
                    Text(
                        stringResource(R.string.reports_month_without_movements),
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(vertical = 24.dp)
                    )
                }
            } else {
                items(items, key = { "${it.currency}:${it.category.id}" }) { item ->
                    val key = "${item.currency}:${item.category.id}"
                    CategoryDetailCard(
                        item = item,
                        expanded = key == expandedCategoryKey,
                        onClick = { onCategoryClick(key) }
                    )
                }
                item { Spacer(Modifier.height(20.dp)) }
            }
        }
    }
}

@Composable
private fun DonutCharts(items: List<CategoryReportItem>, heading: String) {
    if (items.isEmpty()) return

    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(heading, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Bold)
        items.groupBy { it.currency }.forEach { (currency, currencyItems) ->
            val total = currencyItems.sumOf { it.amount }
            val primaryColor = MaterialTheme.colorScheme.primary
            Card(
                modifier = Modifier.fillMaxWidth(),
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLowest),
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                shape = RoundedCornerShape(14.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth().padding(12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(16.dp)
                ) {
                    Box(Modifier.size(148.dp), contentAlignment = Alignment.Center) {
                        Canvas(Modifier.fillMaxSize().padding(8.dp)) {
                            // Float is used only for Canvas geometry; amounts remain Long.
                            val safeTotal = total.coerceAtLeast(1L).toFloat()
                            var startAngle = -90f
                            currencyItems.forEach { item ->
                                val sweep = item.amount.toFloat() / safeTotal * 360f
                                drawArc(
                                    color = parseHexColor(item.category.colorHex, primaryColor),
                                    startAngle = startAngle,
                                    sweepAngle = (sweep - if (currencyItems.size > 1) 2f else 0f).coerceAtLeast(0f),
                                    useCenter = false,
                                    style = Stroke(width = 28.dp.toPx(), cap = StrokeCap.Butt)
                                )
                                startAngle += sweep
                            }
                        }
                        Column(horizontalAlignment = Alignment.CenterHorizontally) {
                            Text(currency, style = MaterialTheme.typography.labelSmall)
                            Text(
                                MoneyFormat.formatCompact(total, currency),
                                style = MaterialTheme.typography.labelMedium,
                                fontWeight = FontWeight.Bold
                            )
                        }
                    }
                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        currencyItems.take(4).forEach { item ->
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Box(
                                    Modifier.size(9.dp).clip(CircleShape)
                                        .background(parseHexColor(item.category.colorHex, MaterialTheme.colorScheme.primary))
                                )
                                Spacer(Modifier.width(7.dp))
                                Text(
                                    "${item.category.name} · ${item.percentage}%",
                                    style = MaterialTheme.typography.bodySmall
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun CategoryDetailCard(item: CategoryReportItem, expanded: Boolean, onClick: () -> Unit) {
    Card(
        modifier = Modifier.fillMaxWidth().clickable(onClick = onClick),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLowest),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
        shape = RoundedCornerShape(14.dp)
    ) {
        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(
                    Modifier.size(12.dp).clip(CircleShape)
                        .background(parseHexColor(item.category.colorHex, MaterialTheme.colorScheme.primary))
                )
                Spacer(Modifier.width(10.dp))
                Column(Modifier.weight(1f)) {
                    Text(item.category.name, fontWeight = FontWeight.SemiBold)
                    Text("${item.percentage}%", style = MaterialTheme.typography.labelSmall)
                }
                Text(MoneyFormat.formatCompact(item.amount, item.currency), fontWeight = FontWeight.Bold)
                Icon(
                    if (expanded) Icons.Default.ExpandLess else Icons.Default.ExpandMore,
                    contentDescription = null
                )
            }
            if (expanded) {
                HorizontalDivider()
                item.transactions.forEach { transaction ->
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text(transaction.note.ifBlank { stringResource(R.string.dashboard_other_category) })
                            Text(
                                formatReportDate(transaction.date),
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        Text(MoneyFormat.format(transaction.amount, transaction.currency))
                    }
                }
            }
        }
    }
}

private fun formatReportDate(value: Long): String = DateFormat.getDateInstance(
    DateFormat.MEDIUM,
    Locale.forLanguageTag("es-DO")
).format(Date(value))

private const val INCOME_PAGE = 0
private const val EXPENSE_PAGE = 1
