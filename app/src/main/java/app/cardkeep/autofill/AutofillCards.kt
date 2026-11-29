package app.cardkeep.autofill

import android.content.Context
import app.cardkeep.CardsApp
import app.cardkeep.data.Card

/** The cards autofill can offer: active ones with a stored number, recently filled first, then pinned, then by name. */
object AutofillCards {
    suspend fun list(context: Context): List<Card> {
        val app = CardsApp.from(context)
        val db = app.db
        val withSecrets = db.backup().secrets().filter { it.numberEnc != null }.map { it.cardId }.toSet()
        val recent = app.prefs.autofillRecent
        val rank = { c: Card -> recent.indexOf(c.id).let { if (it < 0) Int.MAX_VALUE else it } }
        return db.dao().cards().filter { it.archivedAt == null && it.id in withSecrets }
            .sortedWith(compareBy<Card> { rank(it) }.thenByDescending { it.pinned }.thenBy { it.nickname.lowercase() })
    }

    fun markUsed(context: Context, cardId: Long) {
        val prefs = CardsApp.from(context).prefs
        prefs.autofillRecent = (listOf(cardId) + prefs.autofillRecent.filter { it != cardId }).take(MAX_RECENT)
    }

    private const val MAX_RECENT = 10
}
