package com.theundefined.omnis.data.repository

import com.theundefined.omnis.data.local.AccountManager
import com.theundefined.omnis.data.local.FakeSharedPreferences
import com.theundefined.omnis.data.model.Account
import com.theundefined.omnis.data.model.HoldRequestOptions
import com.theundefined.omnis.data.model.HoldableItem
import com.theundefined.omnis.data.model.Loan
import com.theundefined.omnis.data.model.PickupLocation
import com.theundefined.omnis.data.model.Tenant
import com.theundefined.omnis.guard.ActionPlan
import com.theundefined.omnis.guard.actionOutcome
import com.theundefined.omnis.guard.attemptKeys
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.logging.Handler
import java.util.logging.LogRecord
import java.util.logging.Logger
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okhttp3.mockwebserver.SocketPolicy
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/** Repozytorium na lokalnym MockWebServer — wszystkie dane są zmyślone. */
class OmnisRepositoryTest {

    private val server = MockWebServer()
    private val accountManager = AccountManager(FakeSharedPreferences())
    private val repository = OmnisRepository(accountManager)

    /** Odpowiedzi per końcówka ścieżki; każde żądanie zdejmuje kolejną, ostatnia zostaje. */
    private val responses = mutableMapOf<String, ArrayDeque<MockResponse>>()
    private val requests = CopyOnWriteArrayList<String>()

    /** Wstrzymuje pierwszą odpowiedź pod danym adresem, aż test otworzy bramkę. */
    private val gates = ConcurrentHashMap<String, CountDownLatch>()

    private lateinit var account: Account

    @Before
    fun setUp() {
        server.dispatcher =
            object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    val name = request.requestUrl!!.pathSegments.last()
                    requests += name
                    val queue = responses[name] ?: return MockResponse().setResponseCode(404)
                    val response = if (queue.size > 1) queue.removeFirst() else queue.first()
                    gates.remove(name)?.await(10, TimeUnit.SECONDS)
                    return response
                }
            }
        server.start()
        answer("search", MockResponse())
        answer("suprimaLogin", json("""{"jwtData":"\"$TOKEN\""}"""))
        account =
            Account(
                id = "acc",
                username = "czytelnik",
                password = PASSWORD,
                tenant =
                    Tenant("Testowa", server.url("/").toString().trimEnd('/'), "TEST", "TEST:VIEW"),
                timeoutSeconds = 1
            )
    }

    @After fun tearDown() = server.shutdown()

    private fun answer(name: String, vararg response: MockResponse) {
        responses[name] = ArrayDeque(response.toList())
    }

    private fun json(body: String) =
        MockResponse().setHeader("Content-Type", "application/json").setBody(body)

    private fun loans(vararg dueById: Pair<String, String>) =
        json(
            dueById.joinToString(",", """{"status":"ok","data":{"loans":{"loan":[""", "]}}}") {
                (id, due) ->
                """{"loanid":"$id","mmsid":"99$id","title":"Tytuł $id","duedate":"$due",
                "duehour":"23:59","loandate":"20260901","loanstatus":"Aktywne",
                "ilsinstitutionname":"Testowa","mainlocationname":"Filia 1",
                "itembarcode":"B$id","renew":"Y"}"""
            }
        )

    private fun hold(id: String) =
        json(
            """{"status":"ok","data":{"holds":{"hold":[{"requestid":"$id","title":"Lalka",
            "holdstatus":"W realizacji","available":"N","cancel":"Y"}]}}}"""
        )

    private fun count(name: String) = requests.count { it == name }

    // --- HTTP 200 z kopertą "status": "failed" ---

    @Test
    fun `refused loans are an error instead of an empty list`() = runBlocking {
        answer("loans", json(INVALID_PATRON))
        val error = repository.getLoansForAccount(account).exceptionOrNull()
        assertEquals("The patron ID is invalid", error?.message)
    }

    @Test
    fun `refused second page does not truncate the list`() = runBlocking {
        val first = loans("1" to "20261001").getBody()!!.readUtf8()
        val withMore = first.replace("]}}}", """],"showmore":["Y"]}}}""")
        answer("loans", json(withMore), json(INVALID_PATRON))
        assertTrue(repository.getLoansForAccount(account).isFailure)
    }

    @Test
    fun `refused holds are an error instead of an empty list`() = runBlocking {
        answer("requests", json(INVALID_PATRON))
        val error = repository.getHoldsForAccount(account).exceptionOrNull()
        assertEquals("The patron ID is invalid", error?.message)
    }

    @Test
    fun `guard does not take refused holds for no holds`() = runBlocking {
        answer("loans", loans("1" to "20261001"))
        answer("requests", json(INVALID_PATRON))
        answer("counters", json(INVALID_PATRON))
        val fetch = repository.guardCheck(account) { emptyList() }.getOrThrow()
        assertNull(fetch.holds)
        assertNull(fetch.finesAmount)
    }

    @Test
    fun `refused re-read after cancelling does not clear the holds`() = runBlocking {
        answer("cancel_requests", json("""{"status":"ok","reply-code":"0000"}"""))
        answer("requests", json(INVALID_PATRON))
        val result = repository.cancelHold(account, "R1")
        assertTrue(result.isSuccess)
        assertNull(result.getOrThrow())
    }

    @Test
    fun `cancellation without an answer is judged by the holds list`() = runBlocking {
        val lost = MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AFTER_REQUEST)
        answer("cancel_requests", lost)
        answer("requests", hold("R1"))
        assertEquals(listOf("R1"), repository.cancelHold(account, "R1").getOrThrow()?.map { it.id })

        answer("requests", MockResponse().setResponseCode(502))
        val error = repository.cancelHold(account, "R1").exceptionOrNull()
        assertTrue(error is HoldOutcomeUnknownException)
    }

    // --- Przedłużenie wysłane, ale brak ponownego odczytu ---

    @Test
    fun `lost re-read after renewals keeps the result of the run`() = runBlocking {
        answer(
            "loans",
            loans("1" to "20261001"),
            MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE)
        )
        answer("renew_loans", json("""{"status":"ok"}"""))
        val fetch = repository.guardCheck(account, withExtras = false) { it }.getOrThrow()
        assertFalse(fetch.refetched)
        assertEquals(listOf("1"), fetch.renewAttempted.map { it.id })
    }

    // --- Żądania zmieniające stan wysyłane najwyżej raz ---

    @Test
    fun `renewal is not sent again after a lost connection`() = runBlocking {
        answer("loans", loans("1" to "20261001"))
        answer(
            "renew_loans",
            MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AFTER_REQUEST),
            json("""{"status":"ok"}""")
        )
        repository.guardCheck(account, withExtras = false) { it }
        assertEquals(1, count("renew_loans"))
    }

    @Test
    fun `hold is not sent again after a lost connection`() = runBlocking {
        answer(
            "AlmaItemRequest",
            MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AFTER_REQUEST),
            json("""{"status":"ok"}""")
        )
        placeHold()
        assertEquals(1, count("AlmaItemRequest"))
    }

    private suspend fun placeHold(): Result<Unit> {
        val session = repository.openHoldSession(account).getOrThrow()
        val item = HoldableItem("991", "231", HOLD_PATH, "Na półce", null, "Filia 1", null)
        val pickup = PickupLocation("42", "LIBRARY", "Filia 1")
        return repository.placeHold(
            session,
            HoldRequestOptions(item, "hold", "BOOK", listOf(pickup)),
            pickup
        )
    }

    // --- Logi ---

    @Test
    fun `password and token never reach the log`() = runBlocking {
        answer("loans", loans("1" to "20261001"))
        val logged = CopyOnWriteArrayList<String>()
        val handler =
            object : Handler() {
                override fun publish(record: LogRecord) {
                    logged += record.message
                }

                override fun flush() = Unit

                override fun close() = Unit
            }
        val logger = Logger.getLogger("okhttp3.OkHttpClient")
        logger.addHandler(handler)
        try {
            repository.getLoansForAccount(account).getOrThrow()
        } finally {
            logger.removeHandler(handler)
        }
        assertEquals(emptyList<String>(), logged.filter { PASSWORD in it || TOKEN in it })
    }

    // --- Niepewny wynik rezerwacji ---

    private suspend fun placeHoldError(response: MockResponse): Throwable? {
        answer("AlmaItemRequest", response)
        return placeHold().exceptionOrNull()
    }

    @Test
    fun `timeout, lost connection and server error leave the hold outcome unknown`() = runBlocking {
        val responses =
            listOf(
                MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE),
                MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AFTER_REQUEST),
                MockResponse().setResponseCode(502)
            )
        responses.forEach { assertTrue(placeHoldError(it) is HoldOutcomeUnknownException) }
    }

    @Test
    fun `refused hold is a plain failure`() = runBlocking {
        val refusals = listOf(json(INVALID_PATRON), MockResponse().setResponseCode(400))
        refusals.forEach {
            val error = placeHoldError(it)
            assertTrue(error != null && error !is HoldOutcomeUnknownException)
        }
    }

    // --- Ręczne przedłużanie ---

    @Test
    fun `renewing several loans logs in once and trusts only the due date`() = runBlocking {
        answer(
            "loans",
            loans("1" to "20261001", "2" to "20261001"),
            loans("1" to "20261031", "2" to "20261001")
        )
        answer("renew_loans", json("""{"status":"ok"}"""))
        val picked = current("1" to "20261001", "2" to "20261001")
        val results = repository.renewLoans(account, picked)
        assertEquals(listOf(true, false), results.map { it.second.isSuccess })
        assertEquals(1, count("suprimaLogin"))
        assertEquals(
            listOf("20261031", "20261001"),
            accountManager.getCachedLoans(account.id).map { it.dueDate }
        )
    }

    @Test
    fun `library's reason for refusing a renewal is passed on`() = runBlocking {
        answer("loans", loans("1" to "20261001"))
        answer("renew_loans", json("""{"status":"failed","reply-text":"Limit prolongat"}"""))
        val results = repository.renewLoans(account, current("1" to "20261001"))
        assertEquals("Limit prolongat", results.single().second.exceptionOrNull()?.message)
    }

    @Test
    fun `renewal without a re-read is unconfirmed, not failed`() = runBlocking {
        answer("loans", loans("1" to "20261001"), MockResponse().setResponseCode(502))
        answer("renew_loans", json("""{"status":"ok"}"""))
        val results = repository.renewLoans(account, current("1" to "20261001"))
        assertTrue(results.single().second.exceptionOrNull() is RenewUnconfirmedException)
    }

    @Test
    fun `loan already renewed elsewhere is not renewed again`() = runBlocking {
        answer("loans", loans("1" to "20261031"))
        val results = repository.renewLoans(account, current("1" to "20261001"))
        assertTrue(results.single().second.isSuccess)
        assertEquals(0, count("renew_loans"))
    }

    @Test
    fun `rejected password is sent once for the whole group`() = runBlocking {
        answer("suprimaLogin", MockResponse().setResponseCode(401))
        val picked = current("1" to "20261001", "2" to "20261001")
        val results = repository.renewLoans(account, picked)
        assertTrue(results.all { it.second.exceptionOrNull() is LoginRejectedException })
        assertEquals(1, count("suprimaLogin"))
    }

    @Test
    fun `renewal without an answer and with the old date is unconfirmed`() = runBlocking {
        val noAnswer =
            listOf(
                MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AFTER_REQUEST),
                MockResponse().setResponseCode(503)
            )
        noAnswer.forEach {
            answer("loans", loans("1" to "20261001"))
            answer("renew_loans", it)
            val result = repository.renewLoans(account, current("1" to "20261001")).single().second
            assertTrue(result.exceptionOrNull() is RenewUnconfirmedException)
        }
    }

    @Test
    fun `only a refusal by the library uses up the attempt`() = runBlocking {
        suspend fun keysAfter(response: MockResponse): Set<String> {
            answer("loans", loans("1" to "20261001"))
            answer("renew_loans", response)
            val fetch = repository.guardCheck(account, withExtras = false) { it }.getOrThrow()
            val plan = ActionPlan(fetch.renewAttempted, emptyList(), emptyList(), emptyList())
            val outcome = actionOutcome(plan, fetch.loans, fetch.renewUnanswered)
            return attemptKeys(fetch.renewAttempted, outcome)
        }
        val key = setOf("renew|acc|1|20261001")
        assertEquals(key, keysAfter(json("""{"status":"failed","reply-text":"Limit"}""")))
        assertEquals(key, keysAfter(MockResponse().setResponseCode(400)))
        val lost = MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AFTER_REQUEST)
        assertEquals(emptySet<String>(), keysAfter(lost))
    }

    @Test
    fun `refresh started before a renewal does not bring the old date back`() = runBlocking {
        answer(
            "loans",
            loans("1" to "20261001"),
            loans("1" to "20261001"),
            loans("1" to "20261031")
        )
        answer("renew_loans", json("""{"status":"ok"}"""))
        val sync = LoansSync(repository)
        val slow = account.copy(timeoutSeconds = 30)
        val gate = CountDownLatch(1)
        gates["loans"] = gate
        val refresh = async { sync.refresh(slow) }
        while (count("loans") == 0) delay(5)
        val renewed = sync.renew(current("1" to "20261001")) { account }
        assertTrue(renewed.single().second.isSuccess)
        assertTrue(refresh.isActive)
        gate.countDown()

        assertFalse(refresh.await().getOrThrow())
        assertEquals("20261031", accountManager.getCachedLoans(account.id).single().dueDate)
    }

    @Test
    fun `second tap during a renewal sends nothing`() = runBlocking {
        answer(
            "loans",
            loans("1" to "20261001"),
            loans("1" to "20261001"),
            loans("1" to "20261031")
        )
        answer(
            "renew_loans",
            json("""{"status":"ok"}""").setHeadersDelay(200, TimeUnit.MILLISECONDS)
        )
        val sync = LoansSync(repository)
        val picked = current("1" to "20261001")
        val taps = List(2) { async { sync.renew(picked) { account } } }.awaitAll()
        assertEquals(listOf(1, 0), taps.map { it.size })
        assertEquals(1, count("renew_loans"))
        assertFalse(sync.isRenewing)
    }

    @Test
    fun `refresh without a renewal saves the list`() = runBlocking {
        answer("loans", loans("1" to "20261001"))
        assertTrue(LoansSync(repository).refresh(account).getOrThrow())
        assertEquals("20261001", accountManager.getCachedLoans(account.id).single().dueDate)
    }

    private fun current(vararg dueById: Pair<String, String>) =
        dueById.map { (id, due) ->
            Loan(
                id = id,
                mmsid = "99$id",
                title = "Tytuł $id",
                author = null,
                dueDate = due,
                dueHour = "23:59",
                loanDate = "20260901",
                status = "Aktywne",
                libraryName = "Testowa",
                locationName = "Filia 1",
                subLocationName = null,
                barcode = "B$id",
                renewable = true,
                accountId = account.id
            )
        }

    private companion object {
        const val PASSWORD = "zmyslone-haslo"
        const val TOKEN = "naglowek.tresc.podpis"
        const val HOLD_PATH = "/primaws/rest/priv/ILSServices/AlmaItemRequest?institution=TEST"

        // Kształt odpowiedzi jak w omnis-mock SPEC REQ-G3.
        const val INVALID_PATRON =
            """{"status":"failed","reply-code":"0002","reply-text":"The patron ID is invalid","data":null}"""
    }
}
