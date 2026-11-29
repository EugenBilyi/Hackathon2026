package dev.wearable.phone.ui

import android.content.ActivityNotFoundException
import android.content.Intent
import android.net.Uri
import android.widget.Toast
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Share
import androidx.compose.material.icons.filled.ShoppingCart
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import dev.wearable.phone.ActionLauncher
import dev.wearable.phone.CartItem
import dev.wearable.phone.CartLinks
import dev.wearable.phone.Order
import dev.wearable.phone.ProductSearch
import dev.wearable.phone.R
import java.util.Locale

/** The user's edits to one line of a cart: chosen form, quantity, in or out. */
private data class Line(val item: CartItem, val ref: String, val title: String, val price: Double?, val quantity: Int, val selected: Boolean)

/**
 * Carts prefilled from the products named in the recording (ADR 0047): one card per store.
 * The user ticks what to buy, changes quantities or the form (sample, spray, bottle), then opens
 * the store's own cart or checkout. Nothing is bought here; payment happens on the store's site.
 */
@Composable
internal fun OrdersSection(orders: List<Order>, unmatched: List<ProductSearch>) {
    if (orders.isEmpty() && unmatched.isEmpty()) return
    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Text(stringResource(R.string.orders_title), style = MaterialTheme.typography.labelLarge,
            color = MaterialTheme.colorScheme.onSurfaceVariant)
        orders.forEach { OrderCard(it) }
        if (unmatched.isNotEmpty()) {
            val context = LocalContext.current
            Text(stringResource(R.string.orders_unmatched_title), style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant)
            unmatched.forEach { product ->
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(product.name, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f))
                    val url = product.url
                    if (url != null) {
                        TextButton(onClick = { openLink(context, url) }) {
                            Text(stringResource(R.string.orders_find_in, product.storeName ?: ""))
                        }
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun OrderCard(order: Order) {
    val context = LocalContext.current
    val lines = remember(order) {
        mutableStateListOf(*order.items.map { Line(it, it.ref, it.title, it.price, it.quantity, it.selected) }.toTypedArray())
    }
    val chosen = lines.filter { it.selected }
    val url = CartLinks.build(order, chosen.map { it.ref to it.quantity })
    val total = if (chosen.any { it.price == null }) null else chosen.sumOf { it.price!! * it.quantity }
    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.tertiaryContainer.copy(alpha = 0.45f)),
    ) {
        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(Icons.Default.ShoppingCart, contentDescription = null, tint = MaterialTheme.colorScheme.tertiary)
                Spacer(Modifier.width(10.dp))
                Column(Modifier.weight(1f)) {
                    Text(order.storeName, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
                    Text(
                        stringResource(if (order.intent == "order") R.string.orders_ordered else R.string.orders_discussed),
                        style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            lines.forEachIndexed { index, line ->
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Checkbox(checked = line.selected, onCheckedChange = { lines[index] = line.copy(selected = it) })
                    Column(Modifier.weight(1f)) {
                        Text(line.title, style = MaterialTheme.typography.bodyMedium, maxLines = 2)
                        Text(
                            listOfNotNull(line.price?.let { money(it, order.currency) },
                                line.item.spoken.takeIf { it.isNotBlank() && !line.title.contains(it, ignoreCase = true) }?.let { "«$it»" },
                                line.item.startMs?.let { formatDuration(it) })
                                .joinToString(" · "),
                            style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    IconButton(onClick = { lines[index] = line.copy(quantity = (line.quantity - 1).coerceAtLeast(1)) },
                        enabled = line.quantity > 1) { Text("−", style = MaterialTheme.typography.titleLarge) }
                    Text("${line.quantity}", style = MaterialTheme.typography.titleSmall)
                    IconButton(onClick = { lines[index] = line.copy(quantity = (line.quantity + 1).coerceAtMost(20)) }) {
                        Icon(Icons.Default.Add, contentDescription = stringResource(R.string.orders_more))
                    }
                }
                val forms = listOf(line.item.ref to (line.item.title to line.item.price)) +
                    line.item.alternatives.map { it.ref to (it.title to it.price) }
                if (forms.size > 1) {
                    FlowRow(Modifier.padding(start = 48.dp), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        forms.forEach { (ref, value) ->
                            FilterChip(
                                selected = line.ref == ref,
                                onClick = { lines[index] = line.copy(ref = ref, title = value.first, price = value.second) },
                                label = { Text(shortForm(value.first, line.item.spoken), style = MaterialTheme.typography.labelSmall) },
                            )
                        }
                    }
                }
            }
            Text(
                listOfNotNull(
                    total?.let { stringResource(R.string.orders_total, money(it, order.currency)) },
                    stringResource(R.string.orders_prices_note, order.catalogDate),
                ).joinToString(" · "),
                style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                FilledTonalButton(enabled = url != null, onClick = { openLink(context, url!!) }) {
                    Icon(Icons.Default.ShoppingCart, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(6.dp))
                    Text(stringResource(R.string.orders_open_cart))
                }
                OutlinedButton(enabled = url != null, onClick = {
                    val text = buildString {
                        append(order.storeName).append('\n')
                        chosen.forEach { append("• ").append(it.quantity).append(" × ").append(it.title).append('\n') }
                        append(url)
                    }
                    ActionLauncher.share(context, order.storeName, text)
                }) {
                    Icon(Icons.Default.Share, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(6.dp))
                    Text(stringResource(R.string.orders_share))
                }
            }
        }
    }
}

private fun openLink(context: android.content.Context, url: String) {
    try {
        context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    } catch (_: ActivityNotFoundException) {
        Toast.makeText(context, R.string.action_no_app, Toast.LENGTH_SHORT).show()
    }
}

private fun money(amount: Double, currency: String): String =
    runCatching { java.text.NumberFormat.getCurrencyInstance(Locale.getDefault()).apply {
        this.currency = java.util.Currency.getInstance(currency)
    }.format(amount) }.getOrDefault(String.format(Locale.getDefault(), "%.2f %s", amount, currency))

/** "Travel Spray" from "Toucan Travel Spray": the chip shows what differs between the forms. */
private fun shortForm(title: String, spoken: String): String {
    val trimmed = title.replace(Regex("(?i)^" + Regex.escape(spoken.trim()) + "\\s*"), "").trim()
    return trimmed.ifEmpty { title }.take(40)
}
