package dev.droidtop.browser

import android.os.Handler
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import dev.droidtop.shared.net.BoundedStreamCopy
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.CancellationException
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import mozilla.components.concept.fetch.Response
import org.json.JSONObject

internal const val DOWNLOAD_RESERVATION_CAPABILITY = "web.download.reserve.v1"

internal interface WebDownloadSink {
    fun available(): Boolean = true
    fun offer(token: String, metadata: JSONObject, response: Response, result: (String, Boolean) -> Unit): Boolean
    fun pending(token: String, offerId: String): Boolean
    fun discard(token: String, offerId: String)
    fun cancelOffers(token: String)
    fun afterTransfers(token: String, cleanup: () -> Unit)
}

/** One-use, bounded body handoffs. Bodies never become paths, JSON, or replayed GET requests. */
internal class RemoteWebDownloads(private val emit: (String, String, String) -> Unit, private val idle: () -> Unit) : WebDownloadSink {
    private val main = Handler(Looper.getMainLooper())
    private val worker = ThreadPoolExecutor(4, 4, 0L, TimeUnit.MILLISECONDS, ArrayBlockingQueue(32))
    private val offers = ConcurrentHashMap<String, Offer>()
    private val closed = AtomicBoolean()
    private val cleanups = mutableMapOf<String, MutableList<() -> Unit>>()

    override fun available(): Boolean = !closed.get()

    private class Offer(val token: String, val response: Response, val result: (String, Boolean) -> Unit) {
        val accepted = AtomicReference<Boolean?>()
        val claimed = AtomicBoolean()
        val originalDeadline = SystemClock.elapsedRealtime() + MAX_RESERVATION_MS
        @Volatile var expiresAt = originalDeadline - MAX_RESERVATION_MS + OFFER_LIFETIME_MS
        @Volatile var writer: ParcelFileDescriptor? = null
        @Volatile var progressed = SystemClock.uptimeMillis()
    }

    @Synchronized
    override fun offer(token: String, metadata: JSONObject, response: Response, result: (String, Boolean) -> Unit): Boolean {
        if (closed.get() || offers.size >= 32 || offers.values.count { it.token == token } >= 16) return false
        val id = UUID.randomUUID().toString()
        val offer = Offer(token, response, result)
        offers[id] = offer
        postOfferTimeout(id, offer, OFFER_LIFETIME_MS) { expireUnclaimed(id, offer) }
        return runCatching { emit(token, id, metadata.toString()); true }.getOrElse {
            if (removeOffer(id, offer)) {
                runCatching { response.close() }
                drained(token)
            }
            false
        }
    }

    fun acknowledge(token: String, id: String, accepted: Boolean) {
        val offer = offers[id]?.takeIf { it.token == token } ?: return
        val acknowledged = synchronized(offer) {
            val current = accepted && !offer.claimed.get() && SystemClock.elapsedRealtime() < offer.expiresAt
            if (offers[id] !== offer || !offer.accepted.compareAndSet(null, current)) return
            if (!current) removeOffer(id, offer)
            main.post { offer.result(id, current) }
            current
        }
        if (!acknowledged) {
            runCatching { offer.response.close() }
            drained(token)
        }
    }

    fun reserve(token: String, id: String): Long {
        val offer = offers[id]?.takeIf { it.token == token } ?: return 0
        synchronized(offer) {
            val now = SystemClock.elapsedRealtime()
            if (closed.get() || offers[id] !== offer || offer.accepted.get() != true ||
                offer.claimed.get() || now >= offer.expiresAt
            ) return 0
            offer.expiresAt = maxOf(offer.expiresAt, minOf(now + RESERVATION_MS, offer.originalDeadline))
            return offer.expiresAt - now
        }
    }

    private fun expireUnclaimed(id: String, offer: Offer) {
        val remaining = synchronized(offer) {
            if (offers[id] !== offer || offer.claimed.get()) return
            (offer.expiresAt - SystemClock.elapsedRealtime()).also {
                if (it <= 0 && !offer.claimed.compareAndSet(false, true)) return
            }
        }
        if (remaining <= 0) {
            cancel(offer.token, id, "Download offer expired")
        } else {
            postOfferTimeout(id, offer, remaining) { expireUnclaimed(id, offer) }
        }
    }

    fun open(token: String, id: String): ParcelFileDescriptor? {
        val offer = offers[id]?.takeIf { it.token == token && it.accepted.get() == true } ?: return null
        val expired = synchronized(offer) {
            if (closed.get() || offers[id] !== offer || !offer.claimed.compareAndSet(false, true)) return null
            SystemClock.elapsedRealtime() >= offer.expiresAt
        }
        if (expired) {
            cancel(token, id, "Download offer expired")
            return null
        }
        val pipe = runCatching { ParcelFileDescriptor.createReliablePipe() }.getOrElse {
            cancel(token, id, "Download pipe could not open")
            return null
        }
        offer.writer = pipe[1]
        if (offers[id] !== offer) {
            runCatching { pipe[0].close() }
            runCatching { pipe[1].close() }
            return null
        }
        offer.progressed = SystemClock.uptimeMillis()
        watch(token, id, offer)
        postOfferTimeout(id, offer, 60 * 60_000L) { cancel(token, id, "Download exceeded time limit") }
        try { worker.execute {
            val output = ParcelFileDescriptor.AutoCloseOutputStream(pipe[1])
            try {
                if (offers[id] !== offer) return@execute
                offer.response.body.useStream { input ->
                    fun ensureOffered() {
                        if (offers[id] !== offer) throw CancellationException("Download offer was revoked")
                    }
                    BoundedStreamCopy.copy(
                        input,
                        output,
                        MAX_BYTES,
                        beforeRead = ::ensureOffered,
                        beforeWrite = { ensureOffered() },
                        progress = { offer.progressed = SystemClock.uptimeMillis() },
                    )
                }
                output.close()
            } catch (failure: Exception) {
                runCatching { pipe[1].closeWithError("Browser download failed") }
            } finally {
                runCatching { output.close() }
                runCatching { offer.response.close() }
                // Cancellation also drains. Only the path that removed the
                // offer may notify the token's cleanup callbacks.
                if (removeOffer(id, offer)) drained(token)
            }
        } } catch (rejected: java.util.concurrent.RejectedExecutionException) {
            cancel(token, id, "Download worker unavailable")
            runCatching { pipe[0].close() }
            return null
        }
        return pipe[0]
    }

    private fun postOfferTimeout(id: String, offer: Offer, delay: Long, action: () -> Unit) {
        main.postAtTime({ if (offers[id] === offer) action() }, offer, SystemClock.uptimeMillis() + delay)
        // Removal may have raced with the post.
        if (offers[id] !== offer) main.removeCallbacksAndMessages(offer)
    }

    private fun removeOffer(id: String, offer: Offer): Boolean {
        if (!offers.remove(id, offer)) return false
        main.removeCallbacksAndMessages(offer)
        return true
    }

    private fun watch(token: String, id: String, offer: Offer) {
        val remaining = offer.progressed + STALL_TIMEOUT_MS - SystemClock.uptimeMillis()
        if (remaining <= 0) {
            cancel(token, id, "Download stalled")
        } else {
            postOfferTimeout(id, offer, remaining) { watch(token, id, offer) }
        }
    }

    fun cancel(token: String, id: String, reason: String = "Download cancelled") {
        val offer = offers[id]?.takeIf { it.token == token } ?: return
        synchronized(offer) {
            if (!removeOffer(id, offer)) return
            if (offer.accepted.compareAndSet(null, false)) main.post { offer.result(id, false) }
        }
        runCatching { offer.writer?.closeWithError(reason) }
        runCatching { offer.response.close() }
        drained(token)
    }

    override fun pending(token: String, offerId: String): Boolean {
        val offer = offers[offerId] ?: return false
        return offer.token == token && offer.accepted.get() == true && !offer.claimed.get() &&
            SystemClock.elapsedRealtime() < offer.expiresAt
    }

    override fun discard(token: String, offerId: String) = cancel(token, offerId)

    override fun cancelOffers(token: String) {
        offers.entries.toList().filter { it.value.token == token }.forEach { (id, _) -> cancel(token, id) }
    }

    @Synchronized
    override fun afterTransfers(token: String, cleanup: () -> Unit) {
        if (offers.values.none { it.token == token }) main.post { cleanup() }
        else cleanups.getOrPut(token) { mutableListOf() }.add(cleanup)
    }

    private fun drained(token: String) {
        main.post {
            val callbacks = synchronized(this) {
                if (offers.values.any { it.token == token }) null else cleanups.remove(token)
            }
            callbacks?.forEach { it() }
            if (offers.isEmpty()) idle()
        }
    }

    fun isEmpty(): Boolean = offers.isEmpty()

    @Synchronized
    fun close() {
        closed.set(true)
        offers.entries.toList().forEach { (id, offer) -> cancel(offer.token, id) }
        worker.shutdownNow()
    }

    companion object {
        private const val OFFER_LIFETIME_MS = 60_000L
        private const val RESERVATION_MS = 10 * 60_000L
        private const val MAX_RESERVATION_MS = 60 * 60_000L
        private const val STALL_TIMEOUT_MS = 60_000L
        const val MAX_BYTES = 64L * 1024 * 1024 * 1024
    }
}
