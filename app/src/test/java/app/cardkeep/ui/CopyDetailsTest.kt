package app.cardkeep.ui

import app.cardkeep.security.SecretDraft
import org.junit.Assert.assertEquals
import org.junit.Test

class CopyDetailsTest {
    @Test fun numberExpiryCvvOnePerLine() {
        val d = SecretDraft(number = "4111 1111 1111 1111", expiry = "12/28", cvv = "123", holder = "RAHUL")
        assertEquals("4111111111111111\n12/28\n123", fullDetailsText(d))
    }

    @Test fun missingFieldsAreLeftOut() {
        assertEquals("4111111111111111\n123", fullDetailsText(SecretDraft(number = "4111111111111111", cvv = " 123 ")))
    }

    @Test fun nothingSavedGivesEmptyText() {
        assertEquals("", fullDetailsText(SecretDraft(holder = "RAHUL")))
    }
}
