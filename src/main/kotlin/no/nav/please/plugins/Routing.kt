package no.nav.please.plugins

import arrow.core.Either
import arrow.core.flatten
import arrow.core.raise.either
import arrow.core.raise.ensure
import arrow.core.raise.ensureNotNull
import io.ktor.http.*
import io.ktor.server.application.*
import io.ktor.server.auth.*
import io.ktor.server.plugins.*
import io.ktor.server.request.*
import io.ktor.server.response.*
import io.ktor.server.routing.*
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import no.nav.please.varsler.*
import no.nav.please.varsler.IncomingDialogMessageFlow.isSubscribedToRedisPubSub
import no.nav.please.varsler.logger
import java.util.*

fun Application.configureRouting(
    publishMessage: PublishMessage,
    pingRedis: PingRedis,
    ticketHandler: WsTicketHandler,
    navEmployeeIsAuthorized: NavEmployeeIsAuthorized) {
    suspend fun redisHealthStatus(): Pair<Boolean, String> {
        val pingResult = pingRedis()
        return pingResult.fold(
            { false to (it.latestException.message ?: "redis ping failed") },
            { pongResponse ->
                when (pongResponse) {
                    "PONG" -> true to "ok"
                    else -> false to "Redis returnerte $pongResponse"
                }
            }
        )
    }

    routing {
        route("/isAlive") {
            get {
                call.respond(HttpStatusCode.OK)
            }
        }
        route("/isReady") {
            get {
                val (redisPingIsOk, errorMessage) = redisHealthStatus()
                val wasSubscribedToRedisPubSub = isSubscribedToRedisPubSub()
                val ready = wasSubscribedToRedisPubSub && redisPingIsOk
                when (ready) {
                    false -> {
                        logger.warn("Failed to ping redis in isReady pingStatus=${errorMessage}, isSubscribedToRedisPubSub=${wasSubscribedToRedisPubSub}")
                        call.respond(HttpStatusCode.InternalServerError)
                    }
                    true -> call.respond(HttpStatusCode.OK)
                }
            }
        }
        authenticate(AZURE_AD) {
            post("/notify-subscribers") {
                if (!call.canNotifySubscribers()) {
                    logger.warn("Denied notify-subscribers request: requires an Entra app token with the notify-subscribers role")
                    call.respond(HttpStatusCode.Forbidden)
                    return@post
                }
                val dialogNotification = call.receive<NyDialogNotification>()
                call.respond(status = HttpStatusCode.OK, message = "")
                publishMessage(dialogNotification)
            }
        }
        authenticate(AZURE_OR_TOKENX) {
            post("/ws-auth-ticket") {
                either {
                    val subscription = call.authorizedEmployeeSubscription(navEmployeeIsAuthorized).bind()
                    ticketHandler.generateTicket(subscription).mapLeft {
                        it.log()
                        EmployeeTicketError.TicketUnavailable
                    }.bind()
                }.fold(
                    { error -> call.respond(error.status, error.message) },
                    { ticket -> call.respondText(ticket.value) }
                )
            }
        }
        authenticate(TOKENX) {
            post("/ws-auth-ticket/bruker") {
                call.response.header(HttpHeaders.CacheControl, "no-store")
                either {
                    val pid = call.validatedBrukerPid()
                        .mapLeft { BrukerTicketError.InvalidUser }.bind()
                    val ticket = ticketHandler.generateTicket(BrukerSubscription(pid))
                        .mapLeft {
                            it.log()
                            BrukerTicketError.TicketUnavailable
                        }.bind()
                    call.respondText { ticket.value }
                }
                    .mapLeft { error ->
                        when (error) {
                            BrukerTicketError.InvalidUser ->
                                call.respondTicketProblem(HttpStatusCode.Forbidden, "Required user claims are missing or invalid")
                            BrukerTicketError.TicketUnavailable -> {
                                logger.error("Could not issue citizen WebSocket ticket")
                                call.respondTicketProblem(HttpStatusCode.InternalServerError, "Could not issue ticket")
                            }
                        }
                    }
            }
        }
    }
}

private suspend fun ApplicationCall.authorizedEmployeeSubscription(
    navEmployeeIsAuthorized: NavEmployeeIsAuthorized
): Either<EmployeeTicketError, AnsattSubscription> = either {
    val subject = ensureNotNull(getClaim("sub")?.toString()) { EmployeeTicketError.InvalidAuth }
    val payload = Either.catch { receive<TicketRequest>() }.mapLeft {
        when (it) {
            is BadRequestException, is CannotTransformContentToTypeException -> EmployeeTicketError.InvalidPayload
            else -> {
                logger.warn("Could not read employee ticket request")
                EmployeeTicketError.TicketUnavailable
            }
        }
    }.bind()
    val oid = ensureNotNull(getClaim("oid")?.toString()) {
        logger.warn("Missing oid claim for employee ticket request")
        EmployeeTicketError.TicketUnavailable
    }
    val employeeId = Either.catch { UUID.fromString(oid) }.mapLeft { EmployeeTicketError.InvalidAuth }.bind()
    val isAuthorized = Either.catch { navEmployeeIsAuthorized(employeeId, payload.subscriptionKey) }
        .flatten()
        .mapLeft {
            logger.warn("Could not check employee access for ticket request")
            EmployeeTicketError.TicketUnavailable
        }.bind()
    ensure(isAuthorized) { EmployeeTicketError.AccessDenied }

    AnsattSubscription(subject, payload.subscriptionKey, payload.events ?: listOf(EventType.NY_DIALOGMELDING_FRA_BRUKER_TIL_NAV))
}

private enum class EmployeeTicketError(val status: HttpStatusCode, val message: String) {
    InvalidAuth(HttpStatusCode.BadRequest, "Invalid auth"),
    InvalidPayload(HttpStatusCode.BadRequest, "Invalid payload"),
    AccessDenied(HttpStatusCode.Forbidden, "Not authorized to send message to the external user"),
    TicketUnavailable(HttpStatusCode.InternalServerError, "Internal error")
}
private enum class BrukerTicketError {
    InvalidUser,
    TicketUnavailable
}

@Serializable
private data class TicketProblem(val title: String, val status: Int)

private suspend fun ApplicationCall.respondTicketProblem(status: HttpStatusCode, title: String) {
    respondText(
        Json.encodeToString(TicketProblem(title, status.value)),
        ContentType.parse("application/problem+json"),
        status
    )
}

@Serializable
data class NyDialogNotification(
    val subscriptionKey: String,
    val eventType: EventType
)
