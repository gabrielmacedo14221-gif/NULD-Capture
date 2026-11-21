package com.nuld.capture

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.Looper
import android.util.DisplayMetrics
import android.util.Log
import android.view.Surface
import android.view.WindowManager
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Socket
import java.nio.ByteBuffer
import java.util.concurrent.atomic.AtomicBoolean

class CaptureService : Service() {
    companion object {
        const val ACTION_START = "com.nuld.capture.START"
        const val ACTION_STOP = "com.nuld.capture.STOP"
        const val EXTRA_RESULT_CODE = "result_code"
        const val EXTRA_RESULT_DATA = "result_data"
        private const val TAG = "NULDCapture"
        private const val CHANNEL_ID = "nuld_capture"
        private const val NOTIFICATION_ID = 2401
        private const val LOCAL_HOST = "127.0.0.1"
        private const val LOCAL_PORT = 10000
        private const val MAX_WIDTH = 640
        private const val MAX_HEIGHT = 360
        private const val FPS = 30
        private const val BITRATE = 2_000_000
    }

    private var projection: MediaProjection? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var encoder: MediaCodec? = null
    private var inputSurface: Surface? = null
    private var worker: HandlerThread? = null
    private var workerHandler: Handler? = null
    private var socket: Socket? = null
    private val running = AtomicBoolean(false)
    private var codecConfig = ByteArray(0)
    private var captureWidth = 640
    private var captureHeight = 360
    private var projectionCallback: MediaProjection.Callback? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                stopCapture()
                return START_NOT_STICKY
            }
            ACTION_START -> {
                startForegroundCompat()
                val resultCode = intent.getIntExtra(EXTRA_RESULT_CODE, 0)
                val data = parcelableIntent(intent)
                if (data == null || resultCode == 0) {
                    Log.e(TAG, "Dados de autorização de MediaProjection ausentes")
                    stopCapture()
                    return START_NOT_STICKY
                }
                try {
                    beginCapture(resultCode, data)
                } catch (e: Exception) {
                    Log.e(TAG, "Falha ao iniciar captura", e)
                    stopCapture()
                }
            }
        }
        return START_NOT_STICKY
    }

    @Suppress("DEPRECATION")
    private fun parcelableIntent(source: Intent): Intent? =
        if (Build.VERSION.SDK_INT >= 33) source.getParcelableExtra(EXTRA_RESULT_DATA, Intent::class.java)
        else source.getParcelableExtra(EXTRA_RESULT_DATA)

    private fun startForegroundCompat() {
        val manager = getSystemService(NotificationManager::class.java)
        if (Build.VERSION.SDK_INT >= 26) {
            manager.createNotificationChannel(
                NotificationChannel(CHANNEL_ID, "NULD Capture", NotificationManager.IMPORTANCE_LOW)
            )
        }
        val stopIntent = Intent(this, CaptureService::class.java).apply { action = ACTION_STOP }
        val pending = PendingIntent.getService(
            this, 2, stopIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val notification: Notification = if (Build.VERSION.SDK_INT >= 26) {
            Notification.Builder(this, CHANNEL_ID)
                .setSmallIcon(android.R.drawable.ic_menu_camera)
                .setContentTitle("NULD Capture ativo")
                .setContentText("Enviando H.264 ao Termux em 127.0.0.1:$LOCAL_PORT")
                .setOngoing(true)
                .addAction(android.R.drawable.ic_media_pause, "Parar", pending)
                .build()
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(this)
                .setSmallIcon(android.R.drawable.ic_menu_camera)
                .setContentTitle("NULD Capture ativo")
                .setContentText("Enviando vídeo ao Termux")
                .setOngoing(true)
                .addAction(android.R.drawable.ic_media_pause, "Parar", pending)
                .build()
        }
        if (Build.VERSION.SDK_INT >= 29) {
            startForeground(NOTIFICATION_ID, notification, android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    private fun beginCapture(resultCode: Int, resultData: Intent) {
        if (running.get()) stopCapture()
        val manager = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        projection = manager.getMediaProjection(resultCode, resultData)
            ?: throw IllegalStateException("MediaProjection retornou null")

        val metrics = DisplayMetrics()
        @Suppress("DEPRECATION")
        (getSystemService(Context.WINDOW_SERVICE) as WindowManager).defaultDisplay.getRealMetrics(metrics)
        val sourceW = metrics.widthPixels.coerceAtLeast(2)
        val sourceH = metrics.heightPixels.coerceAtLeast(2)
        val scale = minOf(MAX_WIDTH.toFloat() / sourceW, MAX_HEIGHT.toFloat() / sourceH)
        captureWidth = ((sourceW * scale).toInt().coerceAtLeast(2) / 2) * 2
        captureHeight = ((sourceH * scale).toInt().coerceAtLeast(2) / 2) * 2
        val densityDpi = metrics.densityDpi

        val format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, captureWidth, captureHeight).apply {
            setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
            setInteger(MediaFormat.KEY_BIT_RATE, BITRATE)
            setInteger(MediaFormat.KEY_FRAME_RATE, FPS)
            setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
            if (Build.VERSION.SDK_INT >= 29) setInteger(MediaFormat.KEY_MAX_B_FRAMES, 0)
        }
        encoder = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
        encoder!!.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        inputSurface = encoder!!.createInputSurface()
        encoder!!.start()

        worker = HandlerThread("NULD-MediaProjection").also { it.start() }
        workerHandler = Handler(worker!!.looper)

        projectionCallback = object : MediaProjection.Callback() {
            override fun onStop() {
                Log.i(TAG, "MediaProjection interrompido pelo sistema/usuário")
                stopCapture()
            }
        }
        projection!!.registerCallback(projectionCallback!!, Handler(Looper.getMainLooper()))
        virtualDisplay = projection!!.createVirtualDisplay(
            "NULD Capture Display",
            captureWidth,
            captureHeight,
            densityDpi,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
            inputSurface,
            null,
            workerHandler
        )

        running.set(true)
        workerHandler!!.post { drainEncoder() }
        Log.i(TAG, "Captura ativa: ${captureWidth}x${captureHeight} @ ${FPS}fps")
    }

    private fun drainEncoder() {
        val codec = encoder ?: return
        val info = MediaCodec.BufferInfo()
        var lastConnectAttempt = 0L
        while (running.get()) {
            try {
                if (socket == null && System.currentTimeMillis() - lastConnectAttempt >= 1000L) {
                    lastConnectAttempt = System.currentTimeMillis()
                    connectLocal()
                }
                val index = codec.dequeueOutputBuffer(info, 10_000)
                when {
                    index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                        codecConfig = extractCodecConfig(codec.outputFormat)
                        sendConfigIfConnected()
                    }
                    index >= 0 -> {
                        val output = codec.getOutputBuffer(index)
                        if (output != null && info.size > 0) {
                            output.position(info.offset)
                            output.limit(info.offset + info.size)
                            val bytes = ByteArray(info.size)
                            output.get(bytes)
                            if ((info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0) {
                                codecConfig = toAnnexB(bytes)
                                sendConfigIfConnected()
                            } else {
                                sendBytes(toAnnexB(bytes))
                            }
                        }
                        codec.releaseOutputBuffer(index, false)
                    }
                }
            } catch (e: Exception) {
                Log.w(TAG, "Falha no envio local; tentando reconectar", e)
                closeSocket()
            }
        }
    }

    private fun extractCodecConfig(format: MediaFormat): ByteArray {
        val out = ArrayList<Byte>()
        for (key in listOf("csd-0", "csd-1")) {
            if (format.containsKey(key)) {
                val buffer = format.getByteBuffer(key)?.duplicate() ?: continue
                val bytes = ByteArray(buffer.remaining())
                buffer.get(bytes)
                out.addAll(toAnnexB(bytes).toList())
            }
        }
        return out.toByteArray()
    }

    private fun toAnnexB(input: ByteArray): ByteArray {
        if (input.isEmpty()) return input
        if (hasStartCode(input)) return input
        // Some AVC encoders expose length-prefixed NAL units instead of Annex-B.
        val converted = java.io.ByteArrayOutputStream(input.size + 32)
        var pos = 0
        var valid = true
        while (pos + 4 <= input.size) {
            val n = ((input[pos].toInt() and 0xff) shl 24) or
                    ((input[pos + 1].toInt() and 0xff) shl 16) or
                    ((input[pos + 2].toInt() and 0xff) shl 8) or
                    (input[pos + 3].toInt() and 0xff)
            pos += 4
            if (n <= 0 || pos + n > input.size) { valid = false; break }
            converted.write(byteArrayOf(0, 0, 0, 1))
            converted.write(input, pos, n)
            pos += n
        }
        if (valid && pos == input.size && converted.size() > 0) return converted.toByteArray()
        return byteArrayOf(0, 0, 0, 1) + input
    }

    private fun hasStartCode(data: ByteArray): Boolean {
        for (i in 0 until data.size - 2) {
            if (data[i] == 0.toByte() && data[i + 1] == 0.toByte() &&
                (data[i + 2] == 1.toByte() || (i + 3 < data.size && data[i + 2] == 0.toByte() && data[i + 3] == 1.toByte()))) {
                return true
            }
        }
        return false
    }

    private fun connectLocal() {
        val candidate = Socket()
        try {
            candidate.tcpNoDelay = true
            candidate.keepAlive = true
            candidate.connect(InetSocketAddress(LOCAL_HOST, LOCAL_PORT), 800)
            socket = candidate
            Log.i(TAG, "Conectado ao receptor Termux em $LOCAL_HOST:$LOCAL_PORT")
            sendConfigIfConnected()
        } catch (_: IOException) {
            try { candidate.close() } catch (_: Exception) {}
        }
    }

    private fun sendConfigIfConnected() {
        if (codecConfig.isNotEmpty()) sendBytes(codecConfig)
    }

    private fun sendBytes(bytes: ByteArray) {
        if (bytes.isEmpty()) return
        try {
            socket?.getOutputStream()?.write(bytes)
        } catch (e: Exception) {
            Log.w(TAG, "Conexão com Termux perdida", e)
            closeSocket()
        }
    }

    private fun closeSocket() {
        try { socket?.close() } catch (_: Exception) {}
        socket = null
    }

    private fun stopCapture() {
        if (!running.getAndSet(false) && projection == null && encoder == null) {
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
            return
        }
        closeSocket()
        try { virtualDisplay?.release() } catch (_: Exception) {}
        virtualDisplay = null
        try { projectionCallback?.let { projection?.unregisterCallback(it) } } catch (_: Exception) {}
        projectionCallback = null
        try { projection?.stop() } catch (_: Exception) {}
        projection = null
        try { encoder?.stop() } catch (_: Exception) {}
        try { encoder?.release() } catch (_: Exception) {}
        encoder = null
        try { inputSurface?.release() } catch (_: Exception) {}
        inputSurface = null
        try { worker?.quitSafely() } catch (_: Exception) {}
        worker = null
        workerHandler = null
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onDestroy() {
        stopCapture()
        super.onDestroy()
    }
}
