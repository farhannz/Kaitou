package com.farhannz.kaitou

import android.app.Activity.RESULT_OK
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.PixelFormat
import android.graphics.Rect
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.util.Log
import android.view.Display
import android.view.WindowManager
import androidx.annotation.RequiresApi
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.farhannz.kaitou.helpers.Logger
import com.farhannz.kaitou.helpers.NotificationHelper
import com.farhannz.kaitou.impl.ScreenshotStore
import com.farhannz.kaitou.presentation.utils.toBitmap

class ScreenshotServiceRework : Service() {

    private val LOG_TAG = ScreenshotServiceRework::class.simpleName
    private val logger = Logger(LOG_TAG!!)

    private var mediaProjection: MediaProjection? = null
    private var projectionCallback: MediaProjection.Callback? = null
    private var imageReader: ImageReader? = null
    private var virtualDisplay: VirtualDisplay? = null

    private val mainHandler = Handler(Looper.getMainLooper())

    // Real display resolution. Must come from maximumWindowMetrics, NOT
    // resources.displayMetrics: the latter is the app-usable window size and
    // varies with nav-bar mode, display zoom, cutouts and windowing. Sizing the
    // VirtualDisplay/ImageReader from it would silently scale the mirrored
    // frame and skew every downstream OCR coordinate.
    private var displayWidth = 0
    private var displayHeight = 0

    /**
     * A capture session is one user consent + one createVirtualDisplay() call.
     * It stays usable for later captures by swapping the virtual display's
     * surface, but once the session ends (system stop, service destroy, token
     * replay attempt) it can never be revived: the consent token is single use
     * on Android 14+. So "ready" is a live-session property, never a stored one.
     */
    private val projectionReady: Boolean
        get() = mediaProjection != null && virtualDisplay != null

    private val shutdownReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action == "SHUTDOWN_SERVICES") {
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
            }
        }
    }

    /**
     * Tears the session down and, when [clearConsent] is set, forgets the
     * stored consent too. Clearing is for the cases where the user or the
     * platform withdrew capture; a plain shutdown keeps the stored grant so the
     * landing page does not flip back to "not granted" and lock its Start
     * button. The stored token is never replayed either way: a session is only
     * ever started from a consent that arrived with the intent.
     */
    private fun releaseProjection(clearConsent: Boolean) {
        imageReader?.close()
        imageReader = null

        virtualDisplay?.let { display ->
            runCatching { display.surface = null }
            runCatching { display.release() }
        }
        virtualDisplay = null

        val projection = mediaProjection
        mediaProjection = null
        projectionCallback?.let { callback ->
            runCatching { projection?.unregisterCallback(callback) }
        }
        projectionCallback = null
        runCatching { projection?.stop() }

        if (clearConsent) MediaProjectionPermissionStore.clear(this)
    }

    /**
     * Starts a capture session from a *fresh* consent carried by [intent].
     * Returns true only when a usable session exists afterwards.
     */
    @RequiresApi(Build.VERSION_CODES.TIRAMISU)
    private fun startProjection(intent: Intent): Boolean {
        val resultCode = intent.getIntExtra("resultCode", Int.MIN_VALUE)
        val data = intent.getParcelableExtra("data", Intent::class.java)
        if (resultCode != RESULT_OK || data == null) {
            logger.INFO("No capture consent in intent")
            return false
        }

        // Never replay a token into a session that may already have used it.
        releaseProjection(clearConsent = false)

        val projection = try {
            (applicationContext.getSystemService(MEDIA_PROJECTION_SERVICE) as MediaProjectionManager)
                .getMediaProjection(resultCode, data)
        } catch (e: SecurityException) {
            logger.ERROR("MediaProjection consent rejected: ${e.message}")
            MediaProjectionPermissionStore.clear(this)
            return false
        } catch (e: IllegalStateException) {
            logger.ERROR("MediaProjection unavailable: ${e.message}")
            MediaProjectionPermissionStore.clear(this)
            return false
        }
        if (projection == null) {
            logger.ERROR("MediaProjection is null")
            MediaProjectionPermissionStore.clear(this)
            return false
        }

        // Must be registered before createVirtualDisplay(), otherwise the call
        // throws IllegalStateException; it is also the only way to learn that
        // the user or the system revoked the session.
        val callback = object : MediaProjection.Callback() {
            override fun onStop() {
                logger.WARNING("MediaProjection session stopped")
                releaseProjection(clearConsent = true)
            }
        }
        projection.registerCallback(callback, mainHandler)

        val windowManager = getSystemService(WINDOW_SERVICE) as WindowManager
        val bounds = windowManager.maximumWindowMetrics.bounds
        displayWidth = bounds.width()
        displayHeight = bounds.height()
        val display = try {
            projection.createVirtualDisplay(
                "SingleShot",
                displayWidth,
                displayHeight,
                resources.displayMetrics.densityDpi,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                null,
                null,
                mainHandler
            )
        } catch (e: SecurityException) {
            logger.ERROR("createVirtualDisplay rejected: ${e.message}")
            runCatching { projection.unregisterCallback(callback) }
            runCatching { projection.stop() }
            MediaProjectionPermissionStore.clear(this)
            return false
        } catch (e: IllegalStateException) {
            logger.ERROR("createVirtualDisplay failed: ${e.message}")
            runCatching { projection.unregisterCallback(callback) }
            runCatching { projection.stop() }
            MediaProjectionPermissionStore.clear(this)
            return false
        }
        if (display == null) {
            logger.ERROR("VirtualDisplay is null")
            runCatching { projection.unregisterCallback(callback) }
            runCatching { projection.stop() }
            MediaProjectionPermissionStore.clear(this)
            return false
        }

        mediaProjection = projection
        projectionCallback = callback
        virtualDisplay = display
        logger.DEBUG("MediaProjection Permission Granted")
        return true
    }

    override fun onBind(intent: Intent?): IBinder? = null

    @RequiresApi(Build.VERSION_CODES.TIRAMISU)
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        Log.i(LOG_TAG, "Received Request")
        when (intent?.action) {
            "CAPTURE_SCREENSHOT" -> requestCapture()

            "START_SERVICE" -> startProjection(intent)

            "START_AND_CAPTURE" -> {
                if (startProjection(intent)) prepareScreenshot() else requestConsent()
            }
        }
        return START_NOT_STICKY
    }

    fun prepareScreenshot() {
        logger.DEBUG("prepareScreenshot, projectionReady=$projectionReady")
        if (!projectionReady) {
            requestConsent()
            return
        }
        if (displayWidth == 0 || displayHeight == 0) {
            val windowManager = getSystemService(WINDOW_SERVICE) as WindowManager
            val bounds = windowManager.maximumWindowMetrics.bounds
            displayWidth = bounds.width()
            displayHeight = bounds.height()
        }
        imageReader?.close()
        imageReader = ImageReader.newInstance(displayWidth, displayHeight, PixelFormat.RGBA_8888, 2)
        var captured = false
        imageReader?.setOnImageAvailableListener({ reader ->
            if (captured) return@setOnImageAvailableListener
            captured = true

            try {
                val image = reader.acquireLatestImage()
                if (image == null) {
                    logger.WARNING("Image is null")
                    return@setOnImageAvailableListener
                }

                // Keep the full display frame (no inset cropping). The bitmap is
                // a 1:1 mirror of the display, so the edge-to-edge overlay can
                // draw it without inset compensation. Cropping here while the
                // UI re-applied safeDrawing insets double-subtracted them
                // inconsistently across devices.
                val bitmap = image.toBitmap()
                image.close()
                val displayManager = getSystemService(DISPLAY_SERVICE) as DisplayManager
                val rotation = displayManager.getDisplay(Display.DEFAULT_DISPLAY).rotation
                ScreenshotStore.updateScreenshot(
                    bitmap,
                    Rect(0, 0, bitmap.width, bitmap.height),
                    rotation
                )

            } catch (e: Throwable) {
                logger.ERROR(e.message!!)
            } finally {
                imageReader?.close()
                imageReader = null
                virtualDisplay?.surface = null
            }
        }, mainHandler)
        // Attach the surface only after the listener exists, so the first
        // mirrored frame cannot land in an unread queue.
        virtualDisplay?.surface = imageReader?.surface
    }

    /**
     * Asks for consent through the invisible trampoline. Deliberately NOT a
     * broadcast to MainActivity: a startActivityForResult from a backgrounded
     * singleTask activity drags the landing page back to the front, which is
     * exactly what must not happen when the user captures from another app.
     */
    fun requestConsent() {
        logger.INFO("No live projection session, launching ConsentRequestActivity")
        val reconsent = Intent(this, ConsentRequestActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK
        }
        try {
            startActivity(reconsent)
        } catch (e: Exception) {
            // Background activity launch blocked: nothing else can be done from
            // here, the bubble tap will retry.
            logger.ERROR("Could not launch consent trampoline: ${e.message}")
        }
    }

    fun requestCapture() {
        logger.DEBUG("Captured")
        if (!projectionReady) {
            requestConsent()
        } else {
            prepareScreenshot()
        }
    }

    override fun onCreate() {
        super.onCreate()
        ContextCompat.registerReceiver(
            this, shutdownReceiver,
            IntentFilter("SHUTDOWN_SERVICES"), ContextCompat.RECEIVER_NOT_EXPORTED
        )
        NotificationHelper.createNotificationChannels(this)
        val notification = NotificationCompat.Builder(this, NotificationHelper.CAPTURE_CHANNEL_ID)
            .setContentTitle("Kaitou")
            .setContentText("Screen Capture is running")
            .setSmallIcon(android.R.drawable.ic_menu_view)
            .build()
        startForeground(NotificationHelper.CAPTURE_NOTIFICATION_ID, notification)
    }

    override fun onDestroy() {
        // The session dies with the service. The stored grant survives it: the
        // next capture re-consents on demand through ConsentRequestActivity.
        releaseProjection(clearConsent = false)
        unregisterReceiver(shutdownReceiver)
        super.onDestroy()
    }
}
