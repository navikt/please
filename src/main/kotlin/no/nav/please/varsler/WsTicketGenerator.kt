package no.nav.please.varsler

import arrow.core.Either
import arrow.core.raise.either
import io.valkey.exceptions.JedisException
import kotlinx.serialization.Serializable
import no.nav.please.errorUtil.LoggableError
import no.nav.please.plugins.*
import java.util.*

@Serializable
data class TicketRequest(
    val subscriptionKey: String,
    val events: List<EventType>? = EventType.entries
)

sealed class ConnectionTicket {
    companion object {
        fun of(value: String): Either<InvalidTicket, WellFormedTicket> {
            return Either.catch { WellFormedTicket(UUID.fromString(value).toString()) }
                .mapLeft { InvalidTicket }
        }
    }
}
class WellFormedTicket(val value: String): ConnectionTicket()
class ValidatedTicket(val value: String, val subscription: Subscription): ConnectionTicket()
data object InvalidTicket: ConnectionTicket()

interface TicketStore {
    suspend fun takeSubscription(ticket: WellFormedTicket): Either<GetSubscriptionError, Subscription>
    suspend fun addSubscription(token: WellFormedTicket, ticket: Subscription): Either<TicketStoreError, Unit>
}

sealed interface ConsumeTicketError
data object InvalidStoredSubscription : ConsumeTicketError
class TicketHandlerSubscriptionNotFoundError(val ticket: WellFormedTicket) : ConsumeTicketError
class TicketHandlerRedisError(val operationDescription: String, val jedisError: JedisException) : ConsumeTicketError, GenerateTicketError {
    override fun log() {
        logger.error("Failed to generateTicket ($operationDescription) because of redis error", jedisError)
    }
}

class TicketHandlerUnknownError(val operationDescription: String, val error: Throwable) : ConsumeTicketError, GenerateTicketError {
    override fun log() {
        logger.error("Failed to generateTicket ($operationDescription) because of unknown error", error)
    }
}

fun GetSubscriptionError.toConsumeTicketError(): ConsumeTicketError {
    return when (this) {
        is SubscriptionNotFoundError -> TicketHandlerSubscriptionNotFoundError(this.ticket)
        is JedisTicketStoreError -> TicketHandlerRedisError(this.operationDescription, this.jedisError)
        is UknownTicketStoreError -> TicketHandlerUnknownError(this.operationDescription, this.error)
        InvalidTicketRecord -> InvalidStoredSubscription
    }
}

sealed interface GenerateTicketError: LoggableError
fun TicketStoreError.toGenerateTicketError(): GenerateTicketError {
    return when (this) {
        is JedisTicketStoreError -> TicketHandlerRedisError(this.operationDescription, this.jedisError)
        is UknownTicketStoreError -> TicketHandlerUnknownError(this.operationDescription, this.error)
    }
}

class WsTicketHandler(private val ticketStore: TicketStore) {
    // TODO: Only allow 1 ticket per sub
    suspend fun consumeTicket(ticket: WellFormedTicket): Either<ConsumeTicketError, ValidatedTicket> {
        return either {
            val subscription = ticketStore.takeSubscription(ticket).bind()
            ValidatedTicket(ticket.value, subscription)
        }.mapLeft { it.toConsumeTicketError() }
    }
    suspend fun generateTicket(subscription: Subscription): Either<GenerateTicketError, WellFormedTicket> {
        return either {
            val ticket = WellFormedTicket(UUID.randomUUID().toString())
            ticketStore.addSubscription(ticket, subscription).bind()
            ticket
        }.mapLeft { it.toGenerateTicketError() }
    }
}