package dev.droidtop.browser

import android.content.Context
import android.content.res.Configuration
import android.hardware.display.DisplayManager
import android.os.Binder
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.util.Log
import android.view.ContextThemeWrapper
import android.view.SurfaceControlViewHost
import android.view.WindowManager
import android.widget.FrameLayout
import androidx.annotation.RequiresApi
import dev.droidtop.pluginhost.IWebViewSurfaceHost
import dev.droidtop.pluginhost.IWebViewSurfaceProvider
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.json.JSONObject
import org.mozilla.fenix.ext.components

/** Real browser-owned view hierarchy; Binder transfers only its SurfacePackage and a scoped session protocol. */
@RequiresApi(30)
internal class RemoteWebView(
    private val context: Context,
    private val pluginId: String,
    private val host: IWebViewSurfaceHost,
    private val bodyEnabled: Boolean,
    private val disposed: (RemoteWebView) -> Unit,
) : IWebViewSurfaceProvider.Stub() {
    private val main = Handler(Looper.getMainLooper())
    private val pages = mutableMapOf<String, Page>()
    private var disconnected = false
    private val downloads = RemoteWebDownloads(
        emit = { token, id, metadata -> host.download(token, id, metadata) },
        idle = { if (pages.isEmpty()) disconnect() },
    )
    private val death = IBinder.DeathRecipient { main.post { disconnect() } }

    private class Page(val container: SurfaceControlViewHost, val root: FrameLayout, var densityDpi: Int) {
        var controller: WebSessionView? = null
        var live = true
    }

    fun connect() {
        host.asBinder().linkToDeath(death, 0)
        if (bodyEnabled) {
            host.connectedCapabilities(this, arrayOf(
                "web.download.body.v1", "web.browse.isolated.v1", DOWNLOAD_RESERVATION_CAPABILITY,
            ))
        } else {
            host.connected(this)
        }
    }

    private fun caller(): Boolean = DroidtopLink.isDroidtop(context, Binder.getCallingUid()) &&
        DroidtopLink.hasPlugin(pluginId)

    override fun open(token: String?, hostToken: IBinder?, displayId: Int, width: Int, height: Int, densityDpi: Int) {
        if (!caller() || token.isNullOrBlank() || token.length > 256 || hostToken == null) return
        val openPage = Runnable {
            if (disconnected) {
                unavailable(token, "surface_closed")
                return@Runnable
            }
            if (pages.containsKey(token)) return@Runnable
            if (!validSize(width, height, densityDpi)) {
                unavailable(token, "invalid_size")
                return@Runnable
            }
            // Each relay owns one page. Cookie isolation comes from the page's unique Gecko context, not this cap.
            if (pages.isNotEmpty()) {
                unavailable(token, "session_busy")
                return@Runnable
            }
            runCatching {
                val display = context.getSystemService(DisplayManager::class.java)?.getDisplay(displayId)
                    ?: error("no_display")
                val config = configuration(width, height, densityDpi)
                val windowContext = context.createDisplayContext(display)
                    .createWindowContext(WindowManager.LayoutParams.TYPE_APPLICATION, null)
                    .createConfigurationContext(config)
                val themed = ContextThemeWrapper(windowContext, android.R.style.Theme_Material_NoActionBar)
                val root = FrameLayout(themed)
                val container = SurfaceControlViewHost(themed, display, hostToken)
                val page = Page(container, root, densityDpi)
                pages[token] = page
                container.setView(page.root, width, height)
                page.controller = WebSessionView(
                    themed, context.components.core.engine,
                    display = { view ->
                        if (page.live) {
                            page.root.removeAllViews()
                            page.root.addView(view, FrameLayout.LayoutParams(-1, -1))
                        }
                    },
                    closed = { release(token) },
                    alive = { page.live && !disconnected },
                    event = { event -> runCatching { host.event(token, event.toString()) } },
                    bodyDownloads = downloads.takeIf { bodyEnabled },
                )
                host.surfaceReady(token)
                page.controller?.open(token)
            }.onFailure {
                release(token)
                unavailable(token, "surface_open_failed")
            }
        }
        if (!main.post(openPage)) unavailable(token, "surface_closed")
    }

    /** Called off the host's UI thread. A bounded UI handoff prevents a blocked browser from stranding the host. */
    override fun surface(token: String?): SurfaceControlViewHost.SurfacePackage? {
        if (!caller() || token == null) return null
        fun currentSurface() = runCatching { pages[token]?.container?.surfacePackage }.getOrNull()
        if (Looper.myLooper() == Looper.getMainLooper()) return currentSurface()
        val ready = CountDownLatch(1)
        var result: SurfaceControlViewHost.SurfacePackage? = null
        val gate = Any()
        var expired = false
        val task = Runnable {
            try {
                if (synchronized(gate) { expired }) return@Runnable
                val surface = currentSurface()
                val late = synchronized(gate) {
                    if (expired) true else {
                        result = surface
                        false
                    }
                }
                if (late) runCatching { surface?.release() }
            } finally {
                ready.countDown()
            }
        }
        if (!main.post(task)) return null
        val arrived = try {
            ready.await(2, TimeUnit.SECONDS)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            false
        }
        if (arrived) return result
        val abandoned = synchronized(gate) {
            expired = true
            result.also { result = null }
        }
        main.removeCallbacks(task)
        runCatching { abandoned?.release() }
        return null
    }

    override fun resize(token: String?, width: Int, height: Int, densityDpi: Int) {
        if (!caller() || token == null || !validSize(width, height, densityDpi)) return
        main.post {
            pages[token]?.let { page ->
                // API 30–32 have no SurfacePackage.notifyConfigurationChanged. The resources belong to this
                // configuration context, not the application's resources; keep this hierarchy's density current.
                @Suppress("DEPRECATION")
                page.root.context.resources.updateConfiguration(configuration(width, height, densityDpi), null)
                page.densityDpi = densityDpi
                page.root.dispatchConfigurationChanged(configuration(width, height, densityDpi))
                page.container.relayout(width, height)
            }
        }
    }

    override fun back(token: String?) {
        if (!caller() || token == null) return
        main.post { pages[token]?.controller?.back() }
    }

    override fun close(token: String?) {
        if (!caller() || token == null) return
        main.post { pages[token]?.controller?.cancel() }
    }

    override fun download(token: String?, offerId: String?): ParcelFileDescriptor? =
        if (caller() && token != null && offerId != null) downloads.open(token, offerId) else null

    override fun reserveDownload(token: String?, offerId: String?): Long =
        if (bodyEnabled && caller() && token != null && offerId != null) downloads.reserve(token, offerId) else 0L

    override fun cancelDownload(token: String?, offerId: String?) {
        if (caller() && token != null && offerId != null) downloads.cancel(token, offerId)
    }

    override fun offerResult(token: String?, offerId: String?, accepted: Boolean) {
        if (caller() && token != null && offerId != null) downloads.acknowledge(token, offerId, accepted)
    }

    fun disconnect() {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            main.post { disconnect() }
            return
        }
        if (disconnected) return
        disconnected = true
        downloads.close()
        pages.keys.toList().forEach(::release)
        runCatching { host.asBinder().unlinkToDeath(death, 0) }
        disposed(this)
    }

    private fun release(token: String) {
        val page = pages.remove(token) ?: return
        page.live = false
        runCatching { page.controller?.destroy() }.onFailure {
            Log.w(DroidtopInterfaceService.TAG, "Could not close the embedded browser session")
        }
        page.controller = null
        runCatching { page.container.release() }.onFailure {
            Log.w(DroidtopInterfaceService.TAG, "Could not release the embedded browser surface")
        }
        if (pages.isEmpty() && downloads.isEmpty()) disconnect()
    }

    private fun unavailable(token: String, reason: String) {
        runCatching { host.unavailable(token, reason) }
    }

    private fun validSize(width: Int, height: Int, densityDpi: Int): Boolean =
        width in 1..16384 && height in 1..16384 && densityDpi in 72..960

    private fun configuration(width: Int, height: Int, densityDpi: Int) =
        Configuration(context.resources.configuration).apply {
            this.densityDpi = densityDpi
            screenWidthDp = (width * 160 / densityDpi).coerceAtLeast(1)
            screenHeightDp = (height * 160 / densityDpi).coerceAtLeast(1)
            smallestScreenWidthDp = minOf(screenWidthDp, screenHeightDp)
            orientation = if (width > height) Configuration.ORIENTATION_LANDSCAPE else Configuration.ORIENTATION_PORTRAIT
        }

}
