package rs.pametnakupovina.app.ui.screens

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import rs.pametnakupovina.app.R
import rs.pametnakupovina.app.data.network.ReceiptItemDto
import rs.pametnakupovina.app.ui.DashboardViewModel
import rs.pametnakupovina.app.ui.components.AppSpacing
import rs.pametnakupovina.app.ui.components.FullScreenDialog
import rs.pametnakupovina.app.ui.components.GlassCard
import rs.pametnakupovina.app.ui.components.NoticeBanner
import rs.pametnakupovina.app.ui.components.StatusTone
import rs.pametnakupovina.app.ui.components.TonalActionButton
import rs.pametnakupovina.app.ui.components.listBottomPadding
import rs.pametnakupovina.app.ui.money

/**
 * Račun iz Potrošnje sa svojim stavkama: svaka može na spisak, a „Dodaj sve"
 * vraća ceo račun (Cale, 03.12.2026). Prepoznata stavka ide kao proizvod, pa
 * plan i dalje bira najjeftiniju radnju; račun ne bira prodavnicu.
 */
@Composable
internal fun ReceiptDialog(
    open: DashboardViewModel.OpenReceipt,
    familiesOnList: Set<Long>,
    subtitle: String,
    onAdd: (ReceiptItemDto) -> Unit,
    onAddAll: () -> Unit,
    onDismiss: () -> Unit
) {
    val receipt = open.receipt
    fun onList(item: ReceiptItemDto) =
        item.lineNumber in open.added || (item.productFamilyId != null && item.productFamilyId in familiesOnList)
    val anyLeft = receipt.items.any { !onList(it) }

    FullScreenDialog(
        title = receipt.shopName,
        confirmLabel = stringResource(R.string.receipt_add_all),
        confirmEnabled = !open.loading && anyLeft,
        onConfirm = onAddAll,
        onDismiss = onDismiss,
        confirmModifier = Modifier.testTag("receipt-add-all")
    ) { padding ->
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .testTag("receipt-items"),
            contentPadding = PaddingValues(
                start = AppSpacing.lg,
                end = AppSpacing.lg,
                top = padding.calculateTopPadding() + AppSpacing.sm,
                bottom = padding.calculateBottomPadding() + listBottomPadding()
            ),
            verticalArrangement = Arrangement.spacedBy(AppSpacing.md)
        ) {
            item(key = "receipt-head") {
                Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(
                        subtitle,
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Text(money(receipt.totalAmount), style = MaterialTheme.typography.titleLarge)
                    Text(
                        stringResource(R.string.receipt_add_hint),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
            when {
                open.loading -> item(key = "receipt-loading") {
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.Center) {
                        CircularProgressIndicator()
                    }
                }

                open.failed -> item(key = "receipt-failed") {
                    NoticeBanner(stringResource(R.string.receipt_items_unavailable), tone = StatusTone.WARNING)
                }

                receipt.items.isEmpty() -> item(key = "receipt-no-items") {
                    NoticeBanner(stringResource(R.string.receipt_no_items))
                }

                else -> item(key = "receipt-lines") {
                    GlassCard(modifier = Modifier.fillMaxWidth()) {
                        Column(modifier = Modifier.padding(vertical = AppSpacing.sm)) {
                            receipt.items.forEachIndexed { index, item ->
                                if (index > 0) {
                                    HorizontalDivider(
                                        color = MaterialTheme.colorScheme.outlineVariant,
                                        modifier = Modifier.padding(horizontal = AppSpacing.lg)
                                    )
                                }
                                ReceiptLine(item, onList(item)) { onAdd(item) }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun ReceiptLine(item: ReceiptItemDto, onList: Boolean, onAdd: () -> Unit) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = AppSpacing.lg, vertical = AppSpacing.md)
            .testTag("receipt-line-${item.lineNumber}"),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(
                item.productName ?: item.name,
                style = MaterialTheme.typography.bodyLarge,
                fontWeight = FontWeight.SemiBold
            )
            Text(
                listOfNotNull(
                    item.name.takeIf { item.productName != null && it != item.productName },
                    money(item.totalPrice)
                ).joinToString(" • "),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
        Spacer(Modifier.width(AppSpacing.md))
        TonalActionButton(
            text = stringResource(if (onList) R.string.sale_added else R.string.sale_add_to_list),
            onClick = onAdd,
            enabled = !onList,
            icon = if (onList) R.drawable.ic_check else R.drawable.ic_add,
            primary = !onList
        )
    }
}
