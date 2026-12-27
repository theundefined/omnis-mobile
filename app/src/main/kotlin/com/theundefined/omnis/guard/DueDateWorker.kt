package com.theundefined.omnis.guard

import android.content.Context
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import com.theundefined.omnis.data.local.AccountManager
import com.theundefined.omnis.data.model.Account
import com.theundefined.omnis.data.model.Hold
import com.theundefined.omnis.data.model.Loan
import com.theundefined.omnis.data.model.searchKey
import com.theundefined.omnis.data.repository.LoginRejectedException
import com.theundefined.omnis.data.repository.OmnisRepository
import com.theundefined.omnis.ui.holdDeadline
import com.theundefined.omnis.ui.isHoldDeadlineUrgent
import com.theundefined.omnis.widget.updateLoansWidgets
import java.time.LocalDate
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * Codzienny przebieg strażnika terminów: dla każdego sprawdzanego konta jedna sesja
 * ([OmnisRepository.guardCheck]), zapis świeżych wypożyczeń do cache'u i zbiorcze powiadomienia.
 * Konta po kolei — bez równoległych logowań, jak przy ręcznym odświeżaniu.
 */
class DueDateWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {

    // Przebieg okresowy i "Sprawdź teraz" mogą nałożyć się w jednym procesie — bez blokady oba
    // przeczytałyby ten sam stan i przedłużyły tę samą pozycję dwa razy (zużywając prolongatę).
    override suspend fun doWork(): Result = runLock.withLock { check() }

    private suspend fun check(): Result {
        val accountManager =
            try {
                AccountManager(applicationContext)
            } catch (e: Exception) {
                // Keystore bywa chwilowo niedostępny (np. tuż po starcie urządzenia).
                return if (runAttemptCount < MAX_ATTEMPTS) Result.retry() else Result.failure()
            }
        val settings = accountManager.getGuardSettings()
        if (!settings.enabled) return Result.success()

        val repository = OmnisRepository(accountManager)
        val notifier = GuardNotifier(applicationContext).apply { ensureChannels() }
        val today = LocalDate.now()
        var state = accountManager.getGuardState()

        val accounts = guardedAccounts(accountManager.getAccounts())
        val showOwner = accounts.size > 1
        val sent = state.sent
        val newKeys = mutableSetOf<String>()
        val live = mutableMapOf<String, Set<String>>()
        val finesBaseline = state.finesBaseline.toMutableMap()
        val authFailures = state.authFailures.toMutableMap()
        val paused = state.paused.toMutableMap()

        val dueNotices = mutableListOf<DueNotice>()
        var cacheWritten = false
        val renewed = mutableListOf<GuardNotifier.Renewed>()
        val renewFailed = mutableListOf<Loan>()
        val renewUnknown = mutableListOf<Loan>()
        val renewKeys = mutableSetOf<String>()
        val readyHolds = mutableListOf<Pair<Hold, String>>()
        val finesUp = mutableListOf<Pair<Account, Double>>()
        val newlyPaused = mutableListOf<Account>()
        var networkFailures = 0
        var checked = 0

        for (account in accounts) {
            if (isPaused(state, account)) continue
            checked++
            val result =
                repository.guardCheck(account) { loans ->
                    if (account.autoRenew)
                        renewCandidates(loans, today, sent, settings.autoRenewDays)
                    else emptyList()
                }
            val fetch =
                result.getOrElse { error ->
                    if (error is LoginRejectedException) {
                        val count = (authFailures[account.id] ?: 0) + 1
                        authFailures[account.id] = count
                        if (count >= AUTH_FAILURE_LIMIT) {
                            paused[account.id] = credentialsFingerprint(account)
                            authFailures.remove(account.id)
                            newlyPaused += account
                        }
                    } else {
                        networkFailures++
                    }
                    null
                } ?: continue
            authFailures.remove(account.id)
            paused.remove(account.id)

            // Wynik auto-przedłużania: liczy się tylko przesunięty termin po ponownym pobraniu.
            // Bez niego albo bez odpowiedzi na żądanie nic nie wiemy — klucze prób nie zapisane,
            // jutro
            // spróbujemy znowu (przedłużona pozycja wypadnie wtedy z kandydatów przez nowy termin).
            val outcome =
                actionOutcome(
                    ActionPlan(fetch.renewAttempted, emptyList(), emptyList(), emptyList()),
                    if (fetch.refetched) fetch.loans else null,
                    fetch.renewUnanswered
                )
            renewKeys += attemptKeys(fetch.renewAttempted, outcome)
            renewed += outcome.renewed.map { (loan, due) -> GuardNotifier.Renewed(loan, due) }
            renewFailed += outcome.failed
            renewUnknown += outcome.unknown

            val loans =
                repository.withCachedCatalogDetails(
                    fetch.loans,
                    accountManager.getCachedLoans(account.id)
                )
            accountManager.saveCachedLoans(account.id, loans)
            cacheWritten = true
            // Wszystkie bieżące (do treści) — powiadomienie zastępuje poprzednie, więc nie może
            // gubić pozycji zgłoszonych wcześniej; wysyłamy je tylko, gdy jest coś nowego.
            dueNotices += newDueNotices(loans, today, settings.thresholdDays, emptySet())

            fetch.holds?.let { holds ->
                holds
                    .filter { it.available }
                    .forEach { hold ->
                        val urgent =
                            holdDeadline(hold)?.let { isHoldDeadlineUrgent(it, today) } == true
                        val key = GuardKeys.hold(hold, urgent)
                        readyHolds += hold to key
                    }
            }
            // Pozycje, które wciąż istnieją (do przycięcia kluczy). Gdy rezerwacji nie udało się
            // pobrać, ich dotychczasowe klucze zostają.
            val holdIds =
                fetch.holds?.map { it.id }
                    ?: sent
                        .filter { it.startsWith("hold|${account.id}|") }
                        .mapNotNull { GuardKeys.item(it) }
            live[account.id] = loans.map { it.id }.toSet() + holdIds

            fetch.finesAmount?.let { amount ->
                if (finesIncreased(finesBaseline[account.id], amount)) finesUp += account to amount
                finesBaseline[account.id] = amount
            }
        }

        // Powiadomienia; klucze zapamiętujemy tylko dla tego, co faktycznie wysłano — po
        // ponownym włączeniu powiadomień w systemie nic nie przepadnie.
        val anyNewDue = dueNotices.any { it.key !in sent }
        // Przycisk „Przedłuż" dotyczy przedłużalnych pozycji widocznych w tym powiadomieniu.
        val actionTargets =
            renewActionTargets(
                dueNotices,
                leadingLines = renewed.size + renewFailed.size + renewUnknown.size,
                maxLines = GuardNotifier.MAX_LINES,
                attempted = sent + renewKeys
            )
        if (
            (anyNewDue ||
                renewed.isNotEmpty() ||
                renewFailed.isNotEmpty() ||
                renewUnknown.isNotEmpty()) &&
                notifier.notifyLoans(
                    dueNotices,
                    renewed,
                    renewFailed,
                    showOwner,
                    today,
                    renewUnknown = renewUnknown,
                    actionTargets = actionTargets
                )
        ) {
            newKeys += dueNotices.map { it.key }
        }
        if (
            readyHolds.any { it.second !in sent } &&
                notifier.notifyHolds(readyHolds.map { it.first }, showOwner)
        ) {
            newKeys += readyHolds.map { it.second }
        }
        notifier.notifyFines(finesUp)
        notifier.notifyLoginProblems(newlyPaused)

        // Próby przedłużenia zapamiętujemy zawsze — nie ponawiamy odmowy codziennie.
        newKeys += renewKeys

        val accountIds = accounts.map { it.id }.toSet()
        state =
            GuardState(
                // Klucze usuniętych/wyłączonych kont odpadają (po ponownym włączeniu przypomnimy).
                sent =
                    pruneSent(sent + newKeys, live, today)
                        .filter { GuardKeys.account(it) in accountIds }
                        .toSet(),
                finesBaseline = finesBaseline.filterKeys { it in accountIds },
                authFailures = authFailures.filterKeys { it in accountIds },
                paused = paused.filterKeys { it in accountIds },
                lastRunAt = System.currentTimeMillis()
            )
        accountManager.saveGuardState(state)

        // Lista „Do przeczytania": anonimowo, więc działa też bez żadnego konta. Po zapisie stanu
        // kont — błąd tutaj nie może zmarnować wyniku logowań.
        var watchLibraries = 0
        var watchFailed = 0
        // Wszystkie konta padły na sieci i będzie powtórka — lista „Do przeczytania" poczeka na nią
        // (bez kont, checked == 0, sprawdzamy ją zawsze).
        val accountsFailed = checked > 0 && networkFailures == checked
        val willRetry = accountsFailed && runAttemptCount < MAX_ATTEMPTS
        if (settings.watchlistNotify && !willRetry) {
            try {
                val (libraries, failed) = checkWatchlist(repository, notifier)
                watchLibraries = libraries
                watchFailed = failed
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // Nieoczekiwany błąd listy nie psuje przebiegu; jutro spróbujemy znowu.
            }
        }

        // Widżet „Terminy zwrotu" czyta ten sam cache — odśwież raz po zapisach z całego przebiegu.
        if (cacheWritten) updateLoansWidgets(applicationContext)

        // Sieć/serwer nie odpowiedziały — spróbuj później (backoff). Konta: jak dotąd, tylko gdy
        // żadne się nie zalogowało (powtórka nie zmarnuje logowań). Lista „Do przeczytania" sama
        // wyzwala powtórkę tylko wtedy, gdy nie było kont do sprawdzenia.
        val watchlistOnlyFailed =
            checked == 0 && watchLibraries > 0 && watchFailed == watchLibraries
        if ((accountsFailed || watchlistOnlyFailed) && runAttemptCount < MAX_ATTEMPTS) {
            return Result.retry()
        }
        return Result.success()
    }

    /**
     * Sprawdza listę „Do przeczytania" (jedno zapytanie o dostępność na bibliotekę, bez logowania)
     * i powiadamia o tytułach, które pojawiły się na półce. Zwraca (biblioteki sprawdzane, z
     * błędem). Błąd biblioteki zostawia jej tytuły bez zmian. Zapis idzie przez
     * [OmnisRepository.updateWatchlist] na świeżo odczytanej liście, więc zmiany z aplikacji w
     * międzyczasie nie przepadają.
     */
    private suspend fun checkWatchlist(
        repository: OmnisRepository,
        notifier: GuardNotifier
    ): Pair<Int, Int> {
        val titles = repository.getWatchlist()
        if (titles.isEmpty()) return 0 to 0
        val fetch = repository.fetchWatchlistDeliveries(titles)
        if (fetch.deliveries.isEmpty()) return fetch.libraries to fetch.failedLibraries

        val prefs =
            titles
                .map { it.tenant.searchKey() }
                .distinct()
                .associateWith { repository.getSearchBranchPrefs(it) }
        var lines = emptyList<Pair<WatchedTitle, List<String>>>()
        val now = System.currentTimeMillis()
        repository.updateWatchlist { current ->
            val outcome = applyChecks(current, fetch.deliveries, prefs, now, notify = true)
            lines = outcome.toNotify.map { it to outcome.notifyBranches[it.id].orEmpty() }
            outcome.titles
        }
        if (lines.isNotEmpty()) {
            // Flaga „czekamy na dostępność" gaśnie tylko po wysłanym powiadomieniu — bez zgody na
            // powiadomienia ponowimy przy następnym przebiegu.
            if (notifier.notifyWatchlist(lines)) {
                val ids = lines.map { it.first.id }.toSet()
                repository.updateWatchlist { markNotified(it, ids) }
            }
        }
        return fetch.libraries to fetch.failedLibraries
    }

    companion object {
        private const val MAX_ATTEMPTS = 3
        // Wspólna z RenewActionWorker: przebieg dzienny i akcja z powiadomienia nie przedłużą tej
        // samej pozycji naraz.
        internal val runLock = Mutex()
    }
}
