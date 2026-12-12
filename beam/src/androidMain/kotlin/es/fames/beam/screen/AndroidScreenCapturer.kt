package es.fames.beam.screen

import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.ByteArrayOutputStream

/**
 * Pantalla del móvil con `MediaProjection`. El sistema pide consentimiento al usuario cada vez que
 * se empieza a compartir: la librería no puede lanzarlo (necesita una Activity), así que lo lanza
 * la app con [requestConsent] (`StartActivityForResult` con el Intent que se le da) y devuelve los
 * datos del resultado si el usuario aceptó, o null.
 *
 * Desde Android 14 hay que estar en primer plano con un servicio de tipo `mediaProjection` antes
 * de pedir la proyección: [BeamScreenCaptureService] (declarado en el manifest de la librería), que
 * además enseña la notificación de "compartiendo pantalla".
 */
class AndroidScreenCapturer(
    context: Context,
    private val requestConsent: suspend (consentIntent: Intent) -> Intent?,
    /** Ancho de la imagen que se captura (antes de escalar a lo que pida cada uno). */
    private val captureWidth: Int = 1280,
) : ScreenCapturer {
    private val context = context.applicationContext
    private val projectionManager = this.context.getSystemService(MediaProjectionManager::class.java)

    private var projection: MediaProjection? = null
    private var display: VirtualDisplay? = null
    private var reader: ImageReader? = null
    private var thread: HandlerThread? = null

    // El último fotograma: si la pantalla no cambia, el sistema no da imagen nueva.
    private var lastBitmap: Bitmap? = null
    private var lastEncoded: Triple<Int, Int, ByteArray>? = null
    @Volatile private var dirty = false

    override suspend fun start(): Boolean {
        val consent = withContext(Dispatchers.Main) { requestConsent(projectionManager.createScreenCaptureIntent()) } ?: return false
        if (!BeamScreenCaptureService.startAndAwait(context)) return false
        return withContext(Dispatchers.Main) {
            runCatching {
                val projection = projectionManager.getMediaProjection(Activity.RESULT_OK, consent) ?: return@runCatching false
                val thread = HandlerThread("beam-screen").apply { start() }
                val handler = Handler(thread.looper)
                // Android 14 exige registrar el callback antes de crear la pantalla virtual.
                projection.registerCallback(object : MediaProjection.Callback() {
                    override fun onStop() = release()
                }, handler)

                val metrics = context.resources.displayMetrics
                val width = minOf(captureWidth, metrics.widthPixels)
                val height = (metrics.heightPixels.toLong() * width / metrics.widthPixels).toInt()
                val reader = ImageReader.newInstance(width, height, PixelFormat.RGBA_8888, 2)
                reader.setOnImageAvailableListener({ dirty = true }, handler)
                display = projection.createVirtualDisplay(
                    "beam-screen", width, height, metrics.densityDpi,
                    DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, reader.surface, null, handler,
                )
                this@AndroidScreenCapturer.projection = projection
                this@AndroidScreenCapturer.reader = reader
                this@AndroidScreenCapturer.thread = thread
                true
            }.getOrElse {
                release()
                false
            }
        }
    }

    override suspend fun capture(maxWidth: Int, jpegQuality: Int): ByteArray? = withContext(Dispatchers.Default) {
        val reader = reader ?: return@withContext null
        if (dirty) {
            dirty = false
            reader.acquireLatestImage()?.use { image ->
                val plane = image.planes[0]
                val rowPixels = plane.rowStride / plane.pixelStride
                val padded = Bitmap.createBitmap(rowPixels, image.height, Bitmap.Config.ARGB_8888)
                padded.copyPixelsFromBuffer(plane.buffer)
                val cropped = if (rowPixels == image.width) padded
                else Bitmap.createBitmap(padded, 0, 0, image.width, image.height).also { padded.recycle() }
                lastBitmap?.recycle()
                lastBitmap = cropped
                lastEncoded = null
            }
        }
        val bitmap = lastBitmap ?: return@withContext null
        // Sin cambios en pantalla ni en lo pedido: no se manda nada nuevo.
        lastEncoded?.let { (w, q, _) -> if (w == maxWidth && q == jpegQuality) return@withContext null }
        val scaled = if (bitmap.width <= maxWidth) bitmap
        else Bitmap.createScaledBitmap(bitmap, maxWidth, (bitmap.height.toLong() * maxWidth / bitmap.width).toInt(), true)
        val out = ByteArrayOutputStream()
        scaled.compress(Bitmap.CompressFormat.JPEG, jpegQuality.coerceIn(1, 100), out)
        if (scaled !== bitmap) scaled.recycle()
        out.toByteArray().also { lastEncoded = Triple(maxWidth, jpegQuality, it) }
    }

    override fun stop() = release()

    private fun release() {
        display?.release(); display = null
        reader?.close(); reader = null
        projection?.let { p -> projection = null; runCatching { p.stop() } }
        thread?.quitSafely(); thread = null
        lastBitmap?.recycle(); lastBitmap = null
        lastEncoded = null
        BeamScreenCaptureService.stop(context)
    }
}

/** Servicio en primer plano mientras se comparte la pantalla (obligatorio desde Android 14). */
class BeamScreenCaptureService : Service() {

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val manager = getSystemService(NotificationManager::class.java)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            manager.createNotificationChannel(NotificationChannel(CHANNEL, "Pantalla compartida", NotificationManager.IMPORTANCE_LOW))
        }
        val notification = (if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) Notification.Builder(this, CHANNEL) else @Suppress("DEPRECATION") Notification.Builder(this))
            .setContentTitle("Compartiendo la pantalla")
            .setContentText("Un dispositivo vinculado está viendo esta pantalla")
            .setSmallIcon(android.R.drawable.ic_menu_view)
            .setOngoing(true)
            .build()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
        started?.complete(true)
        return START_NOT_STICKY
    }

    companion object {
        private const val CHANNEL = "beam_screen"
        private const val NOTIFICATION_ID = 0xBEA
        @Volatile private var started: CompletableDeferred<Boolean>? = null

        internal suspend fun startAndAwait(context: Context): Boolean {
            val deferred = CompletableDeferred<Boolean>()
            started = deferred
            val intent = Intent(context, BeamScreenCaptureService::class.java)
            runCatching {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) context.startForegroundService(intent) else context.startService(intent)
            }.onFailure { return false }
            return withTimeoutOrNull(5_000) { deferred.await() } ?: false
        }

        internal fun stop(context: Context) {
            context.stopService(Intent(context, BeamScreenCaptureService::class.java))
        }
    }
}
