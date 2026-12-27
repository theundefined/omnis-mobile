package com.theundefined.omnis.data.local

import android.content.Context
import android.content.SharedPreferences
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey
import com.theundefined.omnis.data.model.Account
import com.theundefined.omnis.guard.GuardSettings
import com.theundefined.omnis.guard.GuardState
import com.theundefined.omnis.guard.WatchedTitle
import com.theundefined.omnis.guard.validated
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

/** Nazwa pliku jest też w regułach kopii zapasowej (res/xml) — zmieniać razem. */
internal const val ACCOUNTS_PREFS_NAME = "omnis_accounts"

/**
 * Zaszyfrowany zapis lokalny. Konstruktor z [SharedPreferences] jest dla testów jednostkowych (na
 * JVM nie ma Keystore); aplikacja używa wyłącznie wariantu z [Context].
 */
class AccountManager internal constructor(private val sharedPreferences: SharedPreferences) {

    constructor(context: Context) : this(encryptedPreferences(context))

    private val json = Json {
        ignoreUnknownKeys = true
        coerceInputValues = true
        encodeDefaults = true
    }

    fun getAccounts(): List<Account> {
        val jsonStr = sharedPreferences.getString("accounts", null) ?: return emptyList()
        return try {
            json.decodeFromString<List<Account>>(jsonStr)
        } catch (e: Exception) {
            emptyList()
        }
    }

    fun getCachedLoans(accountId: String): List<com.theundefined.omnis.data.model.Loan> {
        val jsonStr = sharedPreferences.getString("loans_$accountId", null) ?: return emptyList()
        return try {
            json.decodeFromString<List<com.theundefined.omnis.data.model.Loan>>(jsonStr)
        } catch (e: Exception) {
            emptyList()
        }
    }

    fun saveCachedLoans(accountId: String, loans: List<com.theundefined.omnis.data.model.Loan>) {
        val jsonStr = json.encodeToString(loans)
        sharedPreferences.edit().putString("loans_$accountId", jsonStr).apply()
    }

    fun getCachedHistory(accountId: String): com.theundefined.omnis.data.model.HistoryCacheEntry {
        val jsonStr =
            sharedPreferences.getString("history_$accountId", null)
                ?: return com.theundefined.omnis.data.model.HistoryCacheEntry()
        return try {
            json.decodeFromString<com.theundefined.omnis.data.model.HistoryCacheEntry>(jsonStr)
        } catch (e: Exception) {
            com.theundefined.omnis.data.model.HistoryCacheEntry()
        }
    }

    fun saveCachedHistory(
        accountId: String,
        entry: com.theundefined.omnis.data.model.HistoryCacheEntry
    ) {
        val jsonStr = json.encodeToString(entry)
        sharedPreferences.edit().putString("history_$accountId", jsonStr).apply()
    }

    fun clearCachedHistory(accountId: String) {
        sharedPreferences.edit().remove("history_$accountId").apply()
    }

    /**
     * Preferencje filtra filii wyszukiwania — klucz per BIBLIOTEKA (Tenant.searchKey()), nie per
     * konto: kilka kont dzielących ten sam katalog dzieli też te same preferencje. Dlatego (w
     * odróżnieniu od loans_$accountId/history_$accountId) nie jest czyszczony w removeAccount —
     * usunięcie jednego z kilku kont tej samej biblioteki nie powinno kasować preferencji filii dla
     * pozostałych.
     */
    fun getSearchBranchPrefs(
        tenantKey: String
    ): com.theundefined.omnis.data.model.SearchBranchPrefs {
        val jsonStr =
            sharedPreferences.getString("search_branches_$tenantKey", null)
                ?: return com.theundefined.omnis.data.model.SearchBranchPrefs()
        return try {
            json.decodeFromString<com.theundefined.omnis.data.model.SearchBranchPrefs>(jsonStr)
        } catch (e: Exception) {
            com.theundefined.omnis.data.model.SearchBranchPrefs()
        }
    }

    fun saveSearchBranchPrefs(
        tenantKey: String,
        prefs: com.theundefined.omnis.data.model.SearchBranchPrefs
    ) {
        val jsonStr = json.encodeToString(prefs)
        sharedPreferences.edit().putString("search_branches_$tenantKey", jsonStr).apply()
    }

    /**
     * Dane filii (adres/link do mapy) per biblioteka — klucz jak w getSearchBranchPrefs, z tego
     * samego powodu nie czyszczony przy usuwaniu konta. To publiczne dane z katalogu, nie osobowe.
     */
    fun getCachedBranchInfo(
        tenantKey: String
    ): Map<String, com.theundefined.omnis.data.model.BranchInfo> {
        val jsonStr =
            sharedPreferences.getString("branch_info_$tenantKey", null) ?: return emptyMap()
        return try {
            json.decodeFromString<Map<String, com.theundefined.omnis.data.model.BranchInfo>>(
                jsonStr
            )
        } catch (e: Exception) {
            emptyMap()
        }
    }

    fun saveCachedBranchInfo(
        tenantKey: String,
        branches: Map<String, com.theundefined.omnis.data.model.BranchInfo>
    ) {
        val jsonStr = json.encodeToString(branches)
        sharedPreferences.edit().putString("branch_info_$tenantKey", jsonStr).apply()
    }

    /**
     * Współrzędne filii, kluczowane BranchLocationRequest.key (link do Map albo zapytanie
     * geokodera) — wspólne dla wszystkich bibliotek, bo klucz już jednoznacznie wskazuje miejsce.
     */
    fun getCachedBranchCoordinates(): Map<String, com.theundefined.omnis.data.model.Coordinates> {
        val jsonStr = sharedPreferences.getString("branch_coordinates", null) ?: return emptyMap()
        return try {
            json.decodeFromString<Map<String, com.theundefined.omnis.data.model.Coordinates>>(
                jsonStr
            )
        } catch (e: Exception) {
            emptyMap()
        }
    }

    fun saveCachedBranchCoordinates(
        coordinates: Map<String, com.theundefined.omnis.data.model.Coordinates>
    ) {
        val jsonStr = json.encodeToString(coordinates)
        sharedPreferences.edit().putString("branch_coordinates", jsonStr).apply()
    }

    /**
     * Lokalna historia wyszukiwań, najnowsze pierwsze. W zaszyfrowanych prefs (a nie ViewPrefs), bo
     * zapytania mogą zdradzać zainteresowania użytkownika. Wspólna dla wszystkich kont — nie
     * czyszczona w removeAccount, tylko jawnie przez clearSearchHistory.
     */
    fun getSearchHistory(): List<com.theundefined.omnis.data.model.SearchHistoryEntry> {
        val jsonStr = sharedPreferences.getString("search_history", null) ?: return emptyList()
        return try {
            json.decodeFromString<List<com.theundefined.omnis.data.model.SearchHistoryEntry>>(
                jsonStr
            )
        } catch (e: Exception) {
            emptyList()
        }
    }

    fun saveSearchHistory(entries: List<com.theundefined.omnis.data.model.SearchHistoryEntry>) {
        val jsonStr = json.encodeToString(entries)
        sharedPreferences.edit().putString("search_history", jsonStr).apply()
    }

    fun clearSearchHistory() {
        sharedPreferences.edit().remove("search_history").apply()
    }

    /**
     * Biblioteki (Tenant.searchKey()), w których szuka ekran wyszukiwania. `null` = użytkownik
     * nigdy nie zmieniał wyboru — wtedy domyślnie biblioteki włączonych kont (OmnisViewModel).
     */
    fun getSearchTenantKeys(): Set<String>? {
        val jsonStr = sharedPreferences.getString("search_tenants", null) ?: return null
        return try {
            json.decodeFromString<Set<String>>(jsonStr)
        } catch (e: Exception) {
            null
        }
    }

    fun saveSearchTenantKeys(keys: Set<String>) {
        sharedPreferences.edit().putString("search_tenants", json.encodeToString(keys)).apply()
    }

    /**
     * Ustawienia i stan strażnika terminów (guard/). Stan osobno od kont: worker w tle nigdy nie
     * zapisuje listy kont, żeby nie nadpisać zmian zrobionych równolegle w UI.
     */
    fun getGuardSettings(): GuardSettings {
        val jsonStr = sharedPreferences.getString("guard_settings", null) ?: return GuardSettings()
        return try {
            json.decodeFromString<GuardSettings>(jsonStr).validated()
        } catch (e: Exception) {
            GuardSettings()
        }
    }

    fun saveGuardSettings(settings: GuardSettings) {
        sharedPreferences.edit().putString("guard_settings", json.encodeToString(settings)).apply()
    }

    fun getGuardState(): GuardState {
        val jsonStr = sharedPreferences.getString("guard_state", null) ?: return GuardState()
        return try {
            json.decodeFromString<GuardState>(jsonStr)
        } catch (e: Exception) {
            GuardState()
        }
    }

    /** commit(), nie apply(): worker kończy się zaraz po zapisie, a proces może zaraz zniknąć. */
    fun saveGuardState(state: GuardState) {
        sharedPreferences.edit().putString("guard_state", json.encodeToString(state)).commit()
    }

    /** Lista „Do przeczytania" (guard/WatchlistLogic). Wspólna dla kont, działa też bez żadnego. */
    fun getWatchlist(): List<WatchedTitle> {
        val jsonStr = sharedPreferences.getString("watchlist", null) ?: return emptyList()
        return try {
            json.decodeFromString<List<WatchedTitle>>(jsonStr)
        } catch (e: Exception) {
            emptyList()
        }
    }

    /**
     * Odczyt-zmiana-zapis pod blokadą wspólną dla wszystkich instancji (UI i worker mają własne
     * AccountManager): dodanie/usunięcie w aplikacji nie ginie w czasie sprawdzania w tle i
     * odwrotnie. commit(), nie apply(): worker kończy się zaraz po zapisie.
     */
    fun updateWatchlist(transform: (List<WatchedTitle>) -> List<WatchedTitle>): List<WatchedTitle> =
        synchronized(WATCHLIST_LOCK) {
            val updated = transform(getWatchlist())
            sharedPreferences.edit().putString("watchlist", json.encodeToString(updated)).commit()
            updated
        }

    /**
     * Ponowne dodanie tego samego loginu (np. po zmianie hasła — innej drogi nie ma) zastępuje
     * stare konto, ale zachowuje ustawienia użytkownika: auto-przedłużanie i numer karty. Id jest
     * nowe, więc strażnik nie uzna konta za wstrzymane; dane zapisane pod starym id usuwamy.
     */
    fun addAccount(account: Account) {
        val (replaced, others) =
            getAccounts().partition {
                it.username == account.username &&
                    it.tenant.institution == account.tenant.institution
            }
        val previous = replaced.firstOrNull()
        saveAccounts(
            others +
                account.copy(
                    autoRenew = previous?.autoRenew ?: account.autoRenew,
                    cardNumber = previous?.cardNumber ?: account.cardNumber
                )
        )
        replaced.filter { it.id != account.id }.forEach { removeCachedData(it.id) }
    }

    fun updateAccount(account: Account) {
        val accounts = getAccounts().toMutableList()
        val index = accounts.indexOfFirst { it.id == account.id }
        if (index != -1) {
            accounts[index] = account
            saveAccounts(accounts)
        }
    }

    fun removeAccount(account: Account) {
        val accounts = getAccounts().toMutableList()
        accounts.removeIf { it.id == account.id }
        saveAccounts(accounts)
        removeCachedData(account.id)
    }

    private fun removeCachedData(accountId: String) {
        sharedPreferences.edit().remove("loans_$accountId").apply()
        clearCachedHistory(accountId)
    }

    /**
     * Publiczne, żeby OmnisRepository mogło zapisać cały zastąpiony zestaw kont jednym atomowym
     * zapisem (np. applyDemoMode/exitDemoMode), zamiast wielu osobnych updateAccount().
     */
    fun saveAccounts(accounts: List<Account>) {
        val jsonStr = json.encodeToString(accounts)
        sharedPreferences.edit().putString("accounts", jsonStr).apply()
    }

    private companion object {
        val WATCHLIST_LOCK = Any()

        fun encryptedPreferences(context: Context): SharedPreferences =
            EncryptedSharedPreferences.create(
                context,
                ACCOUNTS_PREFS_NAME,
                MasterKey.Builder(context).setKeyScheme(MasterKey.KeyScheme.AES256_GCM).build(),
                EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
                EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM
            )
    }
}
