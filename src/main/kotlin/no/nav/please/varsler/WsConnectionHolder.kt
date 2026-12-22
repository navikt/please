package no.nav.please.varsler

import io.ktor.server.websocket.*
import io.ktor.websocket.*
import no.nav.please.plugins.Metrics
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

typealias SubscriptionKey = String

sealed interface Subscription {
    val subscriptionKey: SubscriptionKey
    val events: List<EventType>
}

data class AnsattSubscription(
    val sub: String,
    override val subscriptionKey: SubscriptionKey,
    override val events: List<EventType>
) : Subscription

data class BrukerSubscription(val pid: String) : Subscription {
    override val subscriptionKey: SubscriptionKey get() = pid
    override val events: List<EventType> get() = listOf(EventType.NY_DIALOGMELDING_FRA_NAV_TIL_BRUKER)

    override fun toString(): String = "BrukerSubscription"
}

data class WsListener(
    val wsSession: DefaultWebSocketServerSession,
    val subscription: Subscription
)

object WsConnectionHolder {
    val dialogListeners = ConcurrentHashMap<SubscriptionKey, List<WsListener>>()
    val numConnectionMetric: AtomicInteger = Metrics.registry.gauge(
        "active_websocket_connections",
        AtomicInteger(0)
    )!!

    fun addListener(wsListener: WsListener) {
        dialogListeners.compute(wsListener.subscription.subscriptionKey) { _, listeners ->
            numConnectionMetric.incrementAndGet()
            listeners.orEmpty() + wsListener
        }
        logger.info("Adding new listener - key:${wsListener.subscription.subscriptionKey} - events:${wsListener.subscription.events}")
    }
    suspend fun removeListener(wsListener: WsListener) {
        dialogListeners.computeIfPresent(wsListener.subscription.subscriptionKey) { _, listeners ->
            val remaining = listeners.filterNot { it === wsListener }
            if (remaining.size != listeners.size) numConnectionMetric.decrementAndGet()
            remaining.ifEmpty { null }
        }
        wsListener.wsSession.close(CloseReason(CloseReason.Codes.GOING_AWAY,"unsubscribing"))
    }
}
