package dev.droidtop.browser

import android.content.Context
import android.os.Binder
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.os.RemoteException
import dev.droidtop.pluginhost.IWebDownloadHost
import dev.droidtop.pluginhost.IWebDownloadProvider
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import mozilla.components.concept.fetch.Response
import org.json.JSONObject

/** API26 body-only transport. Deliberately no dependency on the embedded-view interfaces or view parcelables. */
internal class WebDownloadEndpoint(
    private val context: Context,
    private val pluginId: String,
    private val host: IWebDownloadHost,
    private val disposed: (WebDownloadEndpoint) -> Unit,
) : IWebDownloadProvider.Stub() {
    private val main = Handler(Looper.getMainLooper())
    private val disconnected = AtomicBoolean()
    private val downloads = RemoteWebDownloads(
        emit = { token, id, metadata -> host.download(token, id, metadata) },
        idle = {}, // The verified runtime owns this reusable endpoint, including between OPEN activities.
    )
    private val death = IBinder.DeathRecipient { disconnect() }

    fun connect() {
        host.asBinder().linkToDeath(death, 0)
        val previous = current.put(pluginId, this)
        try {
            host.connected(this, arrayOf(RELAY, DOWNLOAD_RESERVATION_CAPABILITY))
            if (disconnected.get()) throw RemoteException("Browser download relay disconnected during registration")
        } catch (failure: Exception) {
            current.compute(pluginId) { _, endpoint ->
                if (endpoint != null && endpoint !== this) endpoint else previous?.takeUnless { it.disconnected.get() }
            }
            throw failure
        }
    }

    private fun caller(): Boolean = !disconnected.get() && DroidtopLink.hasPlugin(pluginId) &&
        DroidtopLink.isDroidtop(context, Binder.getCallingUid())

    override fun download(token: String?, offerId: String?): ParcelFileDescriptor? =
        if (caller() && token != null && offerId != null) downloads.open(token, offerId) else null

    override fun reserveDownload(token: String?, offerId: String?): Long =
        if (caller() && token != null && offerId != null) downloads.reserve(token, offerId) else 0L

    override fun cancelDownload(token: String?, offerId: String?) {
        if (caller() && token != null && offerId != null) downloads.cancel(token, offerId)
    }

    override fun offerResult(token: String?, offerId: String?, accepted: Boolean) {
        if (caller() && token != null && offerId != null) downloads.acknowledge(token, offerId, accepted)
    }

    fun disconnect() {
        if (!disconnected.compareAndSet(false, true)) return
        current.remove(pluginId, this)
        main.post { downloads.close() }
        runCatching { host.asBinder().unlinkToDeath(death, 0) }
        disposed(this)
    }

    companion object {
        const val RELAY = "web.download.body.v1"
        private val current = ConcurrentHashMap<String, WebDownloadEndpoint>()

        /** Resolve after the activity's broker handshake; retain the endpoint that owns any accepted leases. */
        fun activitySink(): WebDownloadSink = object : WebDownloadSink {
            private var selected: WebDownloadEndpoint? = null
            private fun endpoint(): WebDownloadEndpoint? = selected ?: DroidtopLink.loadedPluginId()?.let { id ->
                current[id]
            }
            override fun available(): Boolean = endpoint()?.let { target ->
                !target.disconnected.get() && target.downloads.available()
            } == true

            override fun offer(token: String, metadata: JSONObject, response: Response, result: (String, Boolean) -> Unit): Boolean {
                val target = endpoint()?.takeUnless { it.disconnected.get() } ?: return false
                return target.downloads.offer(token, metadata, response, result).also { offered ->
                    if (offered) selected = target
                }
            }
            override fun pending(token: String, offerId: String): Boolean = selected?.downloads?.pending(token, offerId) == true
            override fun discard(token: String, offerId: String) { selected?.downloads?.discard(token, offerId) }
            override fun cancelOffers(token: String) { selected?.downloads?.cancelOffers(token) }
            override fun afterTransfers(token: String, cleanup: () -> Unit) {
                val target = selected
                if (target == null) cleanup() else target.downloads.afterTransfers(token, cleanup)
            }
        }
    }
}
