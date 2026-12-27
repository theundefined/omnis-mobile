package com.theundefined.omnis.data.local

import com.theundefined.omnis.data.model.Account
import com.theundefined.omnis.data.model.HistoryCacheEntry
import com.theundefined.omnis.data.model.MOCK_TENANT
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AccountManagerTest {

    private val prefs = FakeSharedPreferences()
    private val manager = AccountManager(prefs)

    private fun account(id: String, password: String, username: String = "czytelnik") =
        Account(id = id, username = username, password = password, tenant = MOCK_TENANT)

    @Test
    fun `adding the same login again keeps auto-renew and card number`() {
        manager.addAccount(account("old", "haslo1").copy(autoRenew = true, cardNumber = "K-123"))

        manager.addAccount(account("new", "haslo2"))

        val saved = manager.getAccounts().single()
        assertEquals("haslo2", saved.password)
        assertTrue(saved.autoRenew)
        assertEquals("K-123", saved.cardNumber)
    }

    @Test
    fun `replaced account leaves no loans or history behind`() {
        manager.addAccount(account("old", "haslo1"))
        manager.saveCachedLoans("old", emptyList())
        manager.saveCachedHistory("old", HistoryCacheEntry())

        manager.addAccount(account("new", "haslo2"))

        assertFalse(prefs.contains("loans_old"))
        assertFalse(prefs.contains("history_old"))
    }

    @Test
    fun `another login starts with default settings`() {
        manager.addAccount(account("a", "x").copy(autoRenew = true, cardNumber = "K-123"))

        manager.addAccount(account("b", "y", username = "inny"))

        val other = manager.getAccounts().single { it.id == "b" }
        assertFalse(other.autoRenew)
        assertEquals(null, other.cardNumber)
    }
}
