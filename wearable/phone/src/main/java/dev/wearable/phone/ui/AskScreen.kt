package dev.wearable.phone.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Clear
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import dev.wearable.phone.Conversation
import dev.wearable.phone.R
import java.text.Normalizer
import java.util.UUID

/** One matching place in a transcript. */
private data class SearchHit(val conversation: Conversation, val snippet: String, val matches: List<IntRange>, val count: Int)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun AskScreen(conversations: List<Conversation>, onOpen: (UUID) -> Unit, modifier: Modifier = Modifier) {
    var query by rememberSaveable { mutableStateOf("") }
    val hits = remember(query, conversations) { search(conversations, query) }
    Scaffold(
        modifier = modifier,
        contentWindowInsets = WindowInsets(0, 0, 0, 0),
        topBar = { TopAppBar(title = { Text(stringResource(R.string.tab_ask)) }) },
    ) { padding ->
        LazyColumn(
            Modifier.padding(padding).fillMaxSize(),
            contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 4.dp, bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            item {
                OutlinedTextField(
                    value = query,
                    onValueChange = { query = it },
                    modifier = Modifier.fillMaxWidth(),
                    singleLine = true,
                    placeholder = { Text(stringResource(R.string.ask_placeholder)) },
                    leadingIcon = { Icon(Icons.Default.Search, contentDescription = null) },
                    trailingIcon = {
                        if (query.isNotEmpty()) {
                            IconButton(onClick = { query = "" }) {
                                Icon(Icons.Default.Clear, contentDescription = stringResource(R.string.clear))
                            }
                        }
                    },
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                    shape = MaterialTheme.shapes.extraLarge,
                )
            }
            if (query.isBlank()) {
                item {
                    InfoCard(
                        icon = R.drawable.ic_ask,
                        title = stringResource(R.string.ask_intro_title),
                        body = stringResource(R.string.ask_intro_body),
                    )
                }
                item {
                    Text(
                        conversations.count { it.transcript != null }.let { pluralStringResource(R.plurals.ask_count, it, it) },
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(horizontal = 4.dp),
                    )
                }
            } else if (hits.isEmpty()) {
                item {
                    Column(Modifier.fillMaxWidth().padding(top = 32.dp)) {
                        Text(stringResource(R.string.ask_no_results, query.trim()), style = MaterialTheme.typography.titleMedium)
                        Spacer(Modifier.height(4.dp))
                        Text(
                            stringResource(R.string.ask_no_results_hint),
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            } else {
                item {
                    Text(
                        pluralStringResource(R.plurals.ask_results, hits.size, hits.size),
                        style = MaterialTheme.typography.labelLarge,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(horizontal = 4.dp),
                    )
                }
                items(hits, key = { it.conversation.id }) { hit -> HitCard(hit) { onOpen(hit.conversation.id) } }
            }
        }
    }
}

@Composable
private fun HitCard(hit: SearchHit, onClick: () -> Unit) {
    val context = LocalContext.current
    Card(
        onClick = onClick,
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.45f)),
    ) {
        Column(Modifier.padding(16.dp)) {
            Text(
                "${formatDay(hit.conversation.capturedAt)}, ${formatTime(context, hit.conversation.capturedAt)}" +
                    if (hit.count > 1) " · " + pluralStringResource(R.plurals.ask_matches, hit.count, hit.count) else "",
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Spacer(Modifier.height(6.dp))
            Text(highlight(hit), style = MaterialTheme.typography.bodyMedium)
        }
    }
}

@Composable
private fun highlight(hit: SearchHit): AnnotatedString {
    val style = SpanStyle(
        fontWeight = FontWeight.SemiBold,
        background = MaterialTheme.colorScheme.primaryContainer,
        color = MaterialTheme.colorScheme.onPrimaryContainer,
    )
    return buildAnnotatedString {
        var position = 0
        for (range in hit.matches) {
            append(hit.snippet.substring(position, range.first))
            withStyle(style) { append(hit.snippet.substring(range.first, range.last + 1)) }
            position = range.last + 1
        }
        append(hit.snippet.substring(position))
    }
}

/**
 * Finds every word of the query in transcripts, ignoring case and accents (Slovak `á` matches `a`,
 * Russian `ё` matches `е`). The snippet is cut around the first match.
 */
private fun search(conversations: List<Conversation>, query: String): List<SearchHit> {
    val terms = fold(query).split(Regex("\\s+")).filter { it.length >= 2 }
    if (terms.isEmpty()) return emptyList()
    return conversations.mapNotNull { conversation ->
        // Summary and action items first, so a match there gives the most useful snippet.
        val transcript = conversation.transcript?.let(::plainText) ?: return@mapNotNull null
        val text = listOf(searchableSummary(conversation.summary), transcript).filter { it.isNotBlank() }.joinToString(" · ")
        val folded = fold(text)
        if (folded.length != text.length) return@mapNotNull null
        if (!terms.all { folded.contains(it) }) return@mapNotNull null
        val first = terms.minOf { folded.indexOf(it) }
        val roughStart = (first - 60).coerceAtLeast(0)
        val space = text.indexOf(' ', roughStart)
        val start = if (roughStart > 0 && space in roughStart until first) space + 1 else roughStart
        val end = (first + 140).coerceAtMost(text.length)
        val snippet = (if (start > 0) "…" else "") + text.substring(start, end) + if (end < text.length) "…" else ""
        val foldedSnippet = fold(snippet)
        val matches = terms.flatMap { term ->
            Regex(Regex.escape(term)).findAll(foldedSnippet).map { it.range }.toList()
        }.sortedBy { it.first }.fold(mutableListOf<IntRange>()) { acc, range ->
            if (acc.isNotEmpty() && range.first <= acc.last().last) acc[acc.lastIndex] = acc.last().first..maxOf(acc.last().last, range.last)
            else acc += range
            acc
        }
        val count = terms.sumOf { term -> Regex(Regex.escape(term)).findAll(folded).count() }
        SearchHit(conversation, snippet, matches, count)
    }.sortedByDescending { it.conversation.capturedAt }
}

/** Lowercase without diacritics, keeping string length so match positions map back to the original. */
private fun fold(text: String): String = buildString(text.length) {
    for (char in text) {
        val base = Normalizer.normalize(char.toString(), Normalizer.Form.NFD).firstOrNull() ?: char
        append(if (char == 'ё' || char == 'Ё') 'е' else base.lowercaseChar())
    }
}
