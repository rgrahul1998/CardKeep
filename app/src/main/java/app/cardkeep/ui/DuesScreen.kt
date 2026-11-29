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
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.outlined.CheckCircle
import androidx.compose.material.icons.outlined.ExpandLess
import androidx.compose.material.icons.outlined.ExpandMore
import androidx.compose.material.icons.outlined.Lock
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledIconButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.MaterialTheme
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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import app.cardkeep.data.Payment
import app.cardkeep.data.Statement
import app.cardkeep.data.isCredit
import app.cardkeep.domain.Billing
import app.cardkeep.domain.CardWithDue
import app.cardkeep.domain.Dates
import app.cardkeep.domain.Money
import java.time.LocalDate
import java.time.YearMonth
import java.time.temporal.ChronoUnit

/** "Due this week" covers this many days ahead. */
private const val DUE_SOON_DAYS = 7

/** Statements generating within this many days are listed. */
private const val STATEMENT_SOON_DAYS = 5

/** The next statement date on or after [today] for a card's statement day. */
private fun nextStatement(day: Int, today: LocalDate): LocalDate {
    val ym = YearMonth.from(today)
    val thisMonth = Billing.statementDate(ym, day)
    return if (thisMonth.isBefore(today)) Billing.statementDate(ym.plusMonths(1), day) else thisMonth
}

/** First tab: what needs paying, sorted by urgency. Only credit cards with billing dates set have dues. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun DuesScreen(
    cards: List<CardWithDue>?,
    statements: List<Statement>,
    payments: List<Payment>,
    deviceSecure: Boolean,
    onOpen: (Long) -> Unit,
    onAdd: () -> Unit,
    onLock: () -> Unit,
    onSettings: () -> Unit,
    onShowCards: () -> Unit,
    onMarkPaid: (cardId: Long, dueEpochDay: Long, paise: Long) -> Unit,
) {
    var paying by remember { mutableStateOf<CardWithDue?>(null) }
    var showPaid by rememberSaveable { mutableStateOf(false) }
    val locked = LocalLocked.current
    LaunchedEffect(locked) { if (locked) paying = null }

    val actions: @Composable () -> Unit = {
        if (deviceSecure) IconButton(onClick = onLock) { Icon(Icons.Outlined.Lock, "Lock now") }
        IconButton(onClick = onSettings) { Icon(Icons.Outlined.Settings, "Settings") }
        FilledIconButton(
            onClick = onAdd, modifier = Modifier.padding(end = 8.dp),
            colors = IconButtonDefaults.filledIconButtonColors(containerColor = MaterialTheme.colorScheme.primary),
        ) { Icon(Icons.Filled.Add, "Add card") }
    }
    val hosted = hostedHeader("Dues", actions)
    Scaffold(
        topBar = {
            if (!hosted) TopAppBar(
                colors = TopAppBarDefaults.topAppBarColors(containerColor = MaterialTheme.colorScheme.background),
                title = { Text("Dues", style = MaterialTheme.typography.titleLarge) },
                actions = { actions() },
            )
        },
    ) { pad ->
        Box(Modifier.fillMaxSize().padding(top = pad.calculateTopPadding())) {
            if (cards == null) return@Box
            val credit = cards.filter { it.card.isCredit }
            if (credit.isEmpty()) {
                Column(
                    Modifier.fillMaxSize().padding(horizontal = 24.dp).padding(bottom = FloatingBarClearance),
                    verticalArrangement = Arrangement.Center,
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    Text(if (cards.isEmpty()) "No cards yet" else "No credit cards", style = MaterialTheme.typography.headlineSmall)
                    Spacer(Modifier.height(6.dp))
                    Text(
                        "Dues and statements show up here once you add a credit card.",
                        style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
                        textAlign = TextAlign.Center,
                    )
                    Spacer(Modifier.height(20.dp))
                    if (cards.isEmpty()) Button(onClick = onAdd) { Text("Add a card") }
                    else TextButton(onClick = onShowCards) { Text("Go to Cards") }
                }
                return@Box
            }

            val today = LocalDate.now()
            val billed = credit.filter { it.card.billingSet }
            val unpaid = billed.filter { !it.due.lastCyclePaid }.sortedBy { it.due.dueDate }
            val overdue = unpaid.filter { it.due.overdue }
            val soon = unpaid.filter { !it.due.overdue && it.due.daysLeft <= DUE_SOON_DAYS }
            val later = unpaid.filter { it.due.daysLeft > DUE_SOON_DAYS }
            val paid = billed.filter { it.due.lastCyclePaid }.sortedBy { it.due.dueDate }
            val statementsSoon = billed
                .map { it to nextStatement(it.card.statementDay, today) }
                .filter { (_, d) -> ChronoUnit.DAYS.between(today, d) in 0..STATEMENT_SOON_DAYS.toLong() }
                .sortedBy { it.second }
            val noDates = credit.filter { !it.card.billingSet }

            Column(
                Modifier.fillMaxSize().verticalScroll(rememberScrollState())
                    .navigationBarsPadding().padding(bottom = FloatingBarClearance),
            ) {
                Summary(credit, unpaid)
                Spacer(Modifier.height(4.dp))

                if (unpaid.isEmpty() && billed.isNotEmpty()) {
                    Panel(Modifier.padding(horizontal = Gutter)) {
                        Text("All caught up", style = MaterialTheme.typography.titleMedium)
                        Text(
                            "Every bill this cycle is paid.",
                            style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    Spacer(Modifier.height(4.dp))
                }
                DueSection("Overdue", overdue, Danger, onOpen) { paying = it }
                DueSection("Due this week", soon, null, onOpen) { paying = it }
                DueSection("Coming up", later, null, onOpen) { paying = it }

                if (statementsSoon.isNotEmpty()) {
                    SectionTitle("Statements soon")
                    Panel(Modifier.padding(horizontal = Gutter), padded = false) {
                        statementsSoon.forEachIndexed { i, (cw, date) ->
                            if (i > 0) RowDivider()
                            DueRow(
                                cw,
                                "Statement ${Dates.weekday(date)} · ${Dates.relative(ChronoUnit.DAYS.between(today, date))}",
                                null, { onOpen(cw.card.id) }, null, showAmount = false,
                            )
                        }
                    }
                    Spacer(Modifier.height(4.dp))
                }

                if (paid.isNotEmpty()) {
                    val muted = MaterialTheme.colorScheme.onSurfaceVariant
                    Row(
                        Modifier.fillMaxWidth().clickable { showPaid = !showPaid }
                            .padding(start = Gutter + 4.dp, end = Gutter, top = 14.dp, bottom = 0.dp).heightIn(min = 48.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text("Paid this cycle", style = MaterialTheme.typography.titleSmall, color = muted, modifier = Modifier.weight(1f))
                        Text("${paid.size}", style = MaterialTheme.typography.titleSmall.tabular, color = muted, modifier = Modifier.padding(end = 4.dp))
                        Icon(
                            if (showPaid) Icons.Outlined.ExpandLess else Icons.Outlined.ExpandMore,
                            if (showPaid) "Hide paid" else "Show paid",
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    if (showPaid) {
                        Panel(Modifier.padding(horizontal = Gutter), padded = false) {
                            paid.forEachIndexed { i, cw ->
                                if (i > 0) RowDivider()
                                DueRow(cw, "Paid · next due ${Dates.short(cw.due.dueDate)}", null, { onOpen(cw.card.id) }, null)
                            }
                        }
                    }
                    Spacer(Modifier.height(16.dp))
                }

                if (noDates.isNotEmpty()) {
                    Panel(Modifier.padding(horizontal = Gutter).clickable(onClick = onShowCards)) {
                        Text(
                            "${noDates.size} credit card${if (noDates.size == 1) " has" else "s have"} no due date set",
                            style = MaterialTheme.typography.bodyLarge,
                        )
                        Text(
                            "Set the statement day on each card to track its dues here.",
                            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }
        }
    }

    paying?.takeIf { !locked }?.let { cw ->
        val c = cw.card
        val d = cw.due
        val dueDay = d.dueDate.toEpochDay()
        // Same prefill as the card's detail screen: what's left of this due's statement, else the outstanding.
        val latest = statements.filter { it.cardId == c.id }.maxByOrNull { it.statementEpochDay }?.takeIf { it.dueEpochDay == dueDay }
        val paidForDue = payments.filter { it.cardId == c.id && it.dueEpochDay == dueDay }.sumOf { it.amountPaise }
        MarkPaidSheet(
            dueLabel = Dates.weekday(d.dueDate),
            total = latest?.totalDuePaise?.let { it - paidForDue } ?: c.outstandingPaise,
            minimum = latest?.minDuePaise,
            onDismiss = { paying = null },
            onConfirm = { paise -> paying = null; onMarkPaid(c.id, dueDay, paise) },
        )
    }
}

@Composable
private fun Summary(credit: List<CardWithDue>, unpaid: List<CardWithDue>) {
    val outstanding = credit.sumOf { it.card.outstandingPaise }
    val limit = credit.sumOf { it.card.limitPaise }
    val overdue = unpaid.count { it.due.overdue }
    val next = unpaid.firstOrNull { !it.due.overdue }
    Column(Modifier.padding(horizontal = 20.dp)) {
        Text("Total outstanding", style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Text(Money.inr(outstanding), style = MaterialTheme.typography.displaySmall.tabular)
        Spacer(Modifier.height(4.dp))
        Text(
            buildString {
                if (limit > 0) append("${(outstanding * 100 / limit)}% of ${Money.inr(limit)} limit")
                if (overdue > 0) {
                    if (isNotEmpty()) append("  ·  ")
                    append("$overdue overdue")
                }
                if (next != null) {
                    if (isNotEmpty()) append("  ·  ")
                    append("next due ${Dates.short(next.due.dueDate)}")
                }
            },
            style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

@Composable
private fun DueSection(
    title: String, cards: List<CardWithDue>, titleColor: Color?, onOpen: (Long) -> Unit, onPay: (CardWithDue) -> Unit,
) {
    if (cards.isEmpty()) return
    val total = cards.sumOf { it.card.outstandingPaise }
    SectionHeader(
        title, Modifier.padding(horizontal = Gutter), trailing = Money.inr(total),
        color = titleColor ?: MaterialTheme.colorScheme.onSurfaceVariant,
    )
    Panel(Modifier.padding(horizontal = Gutter), padded = false) {
        cards.forEachIndexed { i, cw ->
            if (i > 0) RowDivider()
            val days = cw.due.daysLeft
            val color = when {
                cw.due.overdue || days <= 2 -> Danger
                days <= 5 -> Amber
                else -> null
            }
            DueRow(cw, "${Dates.weekday(cw.due.dueDate)} · ${Dates.relative(days)}", color, { onOpen(cw.card.id) }, onPay = { onPay(cw) })
        }
    }
    Spacer(Modifier.height(4.dp))
}

@Composable
private fun DueRow(
    cw: CardWithDue, subtitle: String, subtitleColor: Color?, onClick: () -> Unit, onPay: (() -> Unit)?, showAmount: Boolean = true,
) {
    val c = cw.card
    Row(
        Modifier.fillMaxWidth().clickable(onClick = onClick)
            .heightIn(min = 60.dp).padding(start = 16.dp, end = if (onPay != null) 4.dp else 16.dp, top = 8.dp, bottom = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        BankBadge(c.issuer, size = 34.dp)
        Column(Modifier.weight(1f).padding(start = 14.dp)) {
            Text(c.nickname, style = MaterialTheme.typography.bodyLarge)
            Text(
                "•• ${c.last4} · $subtitle", style = MaterialTheme.typography.bodySmall,
                color = subtitleColor ?: MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        if (showAmount) Text(Money.inr(c.outstandingPaise), style = MaterialTheme.typography.bodyLarge.tabular, modifier = Modifier.padding(start = 8.dp))
        if (onPay != null) IconButton(onClick = onPay) {
            Icon(Icons.Outlined.CheckCircle, "Mark ${c.nickname} as paid", tint = MaterialTheme.colorScheme.primary)
        }
    }
}
