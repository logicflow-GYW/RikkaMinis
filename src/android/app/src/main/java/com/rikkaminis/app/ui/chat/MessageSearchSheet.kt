package com.rikkaminis.app.ui.chat

import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DatePickerDialog
import androidx.compose.material3.DateRangePicker
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.rememberDateRangePickerState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.rikkaminis.app.R
import com.rikkaminis.app.data.db.ChatSessionEntity
import com.rikkaminis.app.data.repository.ChatRepository
import com.rikkaminis.app.data.repository.MessageSearchMatch
import com.rikkaminis.app.data.repository.messageSearchKeywords
import com.rikkaminis.app.ui.components.MinisTextButton
import com.rikkaminis.app.ui.theme.ChatColors
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay

/** The material picker encodes calendar days at UTC midnight. Search the
 * corresponding local days, including days with a daylight saving change. */
internal data class MessageSearchDates(val first: Long, val last: Long) {
    fun bounds(zone: ZoneId): LongRange {
        val start = Instant.ofEpochMilli(first).atZone(ZoneOffset.UTC).toLocalDate()
        val end = Instant.ofEpochMilli(last).atZone(ZoneOffset.UTC).toLocalDate()
        return start.atStartOfDay(zone).toInstant().toEpochMilli() until
            end.plusDays(1).atStartOfDay(zone).toInstant().toEpochMilli()
    }
}

@Composable
internal fun MessageSearchSheet(
    repository: ChatRepository,
    sessions: List<ChatSessionEntity>,
    currentSessionId: String,
    onDismiss: () -> Unit,
    onSelect: (MessageSearchMatch) -> Unit,
) {
    var query by remember { mutableStateOf("") }
    var scope by remember { mutableStateOf<String?>(null) }
    var role by remember { mutableStateOf<String?>(null) }
    var dates by remember { mutableStateOf<MessageSearchDates?>(null) }
    var pickingSession by remember { mutableStateOf(false) }
    var pickingDates by remember { mutableStateOf(false) }
    val untitled = stringResource(R.string.move_to_sheet_untitled)
    val allChats = stringResource(R.string.message_search_all_chats)
    val thisChat = stringResource(R.string.message_search_this_chat)
    val titles = remember(sessions, untitled) {
        sessions.associate { it.id to (it.title?.takeIf(String::isNotBlank) ?: untitled) }
    }
    val scopeLabel = when (scope) {
        null -> allChats
        currentSessionId -> thisChat
        else -> titles[scope] ?: untitled
    }
    val terms = remember(query) { messageSearchKeywords(query) }
    val zone = ZoneId.systemDefault()
    val range = remember(dates, zone) { dates?.bounds(zone) }
    val locale = LocalConfiguration.current.locales[0]
    val day = remember(locale, zone) {
        DateTimeFormatter.ofLocalizedDate(FormatStyle.SHORT).withLocale(locale).withZone(zone)
    }
    val dateLabel = if (range == null) stringResource(R.string.message_search_any_date) else {
        val start = day.format(Instant.ofEpochMilli(range.first))
        val end = day.format(Instant.ofEpochMilli(range.last))
        if (start == end) start else "$start – $end"
    }
    StandardChatSheet(
        title = if (pickingSession) stringResource(R.string.message_search_choose_chat)
                else stringResource(R.string.message_search_title),
        onDismiss = onDismiss,
        onBackPress = if (pickingSession) ({ pickingSession = false }) else null,
    ) {
        if (pickingSession) {
            val choose: (String?) -> Unit = { scope = it; pickingSession = false }
            LazyColumn {
                item { ScopeRow(allChats, scope == null) { choose(null) } }
                item { ScopeRow(thisChat, scope == currentSessionId) { choose(currentSessionId) } }
                items(sessions, key = { it.id }) { session ->
                    if (session.id != currentSessionId) {
                        ScopeRow(titles.getValue(session.id), scope == session.id, session.lastMessage) {
                            choose(session.id)
                        }
                    }
                }
            }
            return@StandardChatSheet
        }
        val focus = LocalFocusManager.current
        Column(Modifier.fillMaxWidth()) {
            OutlinedTextField(
                value = query,
                onValueChange = { query = it },
                maxLines = 3,
                modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 6.dp),
                shape = RoundedCornerShape(20.dp),
                textStyle = MaterialTheme.typography.bodyMedium,
                placeholder = { Text(stringResource(R.string.input_history_search)) },
                leadingIcon = { Icon(Icons.Default.Search, null, Modifier.size(20.dp)) },
                trailingIcon = {
                    if (query.isNotEmpty()) {
                        IconButton(onClick = { query = "" }) {
                            Icon(Icons.Default.Close, stringResource(R.string.model_picker_search_clear))
                        }
                    }
                },
            )
            Row(
                Modifier.horizontalScroll(rememberScrollState()).padding(horizontal = 16.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                FilterChip(
                    selected = scope != null,
                    onClick = { focus.clearFocus(); pickingSession = true },
                    label = {
                        Text(scopeLabel, Modifier.widthIn(max = 144.dp), maxLines = 1, overflow = TextOverflow.Ellipsis)
                    },
                )
                Box {
                    var expanded by remember { mutableStateOf(false) }
                    FilterChip(
                        selected = role != null,
                        onClick = { focus.clearFocus(); expanded = true },
                        label = { Text(roleLabel(role)) },
                    )
                    DropdownMenu(expanded, onDismissRequest = { expanded = false }) {
                        for (option in listOf(null, "user", "assistant")) {
                            DropdownMenuItem(
                                text = { Text(roleLabel(option)) },
                                onClick = { role = option; expanded = false },
                            )
                        }
                    }
                }
                FilterChip(
                    selected = range != null,
                    onClick = { focus.clearFocus(); pickingDates = true },
                    label = { Text(dateLabel) },
                )
            }
            if (terms.isEmpty()) {
                Text(
                    stringResource(R.string.message_search_hint),
                    modifier = Modifier.padding(20.dp),
                    style = MaterialTheme.typography.bodyMedium,
                    color = ChatColors.secondaryText,
                )
            } else {
                // A different query owns a new list, cursor and loading job.
                key(terms, scope, role, range) {
                    MessageResults(repository, terms, scope, role, range, titles, onSelect)
                }
            }
        }
    }
    if (pickingDates) {
        SearchDatePicker(dates) { dates = it; pickingDates = false }
    }
}

@Composable
private fun ScopeRow(title: String, selected: Boolean, preview: String? = null, choose: () -> Unit) {
    Column(Modifier.fillMaxWidth().clickable(onClick = choose).padding(horizontal = 20.dp, vertical = 12.dp)) {
        Text(
            title,
            color = if (selected) MaterialTheme.colorScheme.primary else ChatColors.primaryText,
            fontWeight = FontWeight.Medium,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        if (!preview.isNullOrBlank()) {
            Text(preview, style = MaterialTheme.typography.bodySmall, color = ChatColors.secondaryText,
                maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
    }
}

@Composable
private fun roleLabel(role: String?): String = stringResource(
    when (role) {
        "user" -> R.string.message_search_user
        "assistant" -> R.string.message_search_assistant
        else -> R.string.message_search_all_roles
    },
)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun SearchDatePicker(dates: MessageSearchDates?, close: (MessageSearchDates?) -> Unit) {
    val picker = rememberDateRangePickerState(dates?.first, dates?.last)
    DatePickerDialog(
        onDismissRequest = { close(dates) },
        confirmButton = {
            MinisTextButton(
                enabled = picker.selectedStartDateMillis != null,
                onClick = {
                    picker.selectedStartDateMillis?.let { start ->
                        close(MessageSearchDates(start, picker.selectedEndDateMillis ?: start))
                    }
                },
            ) { Text(stringResource(R.string.ok)) }
        },
        dismissButton = {
            if (dates != null) {
                MinisTextButton(onClick = { close(null) }) { Text(stringResource(R.string.model_picker_search_clear)) }
            }
            MinisTextButton(onClick = { close(dates) }) { Text(stringResource(R.string.cancel)) }
        },
    ) {
        DateRangePicker(state = picker, modifier = Modifier.weight(1f))
    }
}

private const val PAGE_SIZE = 40

@Composable
private fun MessageResults(
    repository: ChatRepository,
    terms: List<String>,
    scope: String?,
    role: String?,
    range: LongRange?,
    titles: Map<String, String>,
    onSelect: (MessageSearchMatch) -> Unit,
) {
    var matches by remember { mutableStateOf(emptyList<MessageSearchMatch>()) }
    var request by remember { mutableIntStateOf(0) }
    var more by remember { mutableStateOf(false) }
    var loading by remember { mutableStateOf(true) }
    var failed by remember { mutableStateOf(false) }
    LaunchedEffect(request) {
        loading = true
        failed = false
        if (request == 0) delay(300)
        try {
            val page = repository.searchMessages(
                sessionIds = scope?.let { listOf(it) },
                keywords = terms,
                limit = PAGE_SIZE + 1,
                startMs = range?.first,
                endMs = range?.last,
                role = role,
                before = matches.lastOrNull(),
            )
            matches = matches + page.take(PAGE_SIZE)
            more = page.size > PAGE_SIZE
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            failed = true
        } finally {
            loading = false
        }
    }
    val locale = LocalConfiguration.current.locales[0]
    val time = remember(locale) {
        DateTimeFormatter.ofLocalizedDateTime(FormatStyle.SHORT).withLocale(locale).withZone(ZoneId.systemDefault())
    }
    val untitled = stringResource(R.string.move_to_sheet_untitled)
    LazyColumn(Modifier.fillMaxWidth()) {
        items(matches, key = { it.messageId }) { match ->
            Column(
                Modifier.fillMaxWidth().clickable { onSelect(match) }.padding(horizontal = 20.dp, vertical = 12.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        titles[match.sessionId] ?: untitled,
                        modifier = Modifier.weight(1f),
                        style = MaterialTheme.typography.titleSmall,
                        color = ChatColors.primaryText,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(time.format(Instant.ofEpochMilli(match.createdAt)),
                        style = MaterialTheme.typography.labelSmall, color = ChatColors.secondaryText)
                }
                val accent = MaterialTheme.colorScheme.primary
                val label = roleLabel(match.role)
                val body = remember(match, label, terms, accent) {
                    buildAnnotatedString {
                        append(label)
                        append("  ")
                        val from = length
                        val snippet = match.snippet
                        val first = terms.map { snippet.indexOf(it, ignoreCase = true) }.filter { it >= 0 }.minOrNull() ?: 0
                        val start = (first - 16).coerceAtLeast(0)
                        if (start > 0) append("…")
                        val base = length - start
                        append(snippet.substring(start).replace('\n', ' ').replace('\r', ' '))
                        addStyle(SpanStyle(color = accent), 0, from)
                        for (term in terms) {
                            val at = snippet.indexOf(term, start, ignoreCase = true)
                            if (at >= 0) addStyle(SpanStyle(color = accent, fontWeight = FontWeight.Bold),
                                base + at, base + at + term.length)
                        }
                    }
                }
                Text(body, style = MaterialTheme.typography.bodyMedium, color = ChatColors.primaryText,
                    maxLines = 3, overflow = TextOverflow.Ellipsis)
            }
            HorizontalDivider(Modifier.padding(horizontal = 20.dp), thickness = 0.5.dp, color = ChatColors.separator)
        }
        item {
            Column(
                Modifier.fillMaxWidth().padding(16.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                when {
                    loading -> CircularProgressIndicator(Modifier.size(20.dp))
                    failed -> {
                        Text(stringResource(R.string.message_search_error), color = ChatColors.secondaryText)
                        MinisTextButton(onClick = { request++ }) { Text(stringResource(R.string.chat_longpress_retry)) }
                    }
                    more -> MinisTextButton(onClick = { request++ }) { Text(stringResource(R.string.message_search_more)) }
                    matches.isEmpty() -> Text(stringResource(R.string.input_history_no_match), color = ChatColors.secondaryText)
                }
            }
        }
    }
}
