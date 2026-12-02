package dev.droidtop.browser

import android.os.Handler
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import mozilla.components.concept.fetch.Response
import org.json.JSONObject

internal interface WebDownloadSink {
    fun available(): Boolean = true
    fun offer(token: String, metadata: JSONObject, response: Response, result: (String, Boolean) -> Unit): Boolean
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
        var accepted: Boolean? = null
        var claimed = false
        @Volatile var writer: ParcelFileDescriptor? = null
        @Volatile var progressed = SystemClock.uptimeMillis()
    }

    @Synchronized
    override fun offer(token: String, metadata: JSONObject, response: Response, result: (String, Boolean) -> Unit): Boolean {
        if (closed.get() || offers.size >= 32 || offers.values.count { it.token == token } >= 16) return false
        val id = UUID.randomUUID().toString()
        val offer = Offer(token, response, result)
        offers[id] = offer
        schedule(id, offer, 60_000) {
            cancel(token, id, "Download offer expired", onlyUnclaimed = true)
        }
        return runCatching { emit(token, id, metadata.toString()); true }.getOrElse {
            retire(id, offer)
            runCatching { response.close() }
            false
        }
    }

    fun acknowledge(token: String, id: String, accepted: Boolean) {
        val offer = offers[id]?.takeIf { it.token == token } ?: return
        synchronized(offer) {
            if (offers[id] !== offer || offer.accepted != null) return
            offer.accepted = accepted
            if (!accepted) retire(id, offer)
        }
        if (!accepted) {
            runCatching { offer.response.close() }
            drained(token)
        }
        main.post { offer.result(id, accepted && offers[id] === offer) }
    }

    fun open(token: String, id: String): ParcelFileDescriptor? {
        val offer = offers[id]?.takeIf { it.token == token } ?: return null
        val pipe = synchronized(offer) {
            if (closed.get() || offers[id] !== offer || offer.accepted != true || offer.claimed) return null
            offer.claimed = true
            runCatching { ParcelFileDescriptor.createReliablePipe() }.getOrElse {
                cancel(token, id, "Download pipe could not open")
                return null
            }.also { offer.writer = it[1] }
        }
        offer.progressed = SystemClock.uptimeMillis()
        watch(token, id, offer)
        schedule(id, offer, 60 * 60_000L) { cancel(token, id, "Download exceeded time limit") }
        try { worker.execute {
            val output = ParcelFileDescriptor.AutoCloseOutputStream(pipe[1])
            try {
                offer.response.body.useStream { input ->
                    val buffer = ByteArray(32 * 1024)
                    var total = 0L
                    while (true) {
                        val count = input.read(buffer)
                        if (count < 0) break
                        if (count == 0) continue
                        total += count
                        check(total <= MAX_BYTES) { "Download exceeded size limit" }
                        output.write(buffer, 0, count)
                        offer.progressed = SystemClock.uptimeMillis()
                    }
                }
                output.close()
            } catch (failure: Exception) {
                runCatching { pipe[1].closeWithError("Browser download failed") }
            } finally {
                runCatching { output.close() }
                runCatching { offer.response.close() }
                if (retire(id, offer)) drained(token)
            }
        } } catch (rejected: java.util.concurrent.RejectedExecutionException) {
            runCatching { pipe[0].close() }
            cancel(token, id, "Download worker unavailable")
            return null
        }
        return pipe[0]
    }

    private fun watch(token: String, id: String, offer: Offer) {
        schedule(id, offer, 60_000) {
            if (SystemClock.uptimeMillis() - offer.progressed >= 60_000) cancel(token, id, "Download stalled")
            else watch(token, id, offer)
        }
    }

    private fun schedule(id: String, offer: Offer, delayMs: Long, action: () -> Unit) {
        synchronized(offer) {
            if (offers[id] === offer) {
                main.postAtTime(Runnable { action() }, offer, SystemClock.uptimeMillis() + delayMs)
            }
        }
    }

    private fun retire(id: String, offer: Offer): Boolean = synchronized(offer) {
        if (!offers.remove(id, offer)) return false
        main.removeCallbacksAndMessages(offer)
        true
    }

    fun cancel(token: String, id: String, reason: String = "Download cancelled", onlyUnclaimed: Boolean = false) {
        val offer = offers[id]?.takeIf { it.token == token } ?: return
        val shouldReport = synchronized(offer) {
            if ((onlyUnclaimed && offer.claimed) || !retire(id, offer)) return
            offer.accepted == null
        }
        runCatching { offer.writer?.closeWithError(reason) }
        runCatching { offer.response.close() }
        drained(token)
        if (shouldReport) main.post { offer.result(id, false) }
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

    companion object { const val MAX_BYTES = 64L * 1024 * 1024 * 1024 }
}
