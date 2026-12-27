package com.theundefined.omnis.data.repository

import com.theundefined.omnis.data.model.Account
import com.theundefined.omnis.data.model.Loan

/**
 * Odświeżanie i ręczne przedłużanie wypożyczeń mogą trwać naraz (przedłużenie nie czeka na
 * odświeżenie, które przy wielu kontach bywa długie). Ta klasa pilnuje, żeby odświeżenie zaczęte
 * wcześniej nie zapisało listy sprzed przedłużenia i żeby drugie dotknięcie „Przedłuż" nie wysłało
 * drugiego żądania. Wołać z jednego wątku (viewModelScope = główny).
 */
class LoansSync(private val repository: OmnisRepository) {

    private val inFlight = mutableSetOf<Pair<String?, String>>()
    private val renewalsSaved = mutableMapOf<String, Int>()

    val isRenewing: Boolean
        get() = inFlight.isNotEmpty()

    /**
     * Pobiera wypożyczenia konta do cache'u. true = cache zapisany; false = w trakcie pobierania
     * przedłużenie zapisało nowszą listę, więc tę (być może sprzed niego) pomijamy.
     */
    suspend fun refresh(
        account: Account,
        onProgress: (done: Int, total: Int) -> Unit = { _, _ -> }
    ): Result<Boolean> {
        val before = renewalsSaved[account.id]
        return repository.getLoansForAccount(account).map { fetched ->
            val loans =
                repository.withCatalogDetails(
                    account,
                    fetched,
                    repository.getCachedLoans(account.id),
                    onProgress
                )
            val current = renewalsSaved[account.id] == before
            if (current) repository.saveCachedLoans(account.id, loans)
            current
        }
    }

    /**
     * Przedłuża [loans], konta po kolei ([OmnisRepository.renewLoans]). Pozycje, których
     * przedłużanie właśnie trwa, są pomijane — pusty wynik = nie było nic nowego do wysłania.
     */
    suspend fun renew(
        loans: List<Loan>,
        accountOf: (String?) -> Account?
    ): List<Pair<Loan, Result<Unit>>> {
        val claimed = loans.filter { inFlight.add(it.accountId to it.id) }
        return try {
            claimed
                .groupBy { it.accountId }
                .flatMap { (accountId, group) ->
                    val account = accountOf(accountId)
                    if (account != null) renewForAccount(account, group)
                    else
                        group.map {
                            it to Result.failure(Exception("Nieznane konto dla wypożyczenia"))
                        }
                }
        } finally {
            inFlight -= claimed.map { it.accountId to it.id }.toSet()
        }
    }

    private suspend fun renewForAccount(
        account: Account,
        loans: List<Loan>
    ): List<Pair<Loan, Result<Unit>>> {
        val before = repository.getCachedLoans(account.id)
        val results = repository.renewLoans(account, loans)
        if (repository.getCachedLoans(account.id) != before) {
            renewalsSaved[account.id] = (renewalsSaved[account.id] ?: 0) + 1
        }
        return results
    }
}
