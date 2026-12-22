package no.nav.fager.texas

import io.ktor.client.HttpClient
import io.ktor.client.call.body
import io.ktor.client.plugins.HttpRequestTimeoutException
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.plugins.ResponseException
import io.ktor.client.plugins.api.createClientPlugin
import io.ktor.client.plugins.timeout
import io.ktor.client.request.bearerAuth
import io.ktor.client.request.forms.submitForm
import io.ktor.http.HttpStatusCode
import io.ktor.http.parameters
import io.ktor.server.application.ApplicationCall
import io.ktor.server.application.createRouteScopedPlugin
import io.ktor.server.auth.AuthenticationFailedCause
import io.ktor.server.auth.authentication
import io.ktor.server.request.authorization
import io.ktor.server.response.respondNullable
import kotlinx.serialization.Contextual
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.KSerializer
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.Serializer
import kotlinx.serialization.Transient
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonDecoder
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import no.nav.fager.infrastruktur.Principal
import no.nav.fager.infrastruktur.coRecord
import no.nav.fager.infrastruktur.defaultHttpClient
import no.nav.fager.infrastruktur.erForbigåendeNettverksfeil
import no.nav.fager.infrastruktur.logger
import no.nav.fager.infrastruktur.rethrowIfCancellation
import no.nav.fager.infrastruktur.withTimer

/**
 * Lånt med modifikasjoner fra https://github.com/nais/wonderwalled
 */

@Serializable
enum class IdentityProvider(val alias: String) {
    MASKINPORTEN("maskinporten"),
    AZURE_AD("azuread"),
    IDPORTEN("idporten"),
    TOKEN_X("tokenx"),
}

@Serializable
sealed class TokenResponse {
    @Serializable
    data class Success(
        @SerialName("access_token")
        val accessToken: String,
        @SerialName("expires_in")
        val expiresInSeconds: Int,
    ) : TokenResponse() {
        override fun toString() = "TokenResponse.Success(accessToken: SECRET, expiresInSeconds: $expiresInSeconds)"
    }

    @Serializable
    data class Error(
        val error: TokenErrorResponse,
        @Contextual
        val status: HttpStatusCode,
    ) : TokenResponse()
}

@Serializable
data class TokenErrorResponse(
    val error: String,
    @SerialName("error_description")
    val errorDescription: String,
)

@Serializable(with = TokenIntrospectionResponseSerializer::class)
data class TokenIntrospectionResponse(
    val active: Boolean,
    val error: String?,
    @Transient val other: Map<String, Any?> = mutableMapOf(),
)

@OptIn(ExperimentalSerializationApi::class)
@Serializer(forClass = TokenIntrospectionResponse::class)
object TokenIntrospectionResponseSerializer : KSerializer<TokenIntrospectionResponse> {
    override fun deserialize(decoder: Decoder): TokenIntrospectionResponse {
        val jsonDecoder = decoder as JsonDecoder
        jsonDecoder.decodeJsonElement().jsonObject.let { json ->
            return TokenIntrospectionResponse(
                active = json["active"]?.jsonPrimitive?.boolean ?: false,
                error = json["error"]?.jsonPrimitive?.contentOrNull,
                other = json.filter { it.key != "active" && it.key != "error" }
                    .mapValues {
                        when (val value = it.value) {
                            is JsonPrimitive -> value.contentOrNull
                            is JsonArray -> value.map { el -> el.jsonPrimitive.contentOrNull }
                            // skip nested objects for now
                            //is JsonObject -> value.jsonObject.mapValues { el -> el.value.jsonPrimitive.contentOrNull }
                            else -> null
                        }
                    }
            )
        }
    }
}

data class TexasAuthConfig(
    val tokenEndpoint: String,
    val tokenExchangeEndpoint: String,
    val tokenIntrospectionEndpoint: String,
) {
    companion object {
        fun nais() = TexasAuthConfig(
            tokenEndpoint = System.getenv("NAIS_TOKEN_ENDPOINT"),
            tokenExchangeEndpoint = System.getenv("NAIS_TOKEN_EXCHANGE_ENDPOINT"),
            tokenIntrospectionEndpoint = System.getenv("NAIS_TOKEN_INTROSPECTION_ENDPOINT"),
        )
    }
}

class AuthClient(
    private val config: TexasAuthConfig,
    private val provider: IdentityProvider,
    private val timeoutMillis: Long = 1_000,
    // Texas henter JWKS synkront i introspect-kallet når nøklene er eldre enn 1 time
    // eller kid er ukjent, så introspect må tåle en rundtur mot IdP.
    private val introspectTimeoutMillis: Long = 5_000,
) {

    private val httpClient: HttpClient = defaultHttpClient(
        customizeRetry = {
            // Texas har alt retryet mot IdP når den svarer 5xx. maxRetries deles i Ktor mellom
            // 5xx- og unntaks-retry, så retryOnServerErrors(0) ville også skrudd av nettverks-retry.
            retryIf { _, _ -> false }
            retryOnExceptionIf(maxRetries = 1) { _, cause ->
                generateSequence(cause) { it.cause }.any {
                    it.erForbigåendeNettverksfeil() || it is HttpRequestTimeoutException
                }
            }
        },
    ) {
        install(HttpTimeout) {
            requestTimeoutMillis = timeoutMillis
            connectTimeoutMillis = timeoutMillis
            socketTimeoutMillis = timeoutMillis
        }
    }

    suspend fun token(target: String): TokenResponse = try {
        withTimer("texas_auth_token").coRecord {
            httpClient.submitForm(config.tokenEndpoint, parameters {
                set("target", target)
                set("identity_provider", provider.alias)
            }).body<TokenResponse.Success>()
        }
    } catch (e: ResponseException) {
        TokenResponse.Error(e.response.body<TokenErrorResponse>(), e.response.status)
    }

    suspend fun exchange(target: String, userToken: String): TokenResponse = try {
        withTimer("texas_auth_exchange").coRecord {
            httpClient.submitForm(config.tokenExchangeEndpoint, parameters {
                set("target", target)
                set("user_token", userToken)
                set("identity_provider", provider.alias)
            }).body<TokenResponse.Success>()
        }
    } catch (e: ResponseException) {
        TokenResponse.Error(e.response.body<TokenErrorResponse>(), e.response.status)
    }

    suspend fun introspect(accessToken: String) = withTimer("texas_auth_introspect").coRecord {
        httpClient.submitForm(config.tokenIntrospectionEndpoint, parameters {
            set("token", accessToken)
            set("identity_provider", provider.alias)
        }) {
            timeout {
                requestTimeoutMillis = introspectTimeoutMillis
                socketTimeoutMillis = introspectTimeoutMillis
            }
        }.body<TokenIntrospectionResponse>()
    }
}

class TexasAuthPluginConfiguration(
    var client: AuthClient? = null,
    var validate: ((TokenIntrospectionResponse) -> Principal?)? = null,
)

val TexasAuth = createRouteScopedPlugin(
    name = "TexasAuthPlugin",
    createConfiguration = ::TexasAuthPluginConfiguration,
) {
    val log = logger()
    val client = pluginConfig.client ?: throw IllegalArgumentException("TexasAuth plugin: client must be set")
    val validate = pluginConfig.validate ?: throw IllegalArgumentException("TexasAuth plugin: validate must be set")

    val challenge: suspend (ApplicationCall, AuthenticationFailedCause) -> Unit = { call, cause ->
        when (cause) {
            is AuthenticationFailedCause.Error -> log.error("unauthenticated: ${cause.message}")
            is AuthenticationFailedCause.NoCredentials -> log.error("unauthenticated: NoCredentials") // should not happen
            is AuthenticationFailedCause.InvalidCredentials -> log.info("unauthenticated: InvalidCredentials")
        }

        call.respondNullable(HttpStatusCode.Unauthorized)
    }

    pluginConfig.apply {
        onCall { call ->
            val token = call.bearerToken()
            if (token == null) {
                challenge(call, AuthenticationFailedCause.NoCredentials)
                return@onCall
            }

            val introspectResponse = try {
                client.introspect(token)
            } catch (e: Exception) {
                e.rethrowIfCancellation()

                challenge(call, AuthenticationFailedCause.Error(e.message ?: "introspect request failed"))
                return@onCall
            }

            if (!introspectResponse.active) {
                challenge(call, AuthenticationFailedCause.InvalidCredentials)
                return@onCall
            }

            val principal = validate(introspectResponse)
            if (principal == null) {
                challenge(call, AuthenticationFailedCause.InvalidCredentials)
                return@onCall
            }

            call.authentication.principal(principal)
            return@onCall
        }
    }

    log.info("TexasAuth plugin loaded.")
}

class TexasAuthClientPluginConfig(
    var authClient: AuthClient? = null,
    var fetchToken: (suspend (AuthClient) -> TokenResponse)? = null,
)

val TexasAuthClientPlugin = createClientPlugin("TexasAuthClientPlugin", ::TexasAuthClientPluginConfig) {
    val authClient = requireNotNull(pluginConfig.authClient) {
        "TexasAuthClientPlugin: property 'authClient' must be set in configuration when installing plugin"
    }
    val fetchToken = requireNotNull(pluginConfig.fetchToken) {
        "TexasAuthClientPlugin: property 'fetchToken' must be set in configuration when installing plugin"
    }

    onRequest { request, _ ->
        when (val token = fetchToken(authClient)) {
            is TokenResponse.Success -> request.bearerAuth(token.accessToken)
            is TokenResponse.Error -> throw Exception("Failed to fetch token: ${token.error}")
        }
    }
}

fun ApplicationCall.bearerToken(): String? =
    request.authorization()
        ?.takeIf { it.startsWith("Bearer ", ignoreCase = true) }
        ?.removePrefix("Bearer ")
        ?.removePrefix("bearer ")