package no.nav.please.plugins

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
internal fun ApplicationCall.validatedBrukerPid(): String? {
    val claims = principal<TokenValidationContextPrincipal>()?.context?.anyValidClaims ?: return null
    val assurance = claims.get("acr") as? String ?: return null
    if (assurance !in highAssuranceLevels) return null
    return (claims.get("pid") as? String)?.takeIf(pidFormat::matches)
}