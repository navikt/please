package no.nav.please.plugins

import arrow.core.Either
import arrow.core.left
import arrow.core.raise.either
import arrow.core.right
import io.valkey.JedisPooled
import io.valkey.exceptions.JedisException
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.jsonObject
import no.nav.please.retry.Retry.Companion.withRetry
import no.nav.please.varsler.*
import org.slf4j.LoggerFactory

sealed interface TicketStoreError: GetSubscriptionError
class JedisTicketStoreError(val operationDescription: String, val jedisError: JedisException): TicketStoreError
class UknownTicketStoreError(val operationDescription: String,val error: Throwable): TicketStoreError

// Get subscription errors
sealed interface GetSubscriptionError
class SubscriptionNotFoundError(val ticket: WellFormedTicket): GetSubscriptionError
data object InvalidTicketRecord : GetSubscriptionError

fun Throwable.toTicketStoreErrorCause(operationDescription: String): TicketStoreError {
    return when (this) {
        is JedisException -> JedisTicketStoreError(operationDescription,this)
        else -> UknownTicketStoreError(operationDescription,this)
    }
}

fun String?.notNullOrSubscriptionNotFoundError(ticket: WellFormedTicket): Either<SubscriptionNotFoundError ,String> {
    return this?.right() ?: SubscriptionNotFoundError(ticket).left()
}
@Serializable
private data class EmployeeTicketRecord(
    val sub: String,
    val connectionTicket: String,
    val subscriptionKey: String,
    val events: List<EventType>
)

@Serializable
private class BrukerTicketRecord(val pid: String)

private fun AnsattSubscription.toTicketRecord(ticket: WellFormedTicket): EmployeeTicketRecord =
    EmployeeTicketRecord(sub, ticket.value, subscriptionKey, events)

private fun BrukerSubscription.toTicketRecord(): BrukerTicketRecord =
    BrukerTicketRecord(pid)

private fun String.decodeSubscription(): Either<GetSubscriptionError, Subscription> =
    Either.catch {
        val record = Json.parseToJsonElement(this).jsonObject
        if ("pid" in record) {
            BrukerSubscription(Json.decodeFromJsonElement<BrukerTicketRecord>(record).pid)
        } else {
            val employee = Json.decodeFromJsonElement<EmployeeTicketRecord>(record)
            AnsattSubscription(employee.sub, employee.subscriptionKey, employee.events)
        }
    }.mapLeft { InvalidTicketRecord }

val logger = LoggerFactory.getLogger(RedisTicketStore::class.java)
class RedisTicketStore(val jedis: JedisPooled): TicketStore {
    override suspend fun takeSubscription(ticket: WellFormedTicket): Either<GetSubscriptionError, Subscription> {
        return either {
            val subscriptionRaw = Either.catch {
                // Atomic GET and DEL, including on the Redis version used by tests.
                jedis.eval(
                    "local value = redis.call('GET', KEYS[1]); if value then redis.call('DEL', KEYS[1]); end; return value",
                    listOf(ticket.value),
                    emptyList()
                ) as String?
            }.mapLeft { it.toTicketStoreErrorCause("redeem subscription") }.bind()
            val notNullSubscription = subscriptionRaw.notNullOrSubscriptionNotFoundError(ticket).bind()
            notNullSubscription.decodeSubscription().bind()
        }
    }

    override suspend fun addSubscription(ticket: WellFormedTicket, subscription: Subscription): Either<TicketStoreError, Unit> {
        return withRetry {
                when (subscription) {
                    is BrukerSubscription -> jedis.setex(
                        ticket.value,
                        60,
                        Json.encodeToString(subscription.toTicketRecord())
                    )
                    is AnsattSubscription -> jedis.setex(
                        ticket.value,
                        3600 * 6,
                        Json.encodeToString(subscription.toTicketRecord(ticket))
                    )
                }
                Unit
            }.mapLeft { it.latestException.toTicketStoreErrorCause("add subscription") }
    }

}
