package com.overdrive.app.remote

import android.app.Activity
import android.app.Application
import android.content.Context
import android.content.ContextWrapper
import android.graphics.Bitmap
import android.graphics.Canvas
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.view.InputDevice
import android.view.KeyCharacterMap
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.PixelCopy
import android.view.View
import android.view.Display
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import com.overdrive.app.DeterrentActivity
import com.overdrive.app.auth.PinManager
import com.overdrive.app.auth.PinSession
import com.overdrive.app.ui.MainActivity
import com.overdrive.app.ui.RemoteMainActivity
import java.io.ByteArrayOutputStream
import java.lang.ref.WeakReference
import java.lang.reflect.Method
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import java.util.concurrent.locks.ReentrantLock
import kotlin.math.roundToInt

/**
 * App-process half of Remote Overdrive Dev View.
 *
 * Live frames come from [RemoteDevVirtualDisplay], which contains only a
 * dedicated Overdrive task. On Android builds that reject Activity launches
 * on app-owned displays, the controller can instead reuse an already-open
 * physical [MainActivity] Window. Input is dispatched only into roots owned
 * by that selected Activity; this class never uses global input injection.
 */
object RemoteDevViewController : Application.ActivityLifecycleCallbacks {
    const val ACCESS_LOCKED_DETAIL =
        "Unlock the physical Overdrive UI before using Remote Dev View"
    const val PHYSICAL_COMPATIBILITY_DETAIL =
        "This Android build blocks Remote Dev View's private display. " +
            "Open and unlock Overdrive on the head unit, then retry."
    const val NO_ACTIVITY_DETAIL = "No Overdrive activity is ready"

    private const val TAG = "RemoteDevView"
    private const val UI_TIMEOUT_SECONDS = 6L
    private const val MAX_TEXT_LENGTH = 256
    private const val PIXEL_COPY_RETRY_COUNT = 8
    private const val PIXEL_COPY_RETRY_DELAY_MS = 60L

    private val mainHandler = Handler(Looper.getMainLooper())
    private var installed = false
    private var application: Application? = null
    private var currentActivity = WeakReference<Activity>(null)
    private var physicalMainActivity = WeakReference<Activity>(null)
    @Volatile private var remoteDisplayId = Display.INVALID_DISPLAY
    private var touchRoot = WeakReference<View>(null)
    private var touchDownTime = 0L
    private var appRootsAccessor: AppRootsAccessor? = null
    private var appRootsUnavailable = false
    private val captureLock = ReentrantLock(true)

    private data class AppRootsAccessor(val instance: Any, val method: Method)

    @Synchronized
    fun install(app: Application) {
        if (installed) return
        installed = true
        application = app
        app.registerActivityLifecycleCallbacks(this)
    }

    override fun onActivityCreated(activity: Activity, state: Bundle?) = trackIfEmpty(activity)
    override fun onActivityStarted(activity: Activity) = trackIfEmpty(activity)
    override fun onActivityResumed(activity: Activity) {
        trackPhysicalMainActivity(activity)
        if (isRemoteTarget(activity)) currentActivity = WeakReference(activity)
    }
    override fun onActivityPaused(activity: Activity) = Unit
    override fun onActivityStopped(activity: Activity) = Unit
    override fun onActivitySaveInstanceState(activity: Activity, state: Bundle) = Unit
    override fun onActivityDestroyed(activity: Activity) {
        if (currentActivity.get() === activity) currentActivity.clear()
        if (physicalMainActivity.get() === activity) physicalMainActivity.clear()
    }

    private fun trackIfEmpty(activity: Activity) {
        trackPhysicalMainActivity(activity)
        if (currentActivity.get() == null && isRemoteTarget(activity)) {
            currentActivity = WeakReference(activity)
        }
    }

    private fun trackPhysicalMainActivity(activity: Activity) {
        if (isPhysicalMainActivity(activity)) {
            physicalMainActivity = WeakReference(activity)
        }
    }

    private fun isPhysicalMainActivity(activity: Activity): Boolean {
        val activityDisplay = activity.display?.displayId ?: Display.DEFAULT_DISPLAY
        return activity is MainActivity &&
            activity !is RemoteMainActivity &&
            activityDisplay == Display.DEFAULT_DISPLAY
    }

    private fun isRemoteTarget(activity: Activity): Boolean {
        if (activity is DeterrentActivity) return false
        val targetDisplay = remoteDisplayId
        val activityDisplay = activity.display?.displayId ?: Display.DEFAULT_DISPLAY
        return if (targetDisplay != Display.INVALID_DISPLAY) {
            activityDisplay == targetDisplay
        } else {
            activityDisplay == Display.DEFAULT_DISPLAY
        }
    }

    fun bindRemoteDisplay(displayId: Int) {
        remoteDisplayId = displayId
        currentActivity.clear()
        touchRoot.clear()
    }

    fun unbindRemoteDisplay(displayId: Int) {
        if (remoteDisplayId != displayId) return
        remoteDisplayId = Display.INVALID_DISPLAY
        currentActivity.clear()
        touchRoot.clear()
    }

    fun isRemoteWindowSecure(): Boolean {
        val activity = targetActivity() ?: return false
        return activity.window.attributes.flags and WindowManager.LayoutParams.FLAG_SECURE != 0
    }

    data class CaptureResult(
        val resultCode: Int,
        val resultName: String,
        val width: Int,
        val height: Int,
        val activityName: String?,
        val jpeg: ByteArray?,
        val detail: String? = null,
        val mimeType: String = "image/jpeg",
        val backend: String = "PixelCopy",
        val sequence: Long = 0L,
    )

    data class InputResult(
        val success: Boolean,
        val handled: Boolean,
        val activityName: String?,
        val detail: String? = null,
    )

    fun isAccessAllowed(): Boolean = try {
        !PinManager.isEnabled() || PinSession.isUnlocked()
    } catch (_: Throwable) {
        false
    }

    fun status(): InputResult {
        if (!isAccessAllowed()) return lockedInputResult()
        if (RemoteDevVirtualDisplay.isCompatibilityMode()) {
            return physicalCompatibilityStatus()
        }
        val activity = currentActivity.get()
        return InputResult(
            success = activity != null && !activity.isFinishing && !activity.isDestroyed,
            handled = false,
            activityName = activity?.javaClass?.name,
            detail = if (activity == null) NO_ACTIVITY_DETAIL else null,
        )
    }

    fun physicalCompatibilityStatus(): InputResult {
        if (!isAccessAllowed()) return lockedInputResult()
        val activity = physicalMainActivity.get()
        val ready = activity != null &&
            isPhysicalMainActivity(activity) &&
            !activity.isFinishing &&
            !activity.isDestroyed &&
            activity.window.decorView.isAttachedToWindow &&
            activity.window.decorView.width > 0 &&
            activity.window.decorView.height > 0
        return InputResult(
            success = ready,
            handled = false,
            activityName = activity?.javaClass?.name,
            detail = if (ready) null else PHYSICAL_COMPATIBILITY_DETAIL,
        )
    }

    /** Blocks the bridge worker, never the main thread. */
    fun capture(maxWidth: Int, quality: Int, format: String = "jpeg"): CaptureResult {
        if (!isAccessAllowed()) return lockedCaptureResult()
        if (!format.equals("png", ignoreCase = true)) {
            val cached = RemoteDevVirtualDisplay.latestFrame()
            if (cached != null && isAccessAllowed()) {
                return CaptureResult(
                    resultCode = PixelCopy.SUCCESS,
                    resultName = "LIVE",
                    width = cached.width,
                    height = cached.height,
                    activityName = targetActivity()?.javaClass?.name,
                    jpeg = cached.jpeg,
                    detail = "encodeMs=${cached.encodeMs};droppedBlack=${cached.droppedBlackFrames}",
                    mimeType = "image/jpeg",
                    backend = RemoteDevVirtualDisplay.BACKEND_NAME,
                    sequence = cached.sequence,
                )
            }
            if (RemoteDevVirtualDisplay.isRunning()) {
                return CaptureResult(
                    -1, "NO_VIRTUAL_FRAME", 0, 0,
                    targetActivity()?.javaClass?.name, null,
                    backend = RemoteDevVirtualDisplay.BACKEND_NAME,
                )
            }
        }
        captureLock.lock()
        val captured = try {
            captureSingleFlight(maxWidth, quality, format)
        } finally {
            captureLock.unlock()
        }
        return if (RemoteDevVirtualDisplay.isCompatibilityMode()) {
            captured.copy(backend = RemoteDevVirtualDisplay.COMPATIBILITY_BACKEND_NAME)
        } else {
            captured
        }
    }

    private fun captureSingleFlight(maxWidth: Int, quality: Int, format: String): CaptureResult {
        val activity = targetActivity()
        if (activity == null || activity.isFinishing || activity.isDestroyed) {
            return CaptureResult(-1, "NO_ACTIVITY", 0, 0, null, null)
        }

        val resultRef = AtomicReference<CaptureResult>()
        val bitmapRef = AtomicReference<Bitmap>()
        val latch = CountDownLatch(1)
        mainHandler.post {
            val decor = activity.window.decorView
            decor.post {
                val sourceWidth = decor.width
                val sourceHeight = decor.height
                if (sourceWidth <= 0 || sourceHeight <= 0) {
                    resultRef.set(
                        CaptureResult(-1, "NO_WINDOW_SIZE", sourceWidth, sourceHeight,
                            activity.javaClass.name, null)
                    )
                    latch.countDown()
                    return@post
                }

                val outputWidth = maxWidth.coerceAtLeast(1).coerceAtMost(sourceWidth)
                val outputHeight = (sourceHeight * (outputWidth.toDouble() / sourceWidth))
                    .roundToInt().coerceAtLeast(1)
                val bitmap = try {
                    Bitmap.createBitmap(outputWidth, outputHeight, Bitmap.Config.ARGB_8888)
                } catch (error: Throwable) {
                    resultRef.set(
                        CaptureResult(-1, "BITMAP_ERROR", outputWidth, outputHeight,
                            activity.javaClass.name, null, error.javaClass.simpleName)
                    )
                    latch.countDown()
                    return@post
                }

                fun complete(code: Int, resultName: String, detail: String? = null) {
                    if (code == PixelCopy.SUCCESS) {
                        drawAppOwnedOverlayRoots(bitmap, activity, sourceWidth, sourceHeight)
                        bitmapRef.set(bitmap)
                    } else {
                        bitmap.recycle()
                    }
                    resultRef.set(
                        CaptureResult(code, resultName, outputWidth, outputHeight,
                            activity.javaClass.name, null, detail)
                    )
                    latch.countDown()
                }

                lateinit var requestCopy: (Int) -> Unit
                requestCopy = { retriesRemaining ->
                    try {
                        PixelCopy.request(activity.window, bitmap, { code ->
                            if (isRetryablePixelCopyResult(code) && retriesRemaining > 0) {
                                mainHandler.postDelayed(
                                    { requestCopy(retriesRemaining - 1) },
                                    PIXEL_COPY_RETRY_DELAY_MS,
                                )
                            } else {
                                complete(code, pixelCopyResultName(code))
                            }
                        }, mainHandler)
                    } catch (error: IllegalArgumentException) {
                        if (retriesRemaining > 0) {
                            mainHandler.postDelayed(
                                { requestCopy(retriesRemaining - 1) },
                                PIXEL_COPY_RETRY_DELAY_MS,
                            )
                        } else {
                            complete(-1, "REQUEST_ERROR", error.javaClass.simpleName)
                        }
                    } catch (error: Throwable) {
                        complete(-1, "REQUEST_ERROR", error.javaClass.simpleName)
                    }
                }
                requestCopy(PIXEL_COPY_RETRY_COUNT)
            }
        }

        if (!latch.await(UI_TIMEOUT_SECONDS, TimeUnit.SECONDS)) {
            return CaptureResult(-1, "TIMEOUT", 0, 0, activity.javaClass.name, null)
        }
        val base = resultRef.get()
            ?: return CaptureResult(-1, "UNKNOWN", 0, 0, activity.javaClass.name, null)
        val bitmap = bitmapRef.get() ?: return base
        if (!isAccessAllowed()) {
            bitmap.recycle()
            return lockedCaptureResult()
        }
        return try {
            val isPng = format.equals("png", ignoreCase = true)
            val compressFormat = if (isPng) Bitmap.CompressFormat.PNG else Bitmap.CompressFormat.JPEG
            val compressQuality = if (isPng) 100 else quality.coerceIn(35, 90)
            val bytes = ByteArrayOutputStream().use { output ->
                if (!bitmap.compress(compressFormat, compressQuality, output)) {
                    throw IllegalStateException("Bitmap.compress returned false")
                }
                output.toByteArray()
            }
            if (!isAccessAllowed()) {
                lockedCaptureResult()
            } else {
                base.copy(jpeg = bytes, mimeType = if (isPng) "image/png" else "image/jpeg")
            }
        } catch (error: Throwable) {
            base.copy(resultName = "ENCODE_ERROR", detail = error.javaClass.simpleName)
        } finally {
            bitmap.recycle()
        }
    }

    fun dispatchTouch(phase: String, normalizedX: Double, normalizedY: Double): InputResult {
        if (!isAccessAllowed()) return lockedInputResult()
        if (!normalizedX.isFinite() || !normalizedY.isFinite() ||
            normalizedX < 0.0 || normalizedX > 1.0 ||
            normalizedY < 0.0 || normalizedY > 1.0
        ) {
            return InputResult(false, false, targetActivity()?.javaClass?.name,
                "Coordinates must be between 0 and 1")
        }
        val action = when (phase) {
            "down" -> MotionEvent.ACTION_DOWN
            "move" -> MotionEvent.ACTION_MOVE
            "up" -> MotionEvent.ACTION_UP
            "cancel" -> MotionEvent.ACTION_CANCEL
            else -> return InputResult(false, false, targetActivity()?.javaClass?.name,
                "Unknown touch phase")
        }
        val result = runOnUiThread {
            val activity = readyActivity()
                ?: return@runOnUiThread InputResult(false, false, null, NO_ACTIVITY_DETAIL)
            val decor = activity.window.decorView
            val decorLocation = IntArray(2).also { decor.getLocationOnScreen(it) }
            val screenX = decorLocation[0] + normalizedX * decor.width
            val screenY = decorLocation[1] + normalizedY * decor.height

            val target = if (action == MotionEvent.ACTION_DOWN) {
                findTopRootAt(screenX, screenY, decor, activity).also {
                    touchRoot = WeakReference(it)
                    touchDownTime = SystemClock.uptimeMillis()
                }
            } else {
                touchRoot.get() ?: findTopRootAt(screenX, screenY, decor, activity)
            }
            val rootLocation = IntArray(2).also { target.getLocationOnScreen(it) }
            val eventTime = SystemClock.uptimeMillis()
            if (touchDownTime == 0L) touchDownTime = eventTime
            val event = MotionEvent.obtain(
                touchDownTime,
                eventTime,
                action,
                (screenX - rootLocation[0]).toFloat(),
                (screenY - rootLocation[1]).toFloat(),
                0,
            )
            event.source = InputDevice.SOURCE_TOUCHSCREEN
            val handled = try { target.dispatchTouchEvent(event) } finally { event.recycle() }
            if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
                touchRoot.clear()
                touchDownTime = 0L
            }
            InputResult(true, handled, activity.javaClass.name)
        }
        if (result.success) RemoteDevVirtualDisplay.requestImmediateFrame()
        return result
    }

    fun dispatchKey(name: String): InputResult {
        if (!isAccessAllowed()) return lockedInputResult()
        val keyCode = when (name.lowercase()) {
            "back" -> KeyEvent.KEYCODE_BACK
            "enter" -> KeyEvent.KEYCODE_ENTER
            "tab" -> KeyEvent.KEYCODE_TAB
            "escape" -> KeyEvent.KEYCODE_ESCAPE
            "delete" -> KeyEvent.KEYCODE_DEL
            "dpad_up" -> KeyEvent.KEYCODE_DPAD_UP
            "dpad_down" -> KeyEvent.KEYCODE_DPAD_DOWN
            "dpad_left" -> KeyEvent.KEYCODE_DPAD_LEFT
            "dpad_right" -> KeyEvent.KEYCODE_DPAD_RIGHT
            "dpad_center" -> KeyEvent.KEYCODE_DPAD_CENTER
            else -> return InputResult(false, false, targetActivity()?.javaClass?.name,
                "Key is not allowed")
        }
        val result = runOnUiThread {
            val activity = readyActivity()
                ?: return@runOnUiThread InputResult(false, false, null, NO_ACTIVITY_DETAIL)
            if (keyCode == KeyEvent.KEYCODE_BACK) {
                @Suppress("DEPRECATION")
                activity.onBackPressed()
                return@runOnUiThread InputResult(true, true, activity.javaClass.name)
            }
            val root = topInputRoot(activity.window.decorView, activity)
            val now = SystemClock.uptimeMillis()
            val down = KeyEvent(now, now, KeyEvent.ACTION_DOWN, keyCode, 0)
            val up = KeyEvent(now, SystemClock.uptimeMillis(), KeyEvent.ACTION_UP, keyCode, 0)
            val handled = root.dispatchKeyEvent(down) or root.dispatchKeyEvent(up)
            InputResult(true, handled, activity.javaClass.name)
        }
        if (result.success) RemoteDevVirtualDisplay.requestImmediateFrame()
        return result
    }

    fun dispatchText(text: String): InputResult {
        if (!isAccessAllowed()) return lockedInputResult()
        if (text.isEmpty() || text.length > MAX_TEXT_LENGTH || text.any { it == '\u0000' }) {
            return InputResult(false, false, targetActivity()?.javaClass?.name,
                "Text must contain 1-$MAX_TEXT_LENGTH characters")
        }
        val result = runOnUiThread {
            val activity = readyActivity()
                ?: return@runOnUiThread InputResult(false, false, null, NO_ACTIVITY_DETAIL)
            val root = topInputRoot(activity.window.decorView, activity)
            val focused = root.findFocus()
            var handled = false
            if (focused != null) {
                val connection = focused.onCreateInputConnection(EditorInfo())
                if (connection != null) {
                    handled = connection.commitText(text, 1)
                }
            }
            if (!handled) {
                val events = KeyCharacterMap.load(KeyCharacterMap.VIRTUAL_KEYBOARD)
                    .getEvents(text.toCharArray())
                if (events != null) {
                    handled = events.fold(false) { any, event -> root.dispatchKeyEvent(event) || any }
                }
            }
            InputResult(true, handled, activity.javaClass.name,
                if (handled) null else "No focused text input accepted the text")
        }
        if (result.success) RemoteDevVirtualDisplay.requestImmediateFrame()
        return result
    }

    private fun targetActivity(): Activity? =
        if (RemoteDevVirtualDisplay.isCompatibilityMode()) {
            physicalMainActivity.get()
        } else {
            currentActivity.get()
        }

    private fun readyActivity(): Activity? {
        if (!isAccessAllowed()) return null
        val activity = targetActivity() ?: return null
        if (RemoteDevVirtualDisplay.isCompatibilityMode() &&
            (!isPhysicalMainActivity(activity) ||
                !activity.window.decorView.isAttachedToWindow ||
                activity.window.decorView.height <= 0)
        ) return null
        return activity.takeUnless {
            it.isFinishing || it.isDestroyed || it.window.decorView.width <= 0
        }
    }

    private fun lockedInputResult() = InputResult(
        success = false,
        handled = false,
        activityName = targetActivity()?.javaClass?.name,
        detail = ACCESS_LOCKED_DETAIL,
    )

    private fun lockedCaptureResult() = CaptureResult(
        resultCode = -1,
        resultName = "LOCKED",
        width = 0,
        height = 0,
        activityName = targetActivity()?.javaClass?.name,
        jpeg = null,
        detail = ACCESS_LOCKED_DETAIL,
        backend = RemoteDevVirtualDisplay.currentBackendName(),
    )

    private fun <T> runOnUiThread(block: () -> T): T {
        if (Looper.myLooper() == Looper.getMainLooper()) return block()
        val result = AtomicReference<T>()
        val error = AtomicReference<Throwable>()
        val latch = CountDownLatch(1)
        mainHandler.post {
            try { result.set(block()) } catch (t: Throwable) { error.set(t) } finally { latch.countDown() }
        }
        if (!latch.await(UI_TIMEOUT_SECONDS, TimeUnit.SECONDS)) {
            throw IllegalStateException("UI dispatch timed out")
        }
        error.get()?.let { throw it }
        return result.get()
    }

    private fun findTopRootAt(
        screenX: Double,
        screenY: Double,
        fallback: View,
        activity: Activity,
    ): View {
        val roots = activityOwnedRoots(activity)
        for (index in roots.indices.reversed()) {
            val root = roots[index]
            if (!root.isShown || root.width <= 0 || root.height <= 0) continue
            // Non-focusable overlays (for example Overdrive's recording status
            // pill) are visible but are not real input targets. Directly calling
            // dispatchTouchEvent would bypass their WindowManager flags.
            if (root !== fallback && !root.hasWindowFocus()) continue
            val location = IntArray(2).also { root.getLocationOnScreen(it) }
            if (screenX >= location[0] && screenX < location[0] + root.width &&
                screenY >= location[1] && screenY < location[1] + root.height
            ) return root
        }
        return fallback
    }

    private fun topInputRoot(fallback: View, activity: Activity): View {
        val roots = activityOwnedRoots(activity)
        return roots.asReversed().firstOrNull { it.isShown && it.hasWindowFocus() }
            ?: roots.asReversed().firstOrNull { it.isShown }
            ?: fallback
    }

    /**
     * WindowManagerGlobal is hidden API, so this is best-effort. It lets the
     * developer view include and interact with app-owned Dialog/Popup roots.
     * A firmware that blocks reflection still gets the supported Activity
     * Window PixelCopy path and its full view hierarchy.
     */
    private fun appOwnedRoots(): List<View> {
        val packageName = application?.packageName ?: return emptyList()
        val accessor = resolveAppRootsAccessor() ?: return emptyList()
        return try {
            @Suppress("UNCHECKED_CAST")
            val roots = accessor.method.invoke(accessor.instance) as? List<View>
            roots.orEmpty().filter { it.context.applicationContext.packageName == packageName }
        } catch (error: Throwable) {
            disableAppRootsAccessor(error)
            emptyList()
        }
    }

    @Synchronized
    private fun resolveAppRootsAccessor(): AppRootsAccessor? {
        appRootsAccessor?.let { return it }
        if (appRootsUnavailable) return null
        return try {
            val type = Class.forName("android.view.WindowManagerGlobal")
            val instance = type.getDeclaredMethod("getInstance").invoke(null)
                ?: throw IllegalStateException("WindowManagerGlobal instance unavailable")
            val method = try {
                type.getDeclaredMethod("getWindowViews")
            } catch (_: NoSuchMethodException) {
                type.getDeclaredMethod("getRootViews")
            }
            method.isAccessible = true
            AppRootsAccessor(instance, method).also { appRootsAccessor = it }
        } catch (error: Throwable) {
            disableAppRootsAccessor(error)
            null
        }
    }

    @Synchronized
    private fun disableAppRootsAccessor(error: Throwable) {
        if (!appRootsUnavailable) {
            Log.d(TAG, "App-owned root enumeration unavailable: ${error.javaClass.simpleName}")
        }
        appRootsAccessor = null
        appRootsUnavailable = true
    }

    private fun isRetryablePixelCopyResult(code: Int): Boolean =
        code == PixelCopy.ERROR_SOURCE_NO_DATA || code == PixelCopy.ERROR_SOURCE_INVALID

    /**
     * Keep dialogs and app-owned service overlays, but exclude roots belonging
     * to another Activity. In particular, DeterrentActivity's foreground,
     * touch-swallowing root must continue protecting the physical screen
     * without swallowing input dispatched directly to MainActivity here.
     */
    private fun activityOwnedRoots(activity: Activity): List<View> {
        val activityDisplayId = activity.display?.displayId ?: Display.DEFAULT_DISPLAY
        return appOwnedRoots().filter { root ->
            val rootDisplayId = root.display?.displayId ?: Display.DEFAULT_DISPLAY
            val owner = contextActivity(root.context)
            rootDisplayId == activityDisplayId && (owner == null || owner === activity)
        }
    }

    private fun contextActivity(context: Context): Activity? {
        var current: Context? = context
        val seen = HashSet<Context>()
        while (current != null && seen.add(current)) {
            if (current is Activity) return current
            current = if (current is ContextWrapper) current.baseContext else null
        }
        return null
    }

    private fun drawAppOwnedOverlayRoots(
        bitmap: Bitmap,
        activity: Activity,
        sourceWidth: Int,
        sourceHeight: Int,
    ) {
        val activityRoot = activity.window.decorView
        val baseLocation = IntArray(2).also { activityRoot.getLocationOnScreen(it) }
        val scaleX = bitmap.width.toFloat() / sourceWidth
        val scaleY = bitmap.height.toFloat() / sourceHeight
        val canvas = Canvas(bitmap)
        activityOwnedRoots(activity).forEach { root ->
            if (root === activityRoot || !root.isShown || root.width <= 0 || root.height <= 0) return@forEach
            val location = IntArray(2).also { root.getLocationOnScreen(it) }
            canvas.save()
            canvas.scale(scaleX, scaleY)
            canvas.translate(
                (location[0] - baseLocation[0]).toFloat(),
                (location[1] - baseLocation[1]).toFloat(),
            )
            root.draw(canvas)
            canvas.restore()
        }
    }

    private fun pixelCopyResultName(code: Int): String = when (code) {
        PixelCopy.SUCCESS -> "SUCCESS"
        PixelCopy.ERROR_UNKNOWN -> "ERROR_UNKNOWN"
        PixelCopy.ERROR_TIMEOUT -> "ERROR_TIMEOUT"
        PixelCopy.ERROR_SOURCE_NO_DATA -> "ERROR_SOURCE_NO_DATA"
        PixelCopy.ERROR_SOURCE_INVALID -> "ERROR_SOURCE_INVALID"
        PixelCopy.ERROR_DESTINATION_INVALID -> "ERROR_DESTINATION_INVALID"
        else -> "ERROR_$code"
    }
}
