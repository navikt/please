package no.nav.please.plugins

import arrow.core.Either
import arrow.core.raise.either
import arrow.core.raise.ensure
import arrow.core.raise.ensureNotNull
import io.ktor.server.application.*
import io.ktor.server.auth.*
import no.nav.security.token.support.core.jwt.JwtToken
import no.nav.security.token.support.v3.IssuerConfig
import no.nav.security.token.support.v3.TokenSupportConfig
import no.nav.security.token.support.v3.TokenValidationContextPrincipal
import no.nav.security.token.support.v3.tokenValidationSupport

internal const val TOKENX = "BrukerTokenX"
internal const val AZURE_AD = "AzureAD"
internal const val AZURE_OR_TOKENX = "AzureOrTokenX"
internal const val NOTIFY_SUBSCRIBERS_PERMISSION = "notify-subscribers"

private const val TOKEN_X_ISSUER = "TokenX"


fun Application.configureAuthentication() {
    val config = this.environment.config

    val azureAd = config.configList("no.nav.security.jwt.issuers")
        .single { it.property("issuer_name").getString() == AZURE_AD }
    val azureAudience = azureAd.property("accepted_audience").getString()
    require(azureAudience.isNotBlank() && azureAudience != "null") { "AzureAD audience must be configured" }

    val tokenX = config.configList("no.nav.security.jwt.issuers")
        .single { it.property("issuer_name").getString() == TOKEN_X_ISSUER }
    val audience = tokenX.property("accepted_audience").getString()
    require(audience.isNotBlank() && audience != "null") { "TokenX audience must be configured" }

    install(Authentication) {
        tokenValidationSupport(config = config, name = AZURE_OR_TOKENX)
        tokenValidationSupport(
            name = AZURE_AD,
            config = TokenSupportConfig(
                IssuerConfig(AZURE_AD, azureAd.property("discoveryurl").getString(), listOf(azureAudience))
            )
        )
        tokenValidationSupport(
            name = TOKENX,
            config = TokenSupportConfig(
                IssuerConfig(TOKEN_X_ISSUER, tokenX.property("discoveryurl").getString(), listOf(audience))
            )
        )
    }
}

private val pidFormat = Regex("[0-9]{11}")
private val highAssuranceLevels = setOf("idporten-loa-high", "Level4")

internal enum class BrukerClaimError { InvalidPid, InsufficientAssurance }

internal fun ApplicationCall.getClaim(name: String): Any? =
    principal<TokenValidationContextPrincipal>()?.context?.anyValidClaims?.get(name)

internal sealed interface AuthType {
    class Entra(val token: JwtToken) : AuthType
    class TokenX(val token: JwtToken) : AuthType
}

internal enum class AuthTypeError { UnknownAuthType }

internal fun ApplicationCall.resolveAuthType(): Either<AuthTypeError, AuthType> = either {
    val context = principal<TokenValidationContextPrincipal>()?.context
    val entraToken = context?.getJwtToken(AZURE_AD)
    val tokenXToken = context?.getJwtToken(TOKEN_X_ISSUER)
    when {
        entraToken != null && tokenXToken == null -> AuthType.Entra(entraToken)
        tokenXToken != null && entraToken == null -> AuthType.TokenX(tokenXToken)
        else -> raise(AuthTypeError.UnknownAuthType)
    }
}

internal fun AuthType.Entra.hasNotifySubscribersPermission(): Boolean {
    val claims = token.jwtTokenClaims
    return if (claims.get("idtyp") == "app") {
        (claims.get("roles") as? List<*>)?.contains(NOTIFY_SUBSCRIBERS_PERMISSION) == true
    } else {
        (claims.get("scp") as? String)?.split(' ')?.contains(NOTIFY_SUBSCRIBERS_PERMISSION) == true
    }
}

internal fun AuthType.TokenX.isTokenXClient(allowedTokenXClientId: String): Boolean =
    token.jwtTokenClaims.get("client_id") == allowedTokenXClientId

internal fun AuthType.TokenX.tokenXNorskIdent(): Either<BrukerClaimError, String> = either {
    val norskIdent = ensureNotNull(token.jwtTokenClaims.get("pid") as? String) { BrukerClaimError.InvalidPid }
    ensure(pidFormat.matches(norskIdent)) { BrukerClaimError.InvalidPid }
    norskIdent
}

internal fun ApplicationCall.validatedBrukerPid(): Either<BrukerClaimError, String> = either {
    val assurance = getClaim("acr") as? String
    ensure(assurance in highAssuranceLevels) { BrukerClaimError.InsufficientAssurance }
    val pid = ensureNotNull(getClaim("pid") as? String) { BrukerClaimError.InvalidPid }
    ensure(pidFormat.matches(pid)) { BrukerClaimError.InvalidPid }
    pid
}