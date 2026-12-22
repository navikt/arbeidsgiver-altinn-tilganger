package no.nav.fager

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.MockEngineConfig
import io.ktor.client.engine.mock.respond
import io.ktor.client.request.get
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import io.ktor.server.response.respondText
import no.nav.fager.fakes.fake
import no.nav.fager.fakes.testWithFakeApi
import no.nav.fager.texas.AuthClient
import no.nav.fager.texas.IdentityProvider
import no.nav.fager.texas.TexasAuthClientPlugin
import no.nav.fager.texas.TexasAuthConfig
import no.nav.fager.texas.TokenResponse
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds

class TexasTest {

    @Test
    fun `plugin legger på token`() = testWithFakeApi { fakeTexas ->
        val token = AtomicReference("")
        fakeTexas.stubs[HttpMethod.Post to "/token"] = {
            call.respondText(
                //language=json
                """
                {
                  "access_token": "${token.get()}",
                  "expires_in": 3600
                }
                """.trimIndent(),
                ContentType.Application.Json
            )
        }

        val texasAuthConfig = TexasAuthConfig.fake(fakeTexas)

        val fakeProtectedAPiEndpoint = MockEngine(MockEngineConfig().apply {
            addHandler {
                respond(
                    content = """{"bla":"bla", "bla": 43}""",
                    status = HttpStatusCode.OK,
                    headers = headersOf(HttpHeaders.ContentType, "application/json")
                )
            }
        })

        val httpClient = HttpClient(fakeProtectedAPiEndpoint) {
            install(TexasAuthClientPlugin) {
                authClient = AuthClient(texasAuthConfig, IdentityProvider.MASKINPORTEN)
                fetchToken = { it.token("1234") }
            }
        }

        token.set("first_token")
        httpClient.get("/some/protected/endpoint")
        assertNotNull(fakeProtectedAPiEndpoint.requestHistory.lastOrNull()).apply {
            assertEquals("Bearer first_token", headers["authorization"])
        }

        token.set("second_token")
        httpClient.get("/some/protected/endpoint")
        assertNotNull(fakeProtectedAPiEndpoint.requestHistory.lastOrNull()).apply {
            assertEquals("Bearer second_token", headers["authorization"])
        }
    }

    @Test
    fun `AuthClient retryer ikke ved 500 fra texas`() = testWithFakeApi { fakeTexas ->
        val calls = java.util.concurrent.atomic.AtomicInteger(0)
        fakeTexas.stubs[HttpMethod.Post to "/token"] = {
            calls.incrementAndGet()
            call.respondText(
                //language=json
                """{"error": "server_error", "error_description": "maskinporten timeout"}""",
                ContentType.Application.Json,
                HttpStatusCode.InternalServerError,
            )
        }

        val texasAuthConfig = TexasAuthConfig.fake(fakeTexas)
        val authClient = AuthClient(texasAuthConfig, IdentityProvider.MASKINPORTEN)

        val response = authClient.token("1234")

        assertEquals(1, calls.get(), "texas 5xx skal ikke retryes av AuthClient")
        assertNotNull(response as? TokenResponse.Error).apply {
            assertEquals(HttpStatusCode.InternalServerError, status)
        }
    }

    @Test
    fun `AuthClient retryer én gang ved timeout mot texas`() = testWithFakeApi { fakeTexas ->
        val calls = java.util.concurrent.atomic.AtomicInteger(0)
        val timeoutMs = 200L
        fakeTexas.stubs[HttpMethod.Post to "/token"] = {
            if (calls.incrementAndGet() == 1) kotlinx.coroutines.delay((timeoutMs * 5).milliseconds)
            call.respondText(
                //language=json
                """{"access_token": "sent", "expires_in": 3600}""",
                ContentType.Application.Json,
            )
        }

        val texasAuthConfig = TexasAuthConfig.fake(fakeTexas)
        val authClient = AuthClient(texasAuthConfig, IdentityProvider.MASKINPORTEN, timeoutMs)

        val response = authClient.token("1234")

        assertEquals(2, calls.get(), "timeout mot texas skal gi 1 forsøk + 1 retry")
        assertTrue(response is TokenResponse.Success, "forventet token etter retry, fikk $response")
    }

    @Test
    fun `AuthClient har request-timeout mot texas`() = testWithFakeApi { fakeTexas ->
        // Høy nok timeout til at connect mot localhost rekker å gå gjennom, også i CI.
        val timeoutMs = 200L
        fakeTexas.stubs[HttpMethod.Post to "/token"] = {
            kotlinx.coroutines.delay((timeoutMs * 5).milliseconds)
            call.respondText(
                //language=json
                """{"access_token": "sent", "expires_in": 3600}""",
                ContentType.Application.Json,
            )
        }

        val texasAuthConfig = TexasAuthConfig.fake(fakeTexas)
        val authClient = AuthClient(texasAuthConfig, IdentityProvider.MASKINPORTEN, timeoutMs)

        // request-, connect- og socket-timeout er like, så hvilken som slår til først varierer
        val e = assertFails { authClient.token("1234") }
        assertTrue(
            e is io.ktor.client.plugins.HttpRequestTimeoutException
                    || e is java.net.SocketTimeoutException
                    || e is io.ktor.client.network.sockets.ConnectTimeoutException,
            "forventet timeout, fikk $e",
        )
    }

    @Test
    fun `introspect tåler lengre svartid enn token-kall`() = testWithFakeApi { fakeTexas ->
        val calls = java.util.concurrent.atomic.AtomicInteger(0)
        val timeoutMs = 200L
        fakeTexas.stubs[HttpMethod.Post to "/introspect"] = {
            calls.incrementAndGet()
            // Simulerer at texas henter JWKS fra IdP før den svarer
            kotlinx.coroutines.delay((timeoutMs * 3).milliseconds)
            call.respondText(
                //language=json
                """{"active": true}""",
                ContentType.Application.Json,
            )
        }

        val texasAuthConfig = TexasAuthConfig.fake(fakeTexas)
        val authClient = AuthClient(
            texasAuthConfig,
            IdentityProvider.TOKEN_X,
            timeoutMillis = timeoutMs,
            introspectTimeoutMillis = timeoutMs * 10,
        )

        val response = authClient.introspect("token")

        assertTrue(response.active)
        assertEquals(1, calls.get(), "introspect skal ikke ha timet ut og retryet")
    }

    @Test
    fun `introspect har egen timeout mot texas`() = testWithFakeApi { fakeTexas ->
        val timeoutMs = 200L
        fakeTexas.stubs[HttpMethod.Post to "/introspect"] = {
            kotlinx.coroutines.delay((timeoutMs * 5).milliseconds)
            call.respondText(
                //language=json
                """{"active": true}""",
                ContentType.Application.Json,
            )
        }

        val texasAuthConfig = TexasAuthConfig.fake(fakeTexas)
        val authClient = AuthClient(
            texasAuthConfig,
            IdentityProvider.TOKEN_X,
            timeoutMillis = timeoutMs * 10,
            introspectTimeoutMillis = timeoutMs,
        )

        val e = assertFails { authClient.introspect("token") }
        assertTrue(
            e is io.ktor.client.plugins.HttpRequestTimeoutException
                    || e is java.net.SocketTimeoutException,
            "forventet timeout, fikk $e",
        )
    }

    @Test
    fun `printing av accesstoken lekker ikke secret`() {
        val secret = "12355jkasdklajsflajflj"
        val tokenEndpointResponse = TokenResponse.Success(accessToken = secret, expiresInSeconds = 33)
        assertFalse(tokenEndpointResponse.toString().contains(secret))
    }
}