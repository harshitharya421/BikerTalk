package com.bikertalk

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothServerSocket
import android.bluetooth.BluetoothSocket
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import android.media.audiofx.AcousticEchoCanceler
import android.media.audiofx.AutomaticGainControl
import android.media.audiofx.NoiseSuppressor
import android.graphics.drawable.Icon
import android.os.Binder
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread
import kotlin.math.max
import kotlin.math.sqrt

/**
 * Full-duplex voice link between two phones over Bluetooth Classic (RFCOMM).
 * Works with zero internet / mobile network: the phones talk directly to each other.
 *
 * Rider phone  -> startHost()  (listens)
 * Pillion phone -> startJoin() (connects to the rider's phone)
 *
 * Each phone captures its own wearer's voice (earbud mic if connected, else phone mic),
 * sends it to the other phone, and plays the other person's voice into the earbud.
 */
class IntercomService : Service() {

    enum class State { IDLE, WAITING, CONNECTING, CONNECTED }

    fun interface Listener {
        fun onStatus(state: State, text: String)
    }

    inner class LocalBinder : Binder() {
        val service: IntercomService get() = this@IntercomService
    }

    private val binder = LocalBinder()
    private val main = Handler(Looper.getMainLooper())

    @Volatile var listener: Listener? = null
    @Volatile var state: State = State.IDLE
        private set
    @Volatile var statusText: String = "Not connected"
        private set

    // Live controls (written by UI thread, read by audio threads)
    @Volatile var muted = false
    @Volatile var vox = true
    @Volatile var speakerGain = 2.0f

    @Volatile private var running = false
    private var worker: Thread? = null
    @Volatile private var serverSocket: BluetoothServerSocket? = null
    @Volatile private var socket: BluetoothSocket? = null

    private lateinit var audioManager: AudioManager
    private var wakeLock: PowerManager.WakeLock? = null

    override fun onBind(intent: Intent?): IBinder = binder

    override fun onCreate() {
        super.onCreate()
        audioManager = getSystemService(Context.AUDIO_SERVICE) as AudioManager
        val ch = NotificationChannel(CHANNEL_ID, "Intercom", NotificationManager.IMPORTANCE_LOW)
        (getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager).createNotificationChannel(ch)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                stopSession()
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
            }
            else -> startForegroundCompat()
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        stopSession()
        super.onDestroy()
    }

    // ---------------------------------------------------------------- public API

    fun startHost() = begin { acceptOnce() }

    fun startJoin(address: String) = begin { connectOnce(address) }

    fun stopSession() {
        running = false
        closeQuietly(serverSocket)
        closeQuietly(socket)
        worker?.interrupt()
        try {
            worker?.join(800)
        } catch (_: InterruptedException) {
        }
        worker = null
        releaseAudioRoute()
        wakeLock?.let { if (it.isHeld) it.release() }
        setState(State.IDLE, "Stopped")
    }

    // ---------------------------------------------------------------- connection

    private fun begin(connect: () -> BluetoothSocket) {
        stopSession()
        startForegroundCompat()
        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "BikerTalk:link").apply {
            setReferenceCounted(false)
            acquire(12 * 60 * 60 * 1000L)
        }
        running = true
        worker = thread(name = "bt-link") { linkLoop(connect) }
    }

    private fun linkLoop(connect: () -> BluetoothSocket) {
        while (running) {
            try {
                val s = connect()
                socket = s
                setState(State.CONNECTED, "Connected. Talk normally.")
                runSession(s)
            } catch (_: SecurityException) {
                setState(State.IDLE, "Bluetooth permission missing")
                running = false
            } catch (_: IOException) {
                // fall through to retry
            } catch (_: InterruptedException) {
                // stop requested
            } finally {
                closeQuietly(socket)
                socket = null
            }
            if (running) {
                setState(State.CONNECTING, "Link lost. Reconnecting...")
                try {
                    Thread.sleep(2000)
                } catch (_: InterruptedException) {
                }
            }
        }
    }

    private fun adapter() = (getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager).adapter

    /** Rider side: wait for the pillion's phone. */
    private fun acceptOnce(): BluetoothSocket {
        setState(State.WAITING, "Waiting for pillion to connect...")
        val ss = adapter().listenUsingRfcommWithServiceRecord("BikerTalk", APP_UUID)
        serverSocket = ss
        try {
            return ss.accept()
        } finally {
            closeQuietly(ss)
            serverSocket = null
        }
    }

    /** Pillion side: connect to the rider's phone (must be already paired). */
    private fun connectOnce(address: String): BluetoothSocket {
        val bt = adapter()
        val dev = bt.getRemoteDevice(address)
        val name = try {
            dev.name ?: address
        } catch (_: SecurityException) {
            address
        }
        setState(State.CONNECTING, "Connecting to $name...")
        bt.cancelDiscovery()
        val s = dev.createRfcommSocketToServiceRecord(APP_UUID)
        socket = s // so the finally-block in linkLoop closes it if connect() fails
        s.connect()
        return s
    }

    // ---------------------------------------------------------------- audio session

    private fun runSession(s: BluetoothSocket) {
        routeAudioToHeadset()
        val alive = AtomicBoolean(true)
        val input = s.inputStream
        val output = s.outputStream

        val mic = thread(name = "bt-mic") {
            try {
                captureLoop(output, alive)
            } catch (_: Exception) {
            } finally {
                alive.set(false)
                closeQuietly(s) // unblocks the playback read below
            }
        }
        try {
            playbackLoop(input, alive)
        } finally {
            alive.set(false)
            closeQuietly(s)
            try {
                mic.join(1000)
            } catch (_: InterruptedException) {
            }
        }
    }

    /** Microphone -> µ-law -> Bluetooth socket. */
    private fun captureLoop(output: OutputStream, alive: AtomicBoolean) {
        val minBuf = AudioRecord.getMinBufferSize(
            RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT
        )
        val rec = AudioRecord(
            MediaRecorder.AudioSource.VOICE_COMMUNICATION,
            RATE,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
            max(minBuf, FRAME * 2 * 4)
        )
        if (rec.state != AudioRecord.STATE_INITIALIZED) {
            rec.release()
            throw IOException("Microphone unavailable")
        }
        val fx = ArrayList<android.media.audiofx.AudioEffect>()
        if (NoiseSuppressor.isAvailable()) NoiseSuppressor.create(rec.audioSessionId)?.let { it.enabled = true; fx += it }
        if (AcousticEchoCanceler.isAvailable()) AcousticEchoCanceler.create(rec.audioSessionId)?.let { it.enabled = true; fx += it }
        if (AutomaticGainControl.isAvailable()) AutomaticGainControl.create(rec.audioSessionId)?.let { it.enabled = true; fx += it }

        val pcm = ShortArray(FRAME)
        val enc = ByteArray(FRAME)
        var hang = 0
        try {
            rec.startRecording()
            while (alive.get() && running) {
                var n = 0
                while (n < FRAME) {
                    val r = rec.read(pcm, n, FRAME - n)
                    if (r < 0) throw IOException("Mic read error $r")
                    n += r
                }
                if (muted) {
                    hang = 0
                    continue
                }
                if (vox) {
                    var sum = 0.0
                    for (i in 0 until FRAME) sum += pcm[i].toDouble() * pcm[i]
                    val rms = sqrt(sum / FRAME)
                    if (rms > VOX_THRESHOLD) hang = VOX_HANG_FRAMES else if (hang > 0) hang--
                    if (hang == 0) continue // silence / wind only: send nothing
                }
                for (i in 0 until FRAME) enc[i] = MuLaw.encode(pcm[i].toInt())
                output.write(enc)
                output.flush()
            }
        } finally {
            try {
                rec.stop()
            } catch (_: IllegalStateException) {
            }
            rec.release()
            fx.forEach { it.release() }
        }
    }

    /** Bluetooth socket -> µ-law decode -> earbud. */
    private fun playbackLoop(input: InputStream, alive: AtomicBoolean) {
        val minBuf = AudioTrack.getMinBufferSize(
            RATE, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT
        )
        val track = AudioTrack.Builder()
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build()
            )
            .setAudioFormat(
                AudioFormat.Builder()
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setSampleRate(RATE)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                    .build()
            )
            .setBufferSizeInBytes(max(minBuf, FRAME * 2 * 6))
            .setTransferMode(AudioTrack.MODE_STREAM)
            .setPerformanceMode(AudioTrack.PERFORMANCE_MODE_LOW_LATENCY)
            .build()

        val buf = ByteArray(FRAME)
        val pcm = ShortArray(FRAME)
        try {
            track.play()
            while (alive.get() && running) {
                val n = input.read(buf)
                if (n < 0) break
                val g = speakerGain
                for (i in 0 until n) {
                    val v = (MuLaw.decode(buf[i]) * g).toInt()
                    pcm[i] = v.coerceIn(-32768, 32767).toShort()
                }
                track.write(pcm, 0, n)
            }
        } finally {
            try {
                track.stop()
            } catch (_: IllegalStateException) {
            }
            track.release()
        }
    }

    // ---------------------------------------------------------------- audio routing

    /**
     * Prefer the wearer's Bluetooth earbud / headset for both mic and speaker.
     * If none is connected, Android falls back to the phone's own mic and speaker.
     */
    @Suppress("DEPRECATION")
    private fun routeAudioToHeadset() {
        audioManager.mode = AudioManager.MODE_IN_COMMUNICATION
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val dev = audioManager.availableCommunicationDevices.firstOrNull {
                it.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO ||
                    it.type == AudioDeviceInfo.TYPE_BLE_HEADSET
            }
            if (dev != null) audioManager.setCommunicationDevice(dev)
        } else {
            audioManager.startBluetoothSco()
            audioManager.isBluetoothScoOn = true
        }
    }

    @Suppress("DEPRECATION")
    private fun releaseAudioRoute() {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                audioManager.clearCommunicationDevice()
            } else {
                audioManager.isBluetoothScoOn = false
                audioManager.stopBluetoothSco()
            }
            audioManager.mode = AudioManager.MODE_NORMAL
        } catch (_: Exception) {
        }
    }

    // ---------------------------------------------------------------- helpers

    private fun setState(s: State, text: String) {
        state = s
        statusText = text
        main.post { listener?.onStatus(s, text) }
    }

    private fun closeQuietly(c: java.io.Closeable?) {
        try {
            c?.close()
        } catch (_: IOException) {
        }
    }

    private fun startForegroundCompat() {
        val openApp = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val stop = PendingIntent.getService(
            this, 1, Intent(this, IntercomService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE
        )
        val n = Notification.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setContentTitle("BikerTalk intercom running")
            .setContentText("Tap to open")
            .setContentIntent(openApp)
            .addAction(
                Notification.Action.Builder(
                    Icon.createWithResource(this, android.R.drawable.ic_menu_close_clear_cancel),
                    "Stop",
                    stop
                ).build()
            )
            .setOngoing(true)
            .build()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(
                NOTIF_ID, n,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE or
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE
            )
        } else {
            startForeground(NOTIF_ID, n)
        }
    }

    companion object {
        const val ACTION_START = "com.bikertalk.START"
        const val ACTION_STOP = "com.bikertalk.STOP"
        private const val CHANNEL_ID = "bikertalk"
        private const val NOTIF_ID = 1

        /** Both phones must use the same UUID. */
        val APP_UUID: UUID = UUID.fromString("8c1a1f3e-5b7d-4f0e-9a52-3d2c7b6e4a10")

        private const val RATE = 16000        // 16 kHz speech
        private const val FRAME = 320         // 20 ms per packet
        private const val VOX_THRESHOLD = 450.0
        private const val VOX_HANG_FRAMES = 15 // keep sending 300 ms after speech ends
    }
}
