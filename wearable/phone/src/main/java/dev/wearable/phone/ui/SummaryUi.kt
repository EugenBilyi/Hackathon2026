package dev.wearable.phone.ui

import android.content.Context
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SuggestionChip
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import dev.wearable.phone.ActionItem
import dev.wearable.phone.Conversation
import dev.wearable.phone.R
import dev.wearable.phone.Summary

internal const val SUMMARY_PENDING = "pending"
private const val SUMMARY_FAILED = "failed"

/** Summary, action items and topics above the transcript, or the state of their preparation. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun SummarySection(conversation: Conversation) = SummaryBlock(conversation.summary, conversation.enrichmentStatus)

/** Summary, the actions it suggests, action items and topics; or the state of their preparation. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun SummaryBlock(summary: Summary?, enrichmentStatus: String?) {
    when {
        summary != null -> Column(verticalArrangement = Arrangement.spacedBy(14.dp)) {
            Card(
                modifier = Modifier.fillMaxWidth(),
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.55f)),
            ) {
                Column(Modifier.padding(16.dp)) {
                    Text(
                        stringResource(R.string.summary),
                        style = MaterialTheme.typography.labelLarge,
                        color = MaterialTheme.colorScheme.primary,
                    )
                    Spacer(Modifier.height(6.dp))
                    SelectionContainer { Text(summary.summary, style = MaterialTheme.typography.bodyLarge) }
                }
            }
            SuggestedActionsSection(summary.suggestedActions)
            OrdersSection(summary.orders, summary.unmatchedProducts)
            if (summary.actionItems.isNotEmpty()) {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    SectionTitle(stringResource(R.string.action_items))
                    summary.actionItems.forEach { ActionItemRow(it) }
                }
            }
            if (summary.topics.isNotEmpty()) {
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    summary.topics.forEach { SuggestionChip(onClick = {}, label = { Text(it) }) }
                }
            }
            SectionTitle(stringResource(R.string.transcript))
        }
        enrichmentStatus == SUMMARY_PENDING -> Row(verticalAlignment = Alignment.CenterVertically) {
            CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp)
            Spacer(Modifier.width(10.dp))
            Text(
                stringResource(R.string.summarizing_long),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        enrichmentStatus == SUMMARY_FAILED -> Text(
            stringResource(R.string.summary_unavailable),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

@Composable
private fun SectionTitle(text: String) {
    Text(text, style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSurfaceVariant)
}

@Composable
private fun ActionItemRow(item: ActionItem) {
    Row(verticalAlignment = Alignment.Top) {
        Box(
            Modifier.padding(top = 7.dp).size(8.dp).background(MaterialTheme.colorScheme.primary, CircleShape),
        )
        Spacer(Modifier.width(12.dp))
        Column {
            Text(item.text, style = MaterialTheme.typography.bodyLarge, fontWeight = FontWeight.Medium)
            val meta = actionMeta(LocalContext.current, item)
            if (meta.isNotEmpty()) {
                Text(meta, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
    }
}

/** "Owner · due date · at 1:23", leaving out what the conversation did not say. */
private fun actionMeta(context: Context, item: ActionItem): String = listOfNotNull(
    item.owner,
    item.dueDate,
    item.startMs?.let { context.getString(R.string.action_at, formatDuration(it)) },
).joinToString(" · ")

@Composable
internal fun SummarizingBadge() {
    Row(
        Modifier.background(MaterialTheme.colorScheme.primary.copy(alpha = 0.10f), MaterialTheme.shapes.small)
            .padding(horizontal = 8.dp, vertical = 3.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        CircularProgressIndicator(Modifier.size(10.dp), strokeWidth = 1.5.dp)
        Spacer(Modifier.width(6.dp))
        Text(
            stringResource(R.string.summarizing),
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.primary,
            fontWeight = FontWeight.Medium,
        )
    }
}

/** Plain text for copy and share: summary and action items first, then the transcript. */
@Composable
internal fun shareText(summary: Summary?, transcript: String): String {
    if (summary == null) return transcript
    val context = LocalContext.current
    return buildString {
        append(context.getString(R.string.summary)).append(": ").append(summary.summary).append("\n\n")
        if (summary.actionItems.isNotEmpty()) {
            append(context.getString(R.string.action_items)).append(":\n")
            summary.actionItems.forEach { item ->
                append("• ").append(item.text)
                val meta = listOfNotNull(item.owner, item.dueDate).joinToString(", ")
                if (meta.isNotEmpty()) append(" (").append(meta).append(")")
                append('\n')
            }
            append('\n')
        }
        append(context.getString(R.string.transcript)).append(":\n").append(transcript)
    }
}

/** Summary, action items and topics joined for search. */
internal fun searchableSummary(summary: Summary?): String = summary?.let {
    (listOf(it.summary) + it.actionItems.map { item -> listOfNotNull(item.text, item.owner, item.dueDate).joinToString(" ") } +
        it.topics).joinToString(" ")
}.orEmpty()
