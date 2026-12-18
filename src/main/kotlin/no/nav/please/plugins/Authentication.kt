package no.nav.please.plugins

import arrow.core.Either
import arrow.core.raise.either
import arrow.core.raise.ensure
import arrow.core.raise.ensureNotNull
import io.ktor.server.application.*
import io.ktor.server.auth.*
import no.nav.security.token.support.v3.IssuerConfig
import no.nav.security.token.support.v3.TokenSupportConfig
import no.nav.security.token.support.v3.TokenValidationContextPrincipal
import no.nav.security.token.support.v3.tokenValidationSupport

internal const val TOKENX = "BrukerTokenX"
internal const val AZURE_OR_TOKENX = "AzureOrTokenX"

private const val TOKEN_X_ISSUER = "TokenX"


fun Application.configureAuthentication() {
    val config = this.environment.config
    val tokenX = config.configList("no.nav.security.jwt.issuers")
        .single { it.property("issuer_name").getString() == TOKEN_X_ISSUER }
    val audience = tokenX.property("accepted_audience").getString()
    require(audience.isNotBlank() && audience != "null") { "TokenX audience must be configured" }

    install(Authentication) {
        tokenValidationSupport(config = config, name = AZURE_OR_TOKENX)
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

internal fun ApplicationCall.validatedBrukerPid(): Either<BrukerClaimError, String> = either {
    val assurance = getClaim("acr") as? String
    ensure(assurance in highAssuranceLevels) { BrukerClaimError.InsufficientAssurance }
    val pid = ensureNotNull(getClaim("pid") as? String) { BrukerClaimError.InvalidPid }
    ensure(pidFormat.matches(pid)) { BrukerClaimError.InvalidPid }
    pid
}