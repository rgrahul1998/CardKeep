package app.cardkeep.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowLeft
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.outlined.Circle
import androidx.compose.material.icons.outlined.EventRepeat
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledIconButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import app.cardkeep.data.MonthlyDone
import app.cardkeep.data.MonthlyItem
import app.cardkeep.data.monthKey
import app.cardkeep.domain.Dates
import app.cardkeep.domain.Money
import java.time.LocalDate
import java.time.YearMonth
import java.time.format.DateTimeFormatter
import java.time.temporal.ChronoUnit
import java.util.Locale

private val monthTitle = DateTimeFormatter.ofPattern("MMMM yyyy", Locale.ENGLISH)

/** "End of month" or "5th of each month". */
private fun dueRule(item: MonthlyItem) =
    if (item.dueDay == MonthlyItem.END_OF_MONTH) "By end of month" else "By the ${ordinal(item.dueDay)}"

/**
 * Monthly to-dos that aren't card bills (money home, topping up the SIP account). Each month starts fresh:
 * tick an item when it's done. Earlier months stay browsable as a log.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun MonthlyScreen(
    items: List<MonthlyItem>?,
    done: List<MonthlyDone>,
    onSave: (MonthlyItem) -> Unit,
    onDelete: (Long) -> Unit,
    onToggle: (item: MonthlyItem, month: YearMonth, done: Boolean) -> Unit,
) {
    val thisMonth = YearMonth.now()
    var monthText by rememberSaveable { mutableStateOf(thisMonth.toString()) }
    val month = YearMonth.parse(monthText)
    var editing by remember { mutableStateOf<MonthlyItem?>(null) }
    val locked = LocalLocked.current
    LaunchedEffect(locked) { if (locked) editing = null }

    val actions: @Composable () -> Unit = {
        FilledIconButton(
            onClick = { editing = MonthlyItem(name = "") }, modifier = Modifier.padding(end = 8.dp),
            colors = IconButtonDefaults.filledIconButtonColors(containerColor = MaterialTheme.colorScheme.primary),
        ) { Icon(Icons.Filled.Add, "Add monthly item") }
    }
    val hosted = hostedHeader("Monthly", actions)
    Scaffold(
        topBar = {
            if (!hosted) TopAppBar(
                colors = TopAppBarDefaults.topAppBarColors(containerColor = MaterialTheme.colorScheme.background),
                title = { Text("Monthly", style = MaterialTheme.typography.titleLarge) },
                actions = { actions() },
            )
        },
    ) { pad ->
        Box(Modifier.fillMaxSize().padding(top = pad.calculateTopPadding())) {
            if (items == null) return@Box
            if (items.isEmpty()) {
                Column(
                    Modifier.fillMaxSize().padding(horizontal = 24.dp).padding(bottom = FloatingBarClearance),
                    verticalArrangement = Arrangement.Center,
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    Icon(Icons.Outlined.EventRepeat, null, tint = MaterialTheme.colorScheme.onSurfaceVariant)
                    Spacer(Modifier.height(12.dp))
                    Text("Nothing monthly yet", style = MaterialTheme.typography.headlineSmall)
                    Spacer(Modifier.height(6.dp))
                    Text(
                        "Add what you do every month, like money home or a top-up for the account your SIP debits. " +
                            "Tick each one off when it's done; every month starts fresh.",
                        style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
                        textAlign = TextAlign.Center,
                    )
                    Spacer(Modifier.height(20.dp))
                    Button(onClick = { editing = MonthlyItem(name = "") }) { Text("Add one") }
                }
            } else {
                val today = LocalDate.now()
                val key = monthKey(month)
                val doneHere = done.filter { it.month == key }.associateBy { it.itemId }
                val shown = items.filter { it.existedIn(month) || it.id in doneHere }
                val (finished, open) = shown.partition { it.id in doneHere }
                val todo = open.sortedBy { it.dueDate(month) }
                val total = shown.sumOf { doneHere[it.id]?.amountPaise ?: it.amountPaise }
                val paid = finished.sumOf { doneHere[it.id]!!.amountPaise }

                Column(
                    Modifier.fillMaxSize().verticalScroll(rememberScrollState())
                        .navigationBarsPadding().padding(bottom = FloatingBarClearance),
                ) {
                    MonthSwitcher(month, canGoForward = month < thisMonth) { monthText = it.toString() }
                    if (shown.isNotEmpty()) Column(Modifier.padding(horizontal = 20.dp)) {
                        Text(
                            if (todo.isEmpty()) "All done" else "${todo.size} of ${shown.size} left",
                            style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        Text(Money.inr(total - paid), style = MaterialTheme.typography.displaySmall.tabular)
                        Text(
                            "${Money.inr(paid)} of ${Money.inr(total)} done",
                            style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }

                    if (shown.isEmpty()) {
                        Spacer(Modifier.height(16.dp))
                        Panel(Modifier.padding(horizontal = Gutter)) {
                            Text("Nothing for ${month.format(monthTitle)}", style = MaterialTheme.typography.bodyLarge)
                            Text(
                                "Your monthly items were added after this month.",
                                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }

                    if (todo.isNotEmpty()) {
                        SectionHeader("To do", Modifier.padding(horizontal = Gutter), trailing = Money.inr(todo.sumOf { it.amountPaise }))
                        Panel(Modifier.padding(horizontal = Gutter), padded = false) {
                            todo.forEachIndexed { i, item ->
                                if (i > 0) RowDivider()
                                val due = item.dueDate(month)
                                val days = ChronoUnit.DAYS.between(today, due)
                                val color = when {
                                    days < 0 -> Danger
                                    days <= 3 -> Amber
                                    else -> null
                                }
                                MonthlyRow(
                                    item, false,
                                    "${dueRule(item)} · ${Dates.short(due)}" + if (month == thisMonth) " · ${Dates.relative(days)}" else "",
                                    color, item.amountPaise,
                                    onClick = { editing = item }, onToggle = { onToggle(item, month, true) },
                                )
                            }
                        }
                    }
                    if (finished.isNotEmpty()) {
                        SectionHeader("Done", Modifier.padding(horizontal = Gutter), trailing = Money.inr(paid))
                        Panel(Modifier.padding(horizontal = Gutter), padded = false) {
                            finished.sortedBy { doneHere[it.id]!!.doneOnEpochDay }.forEachIndexed { i, item ->
                                if (i > 0) RowDivider()
                                val d = doneHere[item.id]!!
                                MonthlyRow(
                                    item, true, "Done ${Dates.short(LocalDate.ofEpochDay(d.doneOnEpochDay))}", Good, d.amountPaise,
                                    onClick = { editing = item }, onToggle = { onToggle(item, month, false) },
                                )
                            }
                        }
                    }
                }
            }
        }
    }

    editing?.takeIf { !locked }?.let { item ->
        MonthlySheet(
            item = item,
            onDismiss = { editing = null },
            onSave = { editing = null; onSave(it) },
            onDelete = { editing = null; onDelete(item.id) },
        )
    }
}

@Composable
private fun MonthSwitcher(month: YearMonth, canGoForward: Boolean, onChange: (YearMonth) -> Unit) {
    Row(Modifier.fillMaxWidth().padding(horizontal = 8.dp), verticalAlignment = Alignment.CenterVertically) {
        IconButton(onClick = { onChange(month.minusMonths(1)) }) {
            Icon(Icons.AutoMirrored.Filled.KeyboardArrowLeft, "Previous month")
        }
        Text(
            month.format(monthTitle), style = MaterialTheme.typography.titleMedium,
            textAlign = TextAlign.Center, modifier = Modifier.weight(1f),
        )
        IconButton(onClick = { onChange(month.plusMonths(1)) }, enabled = canGoForward) {
            Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight, "Next month")
        }
    }
}

@Composable
private fun MonthlyRow(
    item: MonthlyItem, isDone: Boolean, subtitle: String, subtitleColor: androidx.compose.ui.graphics.Color?, amount: Long,
    onClick: () -> Unit, onToggle: () -> Unit,
) {
    Row(
        Modifier.fillMaxWidth().clickable(onClick = onClick)
            .padding(start = 4.dp, end = 16.dp, top = 4.dp, bottom = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        IconButton(onClick = onToggle) {
            if (isDone) Icon(Icons.Filled.CheckCircle, "Mark ${item.name} not done", tint = Good)
            else Icon(Icons.Outlined.Circle, "Mark ${item.name} done", tint = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Column(Modifier.weight(1f).padding(start = 4.dp, top = 8.dp, bottom = 8.dp)) {
            Text(item.name, style = MaterialTheme.typography.bodyLarge)
            Text(
                subtitle, style = MaterialTheme.typography.bodySmall,
                color = subtitleColor ?: MaterialTheme.colorScheme.onSurfaceVariant,
            )
            if (item.note.isNotBlank()) Text(item.note, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        if (amount > 0) Text(Money.inr(amount), style = MaterialTheme.typography.bodyLarge.tabular, modifier = Modifier.padding(start = 8.dp))
    }
}

@Composable
private fun MonthlySheet(item: MonthlyItem, onDismiss: () -> Unit, onSave: (MonthlyItem) -> Unit, onDelete: () -> Unit) {
    val isNew = item.id == 0L
    var name by remember { mutableStateOf(item.name) }
    var amount by remember { mutableStateOf(Money.toInput(item.amountPaise)) }
    var endOfMonth by remember { mutableStateOf(item.dueDay == MonthlyItem.END_OF_MONTH) }
    var day by remember { mutableStateOf(if (item.dueDay == MonthlyItem.END_OF_MONTH) "" else item.dueDay.toString()) }
    var note by remember { mutableStateOf(item.note) }
    var confirmDelete by remember { mutableStateOf(false) }

    val paise = Money.parse(amount)
    val dayNum = day.toIntOrNull()?.takeIf { it in 1..31 }
    val valid = name.isNotBlank() && paise != null && (endOfMonth || dayNum != null)

    EditSheet(
        title = if (isNew) "Add monthly item" else "Edit monthly item",
        note = (if (isNew) "Something you do every month, like sending money home or topping up an account. " else "") +
            "You're reminded 3 days before and on the day, until it's ticked off.",
        onDismiss = onDismiss,
        confirmLabel = if (isNew) "Add" else "Save",
        confirmEnabled = valid,
        onConfirm = {
            if (valid) onSave(
                item.copy(
                    name = name.trim(), amountPaise = paise!!, note = note.trim(),
                    dueDay = if (endOfMonth) MonthlyItem.END_OF_MONTH else dayNum!!,
                ),
            )
        },
    ) {
        OutlinedTextField(
            name, { name = it }, label = { Text("What") }, placeholder = { Text("e.g. Money to Mom") }, singleLine = true,
            keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.Sentences), modifier = Modifier.fillMaxWidth(),
        )
        MoneyField("Amount (optional)", amount) { amount = it }
        Text("Due", style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            FilterChip(endOfMonth, { endOfMonth = true }, label = { Text("End of month") })
            FilterChip(!endOfMonth, { endOfMonth = false }, label = { Text("On a day") })
        }
        if (!endOfMonth) OutlinedTextField(
            day, { v -> day = v.filter(Char::isDigit).take(2) }, label = { Text("Day of month") }, singleLine = true,
            isError = day.isNotEmpty() && dayNum == null,
            supportingText = { Text("1 to 31. In shorter months, the last day.") },
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number), modifier = Modifier.fillMaxWidth(),
        )
        OutlinedTextField(
            note, { note = it }, label = { Text("Note (optional)") }, placeholder = { Text("e.g. to HDFC savings, SIP on the 5th") },
            singleLine = true, modifier = Modifier.fillMaxWidth(),
        )
        if (!isNew) TextButton(onClick = { confirmDelete = true }) { Text("Delete", color = Danger) }
    }
    if (confirmDelete) ConfirmDialog(
        title = "Delete ${item.name}?",
        body = "It's removed from every month, along with its done history. This can't be undone.",
        onDismiss = { confirmDelete = false },
        onConfirm = { confirmDelete = false; onDelete() },
    )
}
