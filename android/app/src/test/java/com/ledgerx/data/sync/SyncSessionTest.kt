package com.ledgerx.data.sync

import com.ledgerx.data.PublishableKeyHeaders
import com.ledgerx.data.repository.LedgerJson
import com.ledgerx.data.repository.LedgerSnapshot
import io.github.jan.supabase.annotations.SupabaseInternal
import io.github.jan.supabase.createSupabaseClient
import io.github.jan.supabase.exceptions.HttpRequestException
import io.github.jan.supabase.gotrue.Auth
import io.github.jan.supabase.gotrue.MemoryCodeVerifierCache
import io.github.jan.supabase.gotrue.MemorySessionManager
import io.github.jan.supabase.gotrue.auth
import io.github.jan.supabase.gotrue.user.UserSession
import io.github.jan.supabase.postgrest.Postgrest
import io.github.jan.supabase.postgrest.postgrest
import io.github.jan.supabase.postgrest.rpc
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.*
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test
import java.io.IOException

@OptIn(SupabaseInternal::class)
class SyncSessionTest {
    private val owner = "11111111-1111-1111-1111-111111111111"
    private fun sessionJson(id: String = owner, token: String = "refreshed-token") = """
        {"access_token":"$token","refresh_token":"refresh-$token","expires_in":3600,"token_type":"bearer",
         "user":{"id":"$id","aud":"authenticated","role":"authenticated","app_metadata":{},"user_metadata":{}}}
    """.trimIndent()
    private fun storedSession(id: String = owner) = LedgerJson.decodeFromString<UserSession>(sessionJson(id, "stored-token"))
    private fun client(store: MemorySessionManager, engine: MockEngine) =
        createSupabaseClient("https://example.supabase.co", "sb_publishable_test") {
            httpEngine = engine
            install(Auth) {
                sessionManager = store
                codeVerifierCache = MemoryCodeVerifierCache()
                autoLoadFromStorage = false
                alwaysAutoRefresh = false
                enableLifecycleCallbacks = false
            }
            install(Postgrest)
            httpConfig { install(PublishableKeyHeaders) }
        }

    @Test fun storedSessionRecoversAndAuthenticatesCloudRequests() = runTest {
        val store = MemorySessionManager(storedSession())
        val requests = mutableListOf<String>()
        val api = client(store, MockEngine { request ->
            requests += request.url.encodedPath
            val body = when (request.url.encodedPath) {
                "/auth/v1/token" -> {
                    assertEquals("refresh_token", request.url.parameters["grant_type"])
                    sessionJson()
                }
                "/rest/v1/rpc/ledger_snapshot" -> {
                    assertEquals("Bearer refreshed-token", request.headers[HttpHeaders.Authorization])
                    "{\"transactions\":[],\"categories\":[]}"
                }
                else -> error("Unexpected request")
            }
            respond(body, HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "application/json"))
        })
        try {
            assertNull(api.auth.currentUserOrNull())
            restoreSyncSession(api.auth, owner)
            val snapshot = LedgerJson.decodeFromString<LedgerSnapshot>(api.postgrest.rpc("ledger_snapshot").data)
            assertTrue(snapshot.transactions.isEmpty())
            assertEquals(owner, api.auth.currentUserOrNull()?.id)
            assertEquals("refreshed-token", store.loadSession()?.accessToken)
            assertEquals(listOf("/auth/v1/token", "/rest/v1/rpc/ledger_snapshot"), requests)
        } finally { api.close() }
    }

    @Test fun activeSessionNeedsNoRefresh() = runTest {
        val store = MemorySessionManager()
        val api = client(store, MockEngine { error("An active session should not refresh") })
        try {
            api.auth.importSession(storedSession(), autoRefresh = false)
            restoreSyncSession(api.auth, owner)
            assertEquals(owner, api.auth.currentUserOrNull()?.id)
        } finally { api.close() }
    }

    @Test fun anotherOwnersSessionCannotBeRestoredOrUsed() = runTest {
        for (active in listOf(false, true)) {
            val other = storedSession("22222222-2222-2222-2222-222222222222")
            val api = client(MemorySessionManager(other), MockEngine { error("Another owner's token must not be sent") })
            try {
                if (active) api.auth.importSession(other, autoRefresh = false)
                try { restoreSyncSession(api.auth, owner); fail("Owner mismatch must fail") }
                catch (_: SyncSessionException) { }
            } finally { api.close() }
        }
    }

    @Test fun signOutDuringRefreshDoesNotRestoreTheSession() = runTest {
        val store = MemorySessionManager(storedSession())
        val api = client(store, MockEngine {
            store.deleteSession()
            respond(sessionJson(), HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "application/json"))
        })
        try {
            try { restoreSyncSession(api.auth, owner); fail("Sign-out must be respected") }
            catch (_: SyncSessionException) { }
            assertNull(api.auth.currentUserOrNull())
            assertNull(store.loadSession())
        } finally { api.close() }
    }

    @Test fun interruptedRefreshKeepsTheStoredSessionForRetry() = runTest {
        val stored = storedSession()
        val store = MemorySessionManager(stored)
        val secret = "Authorization: Bearer secret-token"
        val api = client(store, MockEngine { throw IOException(secret) })
        try {
            try { restoreSyncSession(api.auth, owner); fail("Network failure must retry") }
            catch (error: HttpRequestException) {
                assertTrue(isTransientSyncError(error))
                assertTrue(syncIssue(error).contains("retry when connected"))
                assertFalse(syncIssue(error).contains(secret))
            }
            assertEquals(stored, store.loadSession())
            assertNull(api.auth.currentUserOrNull())
        } finally { api.close() }
    }
}
