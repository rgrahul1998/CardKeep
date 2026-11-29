package app.cardkeep.data

import android.content.Context
import androidx.room.withTransaction
import app.cardkeep.CardsApp
import app.cardkeep.domain.Billing
import app.cardkeep.domain.CardWithDue
import app.cardkeep.reminders.Reminders
import app.cardkeep.security.EncryptedDraft
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.map
import java.time.LocalDate

class Repo(private val dao: CardDao, private val ledgerDao: LedgerDao, private val context: Context) {

    // A payment alert can arrive before its statement does, so a new statement is checked against them too.
    val ledger = Ledger(ledgerDao) { cardId -> syncOutstandingFromStatement(cardId); autoMarkPaid(cardId); checkSpends(cardId) }

    val spendLog = SpendLog(CardsApp.from(context).db.spends(), ledgerDao)

    /** Every card, archived included (for history: activity, statements, detail). */
    val everyCard: Flow<List<CardWithDue>> =
        combine(dao.observeCards(), dao.observePayments(), ledgerDao.observeStatements()) { cards, payments, statements ->
            val today = LocalDate.now()
            cards.map { CardWithDue(it, Billing.dueInfo(it, payments, today, statements)) }
                // Cards without a due date (its dueDate is only a placeholder) go after those with one.
                .sortedWith(compareByDescending<CardWithDue> { it.card.pinned }.thenBy { !it.card.billingSet }.thenBy { it.due.dueDate })
        }

    /** Active cards with their current cycle, pinned first, then soonest due. */
    val cards: Flow<List<CardWithDue>> = everyCard.map { list -> list.filter { it.card.archivedAt == null } }

    /** Archived cards, most recently archived first. */
    val archived: Flow<List<CardWithDue>> =
        everyCard.map { list -> list.filter { it.card.archivedAt != null }.sortedByDescending { it.card.archivedAt } }

    val payments: Flow<List<Payment>> = dao.observePayments()

    fun card(id: Long): Flow<CardWithDue?> = everyCard.map { list -> list.firstOrNull { it.card.id == id } }

    suspend fun cardOnce(id: Long): Card? = dao.card(id)

    suspend fun allCards(): List<Card> = dao.cards()

    /** Cards that statements can be matched to (not archived). */
    suspend fun activeCards(includeAll: Boolean = false): List<Card> =
        dao.cards().filter { it.archivedAt == null && (includeAll || it.isCredit) }

    /**
     * Archive (deactivate) or restore a card. Archiving unpins it and cancels its reminders;
     * restoring schedules them again. Statements, transactions, payments and vault data are kept.
     */
    suspend fun setArchived(id: Long, archived: Boolean) {
        val c = dao.card(id) ?: return
        dao.update(c.copy(archivedAt = if (archived) System.currentTimeMillis() else null, pinned = if (archived) false else c.pinned))
        if (archived) Reminders.cancel(context, id) else reschedule(id)
    }

    suspend fun cardWithDue(id: Long): CardWithDue? {
        val c = dao.card(id) ?: return null
        return CardWithDue(c, Billing.dueInfo(c, dao.paymentsFor(id), LocalDate.now(), ledgerDao.statements()))
    }

    suspend fun snapshot(): List<CardWithDue> {
        val payments = dao.payments()
        val statements = ledgerDao.statements()
        val today = LocalDate.now()
        return dao.cards().filter { it.archivedAt == null }.map { CardWithDue(it, Billing.dueInfo(it, payments, today, statements)) }
    }

    suspend fun secret(id: Long): CardSecret? = dao.secret(id)

    /** Saved cardholder names for suggestions, most used first. */
    val holderNames: Flow<List<HolderName>> = dao.observeHolderNames()

    /** A card was saved with [name]: add it if new, and count the use. */
    suspend fun useHolderName(name: String) {
        val n = HolderName.normalise(name).takeIf { it.isNotEmpty() } ?: return
        val now = System.currentTimeMillis()
        CardsApp.from(context).db.withTransaction {
            dao.insertHolderName(n, now)
            dao.bumpHolderName(n, now)
        }
    }

    /** Adds a name from the picker (no uses yet). Returns the stored form. */
    suspend fun addHolderName(name: String): String? {
        val n = HolderName.normalise(name).takeIf { it.isNotEmpty() } ?: return null
        dao.insertHolderName(n, System.currentTimeMillis())
        return n
    }

    suspend fun removeHolderName(name: String) = dao.deleteHolderName(name)

    /**
     * Inserts or updates [card]; non-null fields of [secrets] replace the stored ones, and the fields named in
     * [cleared] ("number", "expiry", "cvv", "holder") are removed.
     */
    suspend fun save(card: Card, secrets: EncryptedDraft?, cleared: Set<String> = emptySet()): Long {
        // The edit form doesn't know about archiving; keep whatever state the stored row has.
        val id = if (card.id == 0L) dao.insert(card) else card.id.also { dao.update(card.copy(archivedAt = dao.card(it)?.archivedAt)) }
        if (secrets != null || cleared.isNotEmpty()) {
            val old = dao.secret(id)
            fun keep(field: String, new: ByteArray?, prev: ByteArray?) = new ?: prev.takeUnless { field in cleared }
            dao.upsertSecret(
                CardSecret(
                    cardId = id,
                    numberEnc = keep("number", secrets?.number, old?.numberEnc),
                    expiryEnc = keep("expiry", secrets?.expiry, old?.expiryEnc),
                    cvvEnc = keep("cvv", secrets?.cvv, old?.cvvEnc),
                    holderEnc = keep("holder", secrets?.holder, old?.holderEnc),
                ),
            )
        }
        reschedule(id)
        return id
    }

    /**
     * Moves every card's details under the auth-bound vault keys ([auth] = true) or the no-auth ones. Reads
     * everything first, so call it right after an auth (old blobs may be auth-bound), then writes in one go.
     */
    suspend fun resealSecrets(auth: Boolean) {
        val db = CardsApp.from(context).db
        val resealed = db.backup().secrets().map { app.cardkeep.security.Vault.reseal(it, auth) }
        db.withTransaction { resealed.forEach { dao.upsertSecret(it) } }
    }

    suspend fun clearCvv(id: Long) {
        val old = dao.secret(id) ?: return
        dao.upsertSecret(CardSecret(id, old.numberEnc, old.expiryEnc, null, old.holderEnc))
    }

    suspend fun delete(id: Long) {
        Reminders.cancel(context, id)
        dao.delete(id)
    }

    /**
     * Pins (up to [app.cardkeep.ui.MAX_PINS]) or unpins a card. When the limit is reached, [replacing] names the
     * pinned card that makes room; without it the pin is refused and false is returned.
     */
    suspend fun setPinned(card: Card, pinned: Boolean, replacing: Long? = null): Boolean =
        // Check first and write both rows together, so a refused pin changes nothing.
        CardsApp.from(context).db.withTransaction {
            if (pinned) {
                val others = dao.cards().count { it.pinned && it.archivedAt == null && it.id != card.id && it.id != replacing }
                if (others >= app.cardkeep.ui.MAX_PINS) return@withTransaction false
                replacing?.takeIf { it != card.id }?.let { id -> dao.card(id)?.let { dao.update(it.copy(pinned = false)) } }
            }
            dao.card(card.id)?.let { dao.update(it.copy(pinned = pinned)) }
            true
        }

    suspend fun setOutstanding(id: Long, paise: Long) {
        val c = dao.card(id) ?: return
        dao.update(c.copy(outstandingPaise = paise))
    }

    /** Records a payment against the cycle due on [dueEpochDay] and silences its reminders. */
    suspend fun markPaid(cardId: Long, dueEpochDay: Long, amountPaise: Long, paidOnEpochDay: Long = LocalDate.now().toEpochDay()) {
        val c = dao.card(cardId) ?: return
        dao.insertPayment(Payment(cardId = cardId, dueEpochDay = dueEpochDay, paidOnEpochDay = paidOnEpochDay, amountPaise = amountPaise))
        dao.update(c.copy(outstandingPaise = (c.outstandingPaise - amountPaise).coerceAtLeast(0)))
        reschedule(cardId)
    }

    suspend fun deletePayment(p: Payment) {
        dao.deletePayment(p.id)
        reschedule(p.cardId)
    }

    /** After a statement import or edit: outstanding = newest statement's total due minus payments against it. */
    private suspend fun syncOutstandingFromStatement(cardId: Long) {
        var c = dao.card(cardId) ?: return
        val mine = ledgerDao.statements().filter { it.cardId == cardId }
        // The newest statement sets the card's limit and billing cycle.
        mine.maxByOrNull { it.statementEpochDay }?.let { s ->
            val offset = s.dueEpochDay?.let { (it - s.statementEpochDay).toInt() }?.takeIf { it in 0..60 }
            c = c.copy(
                limitPaise = s.creditLimitPaise?.takeIf { it > 0 } ?: c.limitPaise,
                statementDay = LocalDate.ofEpochDay(s.statementEpochDay).dayOfMonth,
                dueOffsetDays = offset ?: c.dueOffsetDays,
                billingSet = true, // a real statement gives the cycle, even if it was skipped when adding the card
            )
        }
        val latest = mine.filter { it.totalDuePaise != null }.maxByOrNull { it.statementEpochDay }
        if (latest != null) {
            val paid = dao.paymentsFor(cardId).filter { it.dueEpochDay == latest.dueEpochDay }.sumOf { it.amountPaise }
            c = c.copy(outstandingPaise = (latest.totalDuePaise!! - paid).coerceAtLeast(0))
        }
        dao.update(c)
        reschedule(cardId)
    }

    /**
     * Marks a statement paid when a payment alert matches its bill: within ₹1 of the total due, or of what's
     * left of it after earlier payments. The bill is the newest statement dated on or before the payment.
     * Each alert is used once, so deleting a payment added this way doesn't bring it back.
     */
    suspend fun autoMarkPaid(cardId: Long) {
        val card = dao.card(cardId) ?: return
        if (!card.isCredit) return
        val prefs = CardsApp.from(context).prefs
        val used = prefs.autoPaidSpends
        val alerts = CardsApp.from(context).db.spends().spendsFor(cardId)
            .filter {
                it.kind == app.cardkeep.ingest.TxnKind.PAYMENT && it.isCredit && it.currency == "INR" && it.id !in used &&
                    it.source != SpendSource.MANUAL
            }
            .sortedBy { it.atMillis }
        if (alerts.isEmpty()) return
        val bills = ledgerDao.statements().filter { it.cardId == cardId && it.dueEpochDay != null && (it.totalDuePaise ?: 0) > 0 }
        for (s in alerts) {
            val bill = bills.filter { it.statementEpochDay <= s.epochDay }.maxByOrNull { it.statementEpochDay } ?: continue
            val due = bill.dueEpochDay!!
            val total = bill.totalDuePaise!!
            val left = total - dao.paymentsFor(cardId).filter { it.dueEpochDay == due }.sumOf { it.amountPaise }
            if (left <= 100) continue // already paid
            if (kotlin.math.abs(s.amountPaise - total) > 100 && kotlin.math.abs(s.amountPaise - left) > 100) continue
            markPaid(cardId, due, s.amountPaise, paidOnEpochDay = s.epochDay)
            prefs.autoPaidSpends = prefs.autoPaidSpends + s.id
        }
    }

    /** Re-checks the card's spends against its statements, and says so when some need a look. */
    private suspend fun checkSpends(cardId: Long) {
        val flagged = spendLog.reconcileCard(cardId)
        if (flagged > 0) dao.card(cardId)?.let { app.cardkeep.reminders.Notifications.showSpendReview(context, it, flagged) }
    }

    private suspend fun reschedule(id: Long) {
        val cw = cardWithDue(id) ?: return
        if (cw.card.archivedAt != null || !cw.card.hasDues) Reminders.cancel(context, id) else Reminders.schedule(context, cw)
    }
}
