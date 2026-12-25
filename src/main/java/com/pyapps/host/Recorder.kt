package com.pyapps.host

import android.Manifest
import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.Point
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioPlaybackCaptureConfiguration
import android.media.AudioRecord
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import android.media.MediaMuxer
import android.media.MediaRecorder
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionConfig
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.os.Process
import android.os.VibrationEffect
import android.os.Vibrator
import android.provider.DocumentsContract
import android.view.Display
import android.view.Gravity
import android.view.MotionEvent
import android.view.Surface
import android.view.View
import android.view.ViewConfiguration
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.abs
import kotlin.math.log10

private const val RATE = 48000

/** Screen video presets: short side in pixels, frames per second, bits per second. */
private class Video(val side: Int, val fps: Int, val bitrate: Int)

private val VIDEO = mapOf(
    "tiny" to Video(360, 10, 200_000),
    "low" to Video(480, 15, 600_000),
    "medium" to Video(720, 30, 2_500_000),
    "high" to Video(1080, 30, 6_000_000)
)

/** Shared state and the single entry point used by AndroidNative.recorder(action, arg). */
object Recorder {
    val main = Handler(Looper.getMainLooper())

    @Volatile var phase = "idle"          // idle, arming, recording, paused, saving
    @Volatile var samples = 0L
    @Volatile var limitSec = 0
    @Volatile var micLevel = 0f
    @Volatile var appLevel = 0f
    @Volatile var appHeard = false
    @Volatile var micSilenced = false
    @Volatile var audioMode = "normal"
    @Volatile var silencedSec = 0.0
    @Volatile var hitCommMode = false
    @Volatile var internalOn = false
    @Volatile var micOn = false
    @Volatile var error = ""
    @Volatile var notice = ""
    @Volatile var engine: RecEngine? = null

    fun prefs(c: Context) = c.applicationContext.getSharedPreferences("recorder", Context.MODE_PRIVATE)
    fun bubbleDp(c: Context) = prefs(c).getInt("bubble", 68)
    fun source(c: Context) = prefs(c).getString("source", "both") ?: "both"
    fun video(c: Context) = prefs(c).getString("video", "low") ?: "low"
    fun isRecording(name: String) = name.endsWith(".m4a") || name.endsWith(".mp4")
    fun mime(name: String) = if (name.endsWith(".mp4")) "video/mp4" else "audio/mp4"
    fun privateDir(c: Context): File =
        File(c.getExternalFilesDir(Environment.DIRECTORY_MUSIC) ?: c.filesDir, "recorder").apply { mkdirs() }

    fun folder(c: Context): Uri? {
        val saved = prefs(c).getString("folder", null) ?: return null
        val uri = Uri.parse(saved)
        return if (c.contentResolver.persistedUriPermissions.any { it.uri == uri && it.isWritePermission }) uri else null
    }

    fun elapsedSec(): Long = samples / RATE

    fun handle(ctx: Context, action: String, arg: String): String {
        val c = ctx.applicationContext
        return try {
            when (action) {
                "state" -> state(c)
                "set" -> { applySettings(c, JSONObject(arg)); state(c) }
                "start" -> { start(c); state(c) }
                "stop" -> { stop(c); state(c) }
                "pause" -> { togglePause(); state(c) }
                "pickFolder" -> { launchProxy(c, "folder"); ok() }
                "bubbleShow" -> { main.post { Bubble.show() }; ok() }
                "bubbleHide" -> { main.post { if (phase == "idle") Bubble.hide() }; ok() }
                "list" -> list(c)
                "play" -> { open(c, Uri.parse(arg), false); ok() }
                "share" -> { open(c, Uri.parse(arg), true); ok() }
                "delete" -> {
                    val done = DocumentsContract.deleteDocument(c.contentResolver, Uri.parse(arg))
                    JSONObject().put("ok", done).toString()
                }
                else -> JSONObject().put("ok", false).put("error", "Unknown action $action").toString()
            }
        } catch (e: Exception) {
            JSONObject().put("ok", false).put("error", e.message ?: e.javaClass.simpleName).toString()
        }
    }

    private fun ok() = JSONObject().put("ok", true).toString()

    private fun state(c: Context): String {
        val tree = folder(c)
        val p = prefs(c)
        return JSONObject()
            .put("ok", true)
            .put("phase", phase)
            .put("elapsed", samples.toDouble() / RATE)
            .put("limit", if (phase == "idle") p.getInt("limit", 0) else limitSec)
            .put("mic", micLevel.toDouble())
            .put("app", appLevel.toDouble())
            .put("appHeard", appHeard)
            .put("micOn", micOn)
            .put("internalOn", internalOn)
            .put("micSilenced", micSilenced)
            .put("audioMode", audioMode)
            .put("silencedSec", silencedSec)
            .put("a11y", PyAccessibilityService.instance != null)
            .put("sdk", Build.VERSION.SDK_INT)
            .put("folder", tree?.let { DocumentsContract.getTreeDocumentId(it).substringAfter(':').ifBlank { "Storage root" } } ?: "")
            .put("bubbleShown", Bubble.isShowing())
            .put("error", error)
            .put("notice", notice)
            .put("settings", JSONObject()
                .put("bubble", bubbleDp(c))
                .put("limit", p.getInt("limit", 0))
                .put("source", source(c))
                .put("video", video(c))
                .put("micVol", p.getInt("micVol", 100))
                .put("appVol", p.getInt("appVol", 100))
                .put("kbps", p.getInt("kbps", 128))
                .put("haptic", p.getBoolean("haptic", true))
                .put("leveler", p.getBoolean("leveler", true)))
            .toString()
    }

    private fun applySettings(c: Context, j: JSONObject) {
        val e = prefs(c).edit()
        if (j.has("bubble")) e.putInt("bubble", j.getInt("bubble").coerceIn(48, 120))
        if (j.has("limit")) e.putInt("limit", j.getInt("limit").coerceIn(0, 6 * 3600))
        if (j.has("source")) e.putString("source", j.getString("source"))
        if (j.has("video")) e.putString("video", j.getString("video"))
        if (j.has("micVol")) e.putInt("micVol", j.getInt("micVol").coerceIn(50, 300))
        if (j.has("appVol")) e.putInt("appVol", j.getInt("appVol").coerceIn(50, 300))
        if (j.has("kbps")) e.putInt("kbps", j.getInt("kbps").coerceIn(32, 192))
        if (j.has("haptic")) e.putBoolean("haptic", j.getBoolean("haptic"))
        if (j.has("leveler")) e.putBoolean("leveler", j.getBoolean("leveler"))
        e.apply()
        if (j.has("limit") && phase != "idle") limitSec = j.getInt("limit").coerceIn(0, 6 * 3600)
        if (j.has("bubble")) main.post { Bubble.resize() }
    }

    fun start(c: Context) {
        if (phase != "idle") return
        phase = "arming"
        error = ""
        notice = ""
        audioMode = "normal"
        silencedSec = 0.0
        hitCommMode = false
        micSilenced = false
        samples = 0
        limitSec = prefs(c).getInt("limit", 0)
        main.post { Bubble.show() }
        launchProxy(c, "record")
    }

    fun stop(c: Context) {
        val running = engine
        if (running != null) running.requestStop()
        else if (phase == "arming") {
            phase = "idle"
            main.post { Bubble.refresh() }
        }
    }

    fun togglePause() {
        when (phase) {
            "recording" -> phase = "paused"
            "paused" -> phase = "recording"
        }
        main.post { Bubble.refresh() }
    }

    fun fail(c: Context, message: String) {
        phase = "idle"
        error = message
        main.post {
            Toast.makeText(c.applicationContext, message, Toast.LENGTH_LONG).show()
            Bubble.refresh()
        }
    }

    fun buzz(c: Context, ms: Long) {
        if (!prefs(c).getBoolean("haptic", true)) return
        try {
            val v = c.getSystemService(Context.VIBRATOR_SERVICE) as Vibrator
            v.vibrate(VibrationEffect.createOneShot(ms, VibrationEffect.DEFAULT_AMPLITUDE))
        } catch (_: Exception) {}
    }

    fun buzzWarn(c: Context) {
        if (!prefs(c).getBoolean("haptic", true)) return
        try {
            val v = c.getSystemService(Context.VIBRATOR_SERVICE) as Vibrator
            v.vibrate(VibrationEffect.createWaveform(longArrayOf(0, 120, 80, 120), -1))
        } catch (_: Exception) {}
    }

    fun launchProxy(c: Context, what: String) {
        main.post {
            try {
                // The accessibility service context is allowed to open activities from the background.
                val from: Context = PyAccessibilityService.instance ?: c
                from.startActivity(
                    Intent(from, RecProxyActivity::class.java)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                        .putExtra("what", what)
                )
            } catch (e: Exception) {
                fail(c, "Could not open the permission screen: ${e.message}")
            }
        }
    }

    /** Copies finished recordings from app storage into the chosen folder. */
    fun moveToFolder(c: Context, file: File): Boolean {
        val tree = folder(c) ?: return false
        var target: Uri? = null
        return try {
            val parent = DocumentsContract.buildDocumentUriUsingTree(tree, DocumentsContract.getTreeDocumentId(tree))
            target = DocumentsContract.createDocument(c.contentResolver, parent, mime(file.name), file.name)
            c.contentResolver.openOutputStream(target!!)!!.use { out -> file.inputStream().use { it.copyTo(out) } }
            file.delete()
            true
        } catch (_: Exception) {
            target?.let { try { DocumentsContract.deleteDocument(c.contentResolver, it) } catch (_: Exception) {} }
            false
        }
    }

    private fun playable(f: File): Boolean {
        val r = MediaMetadataRetriever()
        return try {
            r.setDataSource(f.absolutePath)
            r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION) != null
        } catch (_: Exception) {
            false
        } finally {
            try { r.release() } catch (_: Exception) {}
        }
    }

    fun movePending(c: Context) {
        val busy = engine?.file
        privateDir(c).listFiles()?.forEach {
            if (it != busy && isRecording(it.name) && playable(it)) moveToFolder(c, it)
        }
    }

    private fun list(c: Context): String {
        val items = ArrayList<JSONObject>()
        val tree = folder(c)
        if (tree != null) {
            val children = DocumentsContract.buildChildDocumentsUriUsingTree(tree, DocumentsContract.getTreeDocumentId(tree))
            c.contentResolver.query(
                children,
                arrayOf(
                    DocumentsContract.Document.COLUMN_DOCUMENT_ID,
                    DocumentsContract.Document.COLUMN_DISPLAY_NAME,
                    DocumentsContract.Document.COLUMN_SIZE,
                    DocumentsContract.Document.COLUMN_LAST_MODIFIED
                ), null, null, null
            )?.use { cur ->
                while (cur.moveToNext()) {
                    val name = cur.getString(1) ?: continue
                    if (!name.startsWith("Rec_") || !isRecording(name)) continue
                    items.add(JSONObject()
                        .put("id", DocumentsContract.buildDocumentUriUsingTree(tree, cur.getString(0)).toString())
                        .put("name", name).put("size", cur.getLong(2)).put("time", cur.getLong(3)).put("pending", false))
                }
            }
        }
        val busy = engine?.file
        privateDir(c).listFiles()?.filter { it != busy && isRecording(it.name) }?.forEach {
            items.add(JSONObject().put("id", "").put("name", it.name).put("size", it.length())
                .put("time", it.lastModified()).put("pending", true))
        }
        items.sortByDescending { it.getLong("time") }
        return JSONObject().put("ok", true).put("items", JSONArray(items.take(100))).toString()
    }

    private fun open(c: Context, uri: Uri, share: Boolean) {
        val type = c.contentResolver.getType(uri) ?: "video/mp4"
        val intent = if (share) {
            val send = Intent(Intent.ACTION_SEND).setType(type).putExtra(Intent.EXTRA_STREAM, uri)
            send.clipData = ClipData.newRawUri("recording", uri)
            send.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            Intent.createChooser(send, "Share recording")
        } else {
            Intent(Intent.ACTION_VIEW).setDataAndType(uri, type)
        }
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_GRANT_READ_URI_PERMISSION)
        main.post {
            try { c.startActivity(intent) } catch (_: Exception) {
                Toast.makeText(c, "No app can open this recording", Toast.LENGTH_SHORT).show()
            }
        }
    }
}

/** Invisible activity: runtime permissions, screen-audio consent and the folder picker. */
class RecProxyActivity : Activity() {
    private var what = ""
    private var handled = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        what = intent.getStringExtra("what") ?: ""
        if (savedInstanceState != null) return
        if (what == "folder") {
            startActivityForResult(
                Intent(Intent.ACTION_OPEN_DOCUMENT_TREE).addFlags(
                    Intent.FLAG_GRANT_READ_URI_PERMISSION or
                        Intent.FLAG_GRANT_WRITE_URI_PERMISSION or
                        Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION
                ), 3
            )
            return
        }
        val need = ArrayList<String>()
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            need.add(Manifest.permission.RECORD_AUDIO)
            if (Build.VERSION.SDK_INT >= 33) need.add(Manifest.permission.POST_NOTIFICATIONS)
        }
        if (need.isEmpty()) askProjection() else requestPermissions(need.toTypedArray(), 1)
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) askProjection()
        else done("Microphone permission was declined")
    }

    private fun askProjection() {
        val phoneSound = Recorder.source(this) != "mic"
        if (!phoneSound && Recorder.video(this) == "off") { launchService(0, null); return }
        if (phoneSound && Build.VERSION.SDK_INT < 29) { done("Phone audio needs Android 10 or newer. Choose Voice only."); return }
        val mpm = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        val ask = if (Build.VERSION.SDK_INT >= 34) {
            // Whole display: single-app sharing would capture only that app's sound.
            mpm.createScreenCaptureIntent(MediaProjectionConfig.createConfigForDefaultDisplay())
        } else mpm.createScreenCaptureIntent()
        startActivityForResult(ask, 2)
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        if (requestCode == 2) {
            if (resultCode == RESULT_OK && data != null) launchService(resultCode, data)
            else done("Screen sharing was declined, so nothing was recorded")
        } else if (requestCode == 3) {
            val uri = data?.data
            if (resultCode == RESULT_OK && uri != null) {
                contentResolver.takePersistableUriPermission(
                    uri, Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
                )
                Recorder.prefs(this).edit().putString("folder", uri.toString()).apply()
                val app = applicationContext
                Thread { Recorder.movePending(app) }.start()
            }
            handled = true
            finish()
        }
    }

    private fun launchService(code: Int, data: Intent?) {
        try {
            val i = Intent(this, RecService::class.java).setAction("start").putExtra("code", code)
            if (data != null) i.putExtra("data", data)
            startForegroundService(i)
            handled = true
            finish()
        } catch (e: Exception) {
            done("Could not start recording: ${e.message}")
        }
    }

    private fun done(message: String) {
        handled = true
        Recorder.fail(this, message)
        finish()
    }

    override fun onDestroy() {
        if (isFinishing && !handled && what == "record" && Recorder.phase == "arming") {
            Recorder.phase = "idle"
            Recorder.main.post { Bubble.refresh() }
        }
        super.onDestroy()
    }
}

class RecService : Service() {
    private var projection: MediaProjection? = null
    private var wake: PowerManager.WakeLock? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            "stop" -> Recorder.stop(this)
            "start" -> begin(intent)
        }
        if (Recorder.engine == null) stopSelf()
        return START_NOT_STICKY
    }

    private fun begin(intent: Intent) {
        if (Recorder.engine != null) return
        try {
            val code = intent.getIntExtra("code", 0)
            @Suppress("DEPRECATION")
            val data: Intent? = intent.getParcelableExtra("data")
            var type = 0
            if (Build.VERSION.SDK_INT >= 30) type = type or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
            if (Build.VERSION.SDK_INT >= 29 && data != null) {
                type = type or ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
            }
            val notif = notification()
            if (Build.VERSION.SDK_INT >= 29) startForeground(71, notif, type) else startForeground(71, notif)

            if (data != null) {
                val mpm = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
                projection = mpm.getMediaProjection(code, data)
                projection?.registerCallback(object : MediaProjection.Callback() {
                    override fun onStop() {
                        Recorder.engine?.dropInternal = true
                    }
                }, Recorder.main)
            }
            wake = (getSystemService(Context.POWER_SERVICE) as PowerManager)
                .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "pyapps:rec")
                .apply { acquire(7 * 3600 * 1000L) }

            val stamp = SimpleDateFormat("yyyy-MM-dd_HH-mm-ss", Locale.US).format(Date())
            val ext = if (projection != null && Recorder.video(this) != "off") "mp4" else "m4a"
            val engine = RecEngine(applicationContext, projection, File(Recorder.privateDir(this), "Rec_$stamp.$ext")) {
                Recorder.main.post { finishUp() }
            }
            engine.open()
            Recorder.engine = engine
            Recorder.phase = "recording"
            engine.start()
            Recorder.buzz(this, 40)
            Recorder.main.post { Bubble.show() }
        } catch (e: Exception) {
            Recorder.fail(this, "Recording failed to start: ${e.message}")
            cleanup()
            stopSelf()
        }
    }

    private fun notification(): Notification {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.createNotificationChannel(
            NotificationChannel("recorder", "Recording", NotificationManager.IMPORTANCE_LOW)
        )
        val stop = PendingIntent.getService(
            this, 1, Intent(this, RecService::class.java).setAction("stop"),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        return Notification.Builder(this, "recorder")
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setContentTitle("Recording")
            .setContentText("Tap End to stop and save")
            .setOngoing(true)
            .setUsesChronometer(true)
            .addAction(Notification.Action.Builder(null, "End", stop).build())
            .build()
    }

    private fun cleanup() {
        try { projection?.stop() } catch (_: Exception) {}
        projection = null
        try { if (wake?.isHeld == true) wake?.release() } catch (_: Exception) {}
        wake = null
    }

    private fun finishUp() {
        cleanup()
        Recorder.engine = null
        Recorder.phase = "idle"
        Recorder.buzz(this, 120)
        Bubble.refresh()
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onDestroy() {
        Recorder.engine?.requestStop()
        cleanup()
        super.onDestroy()
    }
}

/** Mixes mic and phone audio to mono AAC; optionally adds the screen as H.264 (.mp4). */
class RecEngine(
    private val context: Context,
    private val projection: MediaProjection?,
    val file: File,
    private val onDone: () -> Unit
) : Thread("recorder") {
    @Volatile private var stopping = false
    @Volatile var dropInternal = false

    private var mic: AudioRecord? = null
    private var inner: AudioRecord? = null
    private var codec: MediaCodec? = null
    private var muxer: MediaMuxer? = null
    private var track = -1
    private val info = MediaCodec.BufferInfo()

    private class Sample(val video: Boolean, val data: java.nio.ByteBuffer, val info: MediaCodec.BufferInfo)

    private var videoCodec: MediaCodec? = null
    private var display: VirtualDisplay? = null
    private var surface: Surface? = null
    private var videoTrack = -1
    private var muxing = false
    private val early = ArrayList<Sample>()   // samples that arrive before both tracks exist
    private var startUs = 0L
    private var pausedUs = 0L
    private var pausedAtUs = 0L
    private var lastVideoUs = -1L
    private val videoInfo = MediaCodec.BufferInfo()

    private fun nowUs() = System.nanoTime() / 1000

    fun requestStop() {
        stopping = true
        if (Recorder.phase == "recording" || Recorder.phase == "paused") Recorder.phase = "saving"
    }

    private fun format() = AudioFormat.Builder()
        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
        .setSampleRate(RATE)
        .setChannelMask(AudioFormat.CHANNEL_IN_MONO)
        .build()

    private fun bufferBytes() = maxOf(
        AudioRecord.getMinBufferSize(RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT) * 4,
        RATE
    )

    fun open() {
        try {
            if (Recorder.source(context) != "internal") {
                val b = AudioRecord.Builder()
                    .setAudioSource(MediaRecorder.AudioSource.VOICE_RECOGNITION)
                    .setAudioFormat(format())
                    .setBufferSizeInBytes(bufferBytes())
                // Not privacy sensitive, so a voice assistant can keep the mic at the same time.
                if (Build.VERSION.SDK_INT >= 30) b.setPrivacySensitive(false)
                mic = b.build()
            }
            if (projection != null && Build.VERSION.SDK_INT >= 29 && Recorder.source(context) != "mic") {
                val config = AudioPlaybackCaptureConfiguration.Builder(projection)
                    .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
                    .addMatchingUsage(AudioAttributes.USAGE_GAME)
                    .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN)
                    .build()
                inner = AudioRecord.Builder()
                    .setAudioPlaybackCaptureConfig(config)
                    .setAudioFormat(format())
                    .setBufferSizeInBytes(bufferBytes())
                    .build()
            }
            check(mic != null || inner != null) { "No audio source available" }
            val kbps = Recorder.prefs(context).getInt("kbps", 128)
            val fmt = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, RATE, 1).apply {
                setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
                setInteger(MediaFormat.KEY_BIT_RATE, kbps * 1000)
                setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 16384)
            }
            codec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC).apply {
                configure(fmt, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                start()
            }
            muxer = MediaMuxer(file.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            if (file.name.endsWith(".mp4")) openVideo()
            mic?.startRecording()
            inner?.startRecording()
            check(mic == null || mic!!.recordingState == AudioRecord.RECORDSTATE_RECORDING) { "Microphone is unavailable" }
        } catch (e: Exception) {
            releaseAll()
            file.delete()
            throw e
        }
        Recorder.micOn = mic != null
        Recorder.internalOn = inner != null
        Recorder.micSilenced = false
        Recorder.appHeard = false
    }

    override fun run() {
        Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
        val n = 1024
        val micBuf = ShortArray(n)
        val appBuf = ShortArray(n)
        val mix = ShortArray(n)
        val fifo = ShortArray(RATE / 2)   // holds phone audio until the mic clock consumes it
        var fill = 0
        val tmp = ShortArray(4096)
        var chunks = 0
        var failure = ""
        val p = Recorder.prefs(context)
        val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
        var wasSilenced = false
        var lastWarnMs = 0L
        var env = 0f
        var currentGain = 1f
        try {
            while (!stopping) {
                if (dropInternal && videoCodec != null) {
                    Recorder.notice = "Android ended screen sharing (this happens on lock)."
                    break
                }
                if (dropInternal && inner != null) {
                    releaseRecord(inner)
                    inner = null
                    Recorder.internalOn = false
                    Recorder.appLevel = 0f
                    Recorder.notice = "Android ended screen sharing (this happens on lock), so only the mic was recorded after that."
                    if (mic == null) break
                }
                var got = 0
                var appCount = 0
                val m = mic
                if (m != null) {
                    got = m.read(micBuf, 0, n)
                    if (got < 0) error("Microphone read error $got")
                    inner?.let { rec ->
                        while (true) {
                            val r = rec.read(tmp, 0, tmp.size, AudioRecord.READ_NON_BLOCKING)
                            if (r <= 0) break
                            if (fill + r > fifo.size) {
                                val drop = fill + r - fifo.size
                                System.arraycopy(fifo, drop, fifo, 0, fill - drop)
                                fill -= drop
                            }
                            System.arraycopy(tmp, 0, fifo, fill, r)
                            fill += r
                        }
                        appCount = minOf(fill, got)
                        System.arraycopy(fifo, 0, appBuf, 0, appCount)
                        System.arraycopy(fifo, appCount, fifo, 0, fill - appCount)
                        fill -= appCount
                    }
                } else {
                    got = inner!!.read(appBuf, 0, n)
                    if (got < 0) error("Phone audio read error $got")
                    appCount = got
                }
                if (got == 0) continue

                val micGain = p.getInt("micVol", 100) / 100f
                val appGain = p.getInt("appVol", 100) / 100f
                val levelerOn = p.getBoolean("leveler", true)
                var micPeak = 0
                var appPeak = 0
                var rmsSumSq = 0.0
                for (i in 0 until got) {
                    val a = if (m != null) micBuf[i].toInt() else 0
                    val b = if (i < appCount) appBuf[i].toInt() else 0
                    micPeak = maxOf(micPeak, abs(a))
                    appPeak = maxOf(appPeak, abs(b))
                    if (m != null) {
                        val nm = a.toDouble() * micGain.toDouble() / 32768.0
                        rmsSumSq += nm * nm
                    }
                }
                var targetGain = 1f
                if (levelerOn && m != null) {
                    val rms = if (got > 0) Math.sqrt(rmsSumSq / got.toDouble()).toFloat() else 0f
                    if (!java.lang.Float.isNaN(env) && !java.lang.Float.isInfinite(env)) {
                        // 20 ms attack, 375 ms release envelope follower.
                        val dtSec = got.toDouble() / RATE.toDouble()
                        val attackCoeff = (1.0 - Math.exp(-dtSec / 0.020)).toFloat().coerceIn(0f, 1f)
                        val releaseCoeff = (1.0 - Math.exp(-dtSec / 0.375)).toFloat().coerceIn(0f, 1f)
                        env += (if (rms > env) attackCoeff else releaseCoeff) * (rms - env)
                    } else {
                        env = 0f
                    }
                    if (java.lang.Float.isNaN(env) || java.lang.Float.isInfinite(env) || env < 0f) env = 0f
                    if (env > 0.006f) {
                        val desired = (0.20f / env).coerceIn(0.25f, 5.0f)
                        val gate = if (env >= 0.025f) 1f else ((env - 0.006f) / (0.025f - 0.006f)).coerceIn(0f, 1f)
                        targetGain = (1f + (desired - 1f) * gate).coerceIn(0.25f, 5.0f)
                    }
                    if (java.lang.Float.isNaN(targetGain) || java.lang.Float.isInfinite(targetGain)) targetGain = 1f
                } else {
                    env = 0f
                }
                if (java.lang.Float.isNaN(currentGain) || java.lang.Float.isInfinite(currentGain)) currentGain = 1f
                val startGain = currentGain
                for (i in 0 until got) {
                    val a = if (m != null) micBuf[i].toInt() else 0
                    val b = if (i < appCount) appBuf[i].toInt() else 0
                    val frac = if (got > 1) (i + 1).toFloat() / got.toFloat() else 1f
                    val sampleGain = startGain + (targetGain - startGain) * frac
                    var mixed = a.toFloat() * micGain * sampleGain + b.toFloat() * appGain
                    if (java.lang.Float.isNaN(mixed) || java.lang.Float.isInfinite(mixed)) mixed = 0f
                    val x = mixed / 32767f
                    val ax = abs(x)
                    val y = when {
                        ax <= 0.85f -> x
                        else -> (if (x < 0f) -1f else 1f) * (0.85f + 0.15f * Math.tanh(((ax - 0.85f) / 0.15f).toDouble()).toFloat())
                    }
                    mix[i] = (y * 32767f).toInt().coerceIn(-32768, 32767).toShort()
                }
                currentGain = targetGain
                Recorder.micLevel = level(micPeak)
                Recorder.appLevel = level(appPeak)
                if (appPeak > 200) Recorder.appHeard = true

                if (++chunks % 10 == 0) {
                    if (Build.VERSION.SDK_INT >= 29 && mic != null) {
                        Recorder.micSilenced = mic?.activeRecordingConfiguration?.isClientSilenced == true
                    }
                    audioManager?.let { am ->
                        Recorder.audioMode = when (am.mode) {
                            AudioManager.MODE_NORMAL -> "normal"
                            AudioManager.MODE_RINGTONE -> "ringtone"
                            AudioManager.MODE_IN_CALL -> "call"
                            AudioManager.MODE_IN_COMMUNICATION -> "communication"
                            else -> "other"
                        }
                        if (Recorder.phase == "recording" && (Recorder.audioMode == "communication" || Recorder.audioMode == "call")) {
                            Recorder.hitCommMode = true
                        }
                    }
                }
                if (Recorder.phase == "recording" && Recorder.micSilenced) {
                    Recorder.silencedSec += got.toDouble() / RATE
                }
                if (Recorder.phase == "recording" && Recorder.micSilenced && (!wasSilenced || System.currentTimeMillis() - lastWarnMs > 10_000)) {
                    Recorder.buzzWarn(context)
                    lastWarnMs = System.currentTimeMillis()
                }
                wasSilenced = Recorder.micSilenced
                if (startUs == 0L) startUs = nowUs() - got * 1_000_000L / RATE
                val paused = Recorder.phase == "paused"
                followPause(paused)
                drainVideo(false)
                if (paused) continue

                encode(mix, got)
                Recorder.samples += got
                val limit = Recorder.limitSec
                if (limit > 0 && Recorder.samples >= limit.toLong() * RATE) requestStop()
                if (file.parentFile!!.usableSpace < 20L * 1024 * 1024) {
                    Recorder.notice = "Stopped: storage is almost full."
                    requestStop()
                }
            }
        } catch (e: Exception) {
            failure = e.message ?: "Recording error"
        }
        Recorder.phase = "saving"
        var finished = false
        try {
            finish()
            finished = Recorder.samples > 0
        } catch (e: Exception) {
            if (failure.isEmpty()) failure = "Could not finalise the file: ${e.message}"
        }
        releaseAll()
        Recorder.micLevel = 0f
        Recorder.appLevel = 0f
        Recorder.audioMode = "normal"

        val message = when {
            !finished -> { file.delete(); "Nothing was recorded" }
            Recorder.moveToFolder(context, file) -> "Saved ${file.name}"
            else -> "Kept inside the app. Choose a folder and it will be moved there."
        }.let { if (Recorder.notice.isEmpty()) it else "${Recorder.notice} $it" }
            .let { base ->
                if (Recorder.silencedSec >= 1.0) {
                    val extra = if (Recorder.hitCommMode) " Another app used call mode (MODE_IN_COMMUNICATION) and locked the mic." else ""
                    "$base Mic was muted by Android for ${Recorder.silencedSec.toInt()} seconds.$extra"
                } else base
            }
        Recorder.error = failure
        Recorder.notice = message
        Recorder.main.post { Toast.makeText(context, if (failure.isEmpty()) message else failure, Toast.LENGTH_SHORT).show() }
        onDone()
    }

    private fun level(peak: Int): Float =
        if (peak <= 0) 0f else ((20f * log10(peak / 32768f) + 54f) / 54f).coerceIn(0f, 1f)

    private fun encode(pcm: ShortArray, count: Int) {
        val c = codec!!
        var offset = 0
        var tries = 0
        while (offset < count) {
            val index = c.dequeueInputBuffer(10_000)
            if (index >= 0) {
                val buf = c.getInputBuffer(index)!!
                buf.clear()
                val take = minOf(count - offset, buf.remaining() / 2)
                buf.order(java.nio.ByteOrder.nativeOrder()).asShortBuffer().put(pcm, offset, take)
                val pts = (Recorder.samples + offset) * 1_000_000L / RATE
                c.queueInputBuffer(index, 0, take * 2, pts, 0)
                offset += take
            } else if (++tries > 200) error("Audio encoder stalled")
            drain(false)
        }
    }

    private fun drain(end: Boolean) {
        val c = codec!!
        var idle = 0
        while (true) {
            val index = c.dequeueOutputBuffer(info, if (end) 10_000L else 0L)
            if (index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                track = muxer!!.addTrack(c.outputFormat)
                startMuxer()
            } else if (index >= 0) {
                val buf = c.getOutputBuffer(index)!!
                val config = info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0
                if (!config && info.size > 0) write(false, buf, info)
                c.releaseOutputBuffer(index, false)
                if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) return
            } else if (!end || ++idle > 100) {
                return
            }
        }
    }

    private fun finish() {
        val c = codec ?: return
        val index = c.dequeueInputBuffer(1_000_000)
        if (index >= 0) {
            c.queueInputBuffer(index, 0, 0, Recorder.samples * 1_000_000L / RATE, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
        }
        drain(true)
        finishVideo()
        check(muxing) { "No video frames were captured" }
        muxer!!.stop()
    }

    private fun screenSize(): Pair<Int, Int> {
        val wm = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
        val display = (context.getSystemService(Context.DISPLAY_SERVICE) as DisplayManager)
            .getDisplay(Display.DEFAULT_DISPLAY)
        val size = Point()
        @Suppress("DEPRECATION")
        if (display != null) display.getRealSize(size) else wm.defaultDisplay.getRealSize(size)
        return size.x to size.y
    }

    private fun openVideo() {
        val preset = VIDEO[Recorder.video(context)] ?: VIDEO.getValue("low")
        val (sw, sh) = screenSize()
        val scale = minOf(1f, preset.side.toFloat() / minOf(sw, sh))
        // Multiples of 16 are accepted by every hardware encoder.
        val w = ((sw * scale).toInt() / 16) * 16
        val h = ((sh * scale).toInt() / 16) * 16
        val fmt = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, w, h).apply {
            setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
            setInteger(MediaFormat.KEY_BIT_RATE, preset.bitrate)
            setInteger(MediaFormat.KEY_FRAME_RATE, preset.fps)
            setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 2)
            setLong(MediaFormat.KEY_REPEAT_PREVIOUS_FRAME_AFTER, 1_000_000L / preset.fps)
            if (Build.VERSION.SDK_INT >= 29) setFloat(MediaFormat.KEY_MAX_FPS_TO_ENCODER, preset.fps.toFloat())
        }
        val c = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
        videoCodec = c
        c.configure(fmt, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        surface = c.createInputSurface()
        c.start()
        display = projection!!.createVirtualDisplay(
            "pyapps-rec", w, h, context.resources.displayMetrics.densityDpi,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, surface, null, Recorder.main
        )
    }

    /** Suspends the video encoder while paused and keeps both tracks on the same clock. */
    private fun followPause(paused: Boolean) {
        if (paused == (pausedAtUs != 0L)) return
        val params = Bundle()
        if (paused) {
            pausedAtUs = nowUs()
            params.putInt(MediaCodec.PARAMETER_KEY_SUSPEND, 1)
        } else {
            pausedUs += nowUs() - pausedAtUs
            pausedAtUs = 0L
            params.putInt(MediaCodec.PARAMETER_KEY_SUSPEND, 0)
            params.putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0)
        }
        videoCodec?.setParameters(params)
    }

    private fun startMuxer() {
        if (muxing || track < 0 || (videoCodec != null && videoTrack < 0)) return
        muxer!!.start()
        muxing = true
        early.forEach { muxer!!.writeSampleData(if (it.video) videoTrack else track, it.data, it.info) }
        early.clear()
    }

    private fun write(video: Boolean, buf: java.nio.ByteBuffer, meta: MediaCodec.BufferInfo) {
        buf.position(meta.offset)
        buf.limit(meta.offset + meta.size)
        if (muxing) {
            muxer!!.writeSampleData(if (video) videoTrack else track, buf, meta)
            return
        }
        check(early.size < 600) { "The video encoder produced no output" }
        val copy = java.nio.ByteBuffer.allocateDirect(meta.size)
        copy.put(buf)
        copy.flip()
        early.add(Sample(video, copy, MediaCodec.BufferInfo().apply {
            set(0, meta.size, meta.presentationTimeUs, meta.flags)
        }))
    }

    private fun drainVideo(end: Boolean) {
        val c = videoCodec ?: return
        var idle = 0
        while (true) {
            val index = c.dequeueOutputBuffer(videoInfo, if (end) 10_000L else 0L)
            if (index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                videoTrack = muxer!!.addTrack(c.outputFormat)
                startMuxer()
            } else if (index >= 0) {
                val buf = c.getOutputBuffer(index)!!
                val config = videoInfo.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0
                if (!config && videoInfo.size > 0) {
                    // Frame times are wall clock; rebase to the audio timeline, strictly increasing.
                    var t = videoInfo.presentationTimeUs - startUs - pausedUs
                    if (t <= lastVideoUs) t = lastVideoUs + 1
                    lastVideoUs = t
                    videoInfo.presentationTimeUs = t
                    write(true, buf, videoInfo)
                }
                c.releaseOutputBuffer(index, false)
                if (videoInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) return
            } else if (!end || ++idle > 100) {
                return
            }
        }
    }

    private fun finishVideo() {
        val c = videoCodec ?: return
        display?.release()
        display = null
        followPause(false)
        c.signalEndOfInputStream()
        drainVideo(true)
    }

    private fun releaseRecord(r: AudioRecord?) {
        try { r?.stop() } catch (_: Exception) {}
        try { r?.release() } catch (_: Exception) {}
    }

    private fun releaseAll() {
        releaseRecord(mic)
        releaseRecord(inner)
        mic = null
        inner = null
        try { display?.release() } catch (_: Exception) {}
        display = null
        try { videoCodec?.stop() } catch (_: Exception) {}
        try { videoCodec?.release() } catch (_: Exception) {}
        videoCodec = null
        try { surface?.release() } catch (_: Exception) {}
        surface = null
        try { codec?.stop() } catch (_: Exception) {}
        try { codec?.release() } catch (_: Exception) {}
        codec = null
        try { muxer?.release() } catch (_: Exception) {}
        muxer = null
    }
}

private fun time(sec: Long): String =
    if (sec >= 3600) String.format(Locale.US, "%d:%02d:%02d", sec / 3600, sec / 60 % 60, sec % 60)
    else String.format(Locale.US, "%02d:%02d", sec / 60, sec % 60)

class BubbleView(context: Context) : View(context) {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val arc = RectF()

    override fun onDraw(canvas: Canvas) {
        val d = resources.displayMetrics.density
        val cx = width / 2f
        val cy = height / 2f
        val r = width / 2f - 6 * d
        val phase = Recorder.phase
        val live = phase == "recording" || phase == "paused"
        val warn = live && Recorder.micSilenced
        val ring = when {
            warn || phase == "paused" -> Color.parseColor("#ffb300")
            phase == "recording" -> Color.parseColor("#ff4757")
            else -> Color.parseColor("#29b6f6")
        }

        paint.style = Paint.Style.FILL
        paint.color = Color.parseColor("#111c2a")
        paint.setShadowLayer(5 * d, 0f, 2 * d, Color.argb(115, 0, 0, 0))
        canvas.drawCircle(cx, cy, r, paint)
        paint.clearShadowLayer()

        paint.style = Paint.Style.STROKE
        paint.strokeCap = Paint.Cap.ROUND
        paint.strokeWidth = maxOf(2 * d, r * 0.09f)
        val inset = paint.strokeWidth / 2 + 1 * d
        arc.set(cx - r + inset, cy - r + inset, cx + r - inset, cy + r - inset)
        val limit = Recorder.limitSec
        if (live && limit > 0) {
            paint.color = Color.argb(40, 255, 255, 255)
            canvas.drawOval(arc, paint)
            paint.color = ring
            val frac = (Recorder.elapsedSec().toFloat() / limit).coerceIn(0f, 1f)
            canvas.drawArc(arc, -90f, 360f * frac, false, paint)
        } else {
            paint.color = ring
            canvas.drawOval(arc, paint)
        }

        paint.style = Paint.Style.FILL
        paint.textAlign = Paint.Align.CENTER
        paint.typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
        paint.color = Color.parseColor("#f3f7fc")
        if (live) {
            val t = time(Recorder.elapsedSec())
            paint.textSize = r * if (t.length > 5) 0.40f else 0.52f
            canvas.drawText(t, cx, cy + paint.textSize * 0.2f, paint)
            paint.textSize = r * 0.26f
            paint.color = ring
            val sub = when {
                warn -> "MIC OFF"
                phase == "paused" -> "PAUSED"
                limit > 0 -> "-" + time(maxOf(0L, limit - Recorder.elapsedSec()))
                else -> "REC"
            }
            canvas.drawText(sub, cx, cy + r * 0.54f, paint)
        } else if (phase == "idle") {
            drawMic(canvas, cx, cy, r)
        } else {
            paint.textSize = r * 0.36f
            canvas.drawText(if (phase == "saving") "SAVING" else "WAIT", cx, cy + paint.textSize * 0.35f, paint)
        }
    }

    private fun drawMic(c: Canvas, cx: Float, cy: Float, r: Float) {
        paint.style = Paint.Style.STROKE
        paint.color = Color.parseColor("#29b6f6")
        paint.strokeWidth = r * 0.09f
        val w = r * 0.17f
        arc.set(cx - w, cy - r * 0.45f, cx + w, cy + r * 0.12f)
        c.drawRoundRect(arc, w, w, paint)
        arc.set(cx - r * 0.33f, cy - r * 0.34f, cx + r * 0.33f, cy + r * 0.28f)
        c.drawArc(arc, 0f, 180f, false, paint)
        c.drawLine(cx, cy + r * 0.28f, cx, cy + r * 0.46f, paint)
    }
}

/** The one floating circle. All calls must be on the main thread. */
object Bubble {
    private var view: BubbleView? = null
    private var params: WindowManager.LayoutParams? = null
    private var owner: PyAccessibilityService? = null
    private var menu: View? = null
    private var target: View? = null

    private val ticker = object : Runnable {
        override fun run() {
            view?.invalidate()
            if (view != null && Recorder.phase != "idle") Recorder.main.postDelayed(this, 250)
        }
    }
    private val closeMenu = Runnable { hideMenu() }

    fun isShowing() = view != null && owner === PyAccessibilityService.instance

    private fun wm(s: Context) = s.getSystemService(Context.WINDOW_SERVICE) as WindowManager
    private fun dp(s: Context, v: Int) = (v * s.resources.displayMetrics.density).toInt()

    private fun overlay(w: Int, h: Int, extra: Int = 0) = WindowManager.LayoutParams(
        w, h,
        WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
        WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or extra,
        PixelFormat.TRANSLUCENT
    ).apply { gravity = Gravity.TOP or Gravity.START }

    fun show() {
        val s = PyAccessibilityService.instance ?: return
        if (isShowing()) { refresh(); return }
        hide()
        s.hideChatHead()
        val size = dp(s, Recorder.bubbleDp(s) + 12)
        val dm = s.resources.displayMetrics
        val p = overlay(size, size).apply {
            x = Recorder.prefs(s).getInt("x", dm.widthPixels - size).coerceIn(0, maxOf(0, dm.widthPixels - size))
            y = Recorder.prefs(s).getInt("y", dm.heightPixels / 2).coerceIn(0, maxOf(0, dm.heightPixels - size))
        }
        val v = BubbleView(s)
        v.contentDescription = "Recorder circle"
        attachTouch(s, v, p)
        try {
            wm(s).addView(v, p)
            view = v
            params = p
            owner = s
            refresh()
        } catch (_: Exception) {}
    }

    fun hide() {
        hideMenu()
        hideTarget()
        val o = owner
        view?.let { v -> o?.let { try { wm(it).removeView(v) } catch (_: Exception) {} } }
        view = null
        params = null
        owner = null
    }

    fun refresh() {
        Recorder.main.removeCallbacks(ticker)
        ticker.run()
    }

    fun resize() {
        val s = owner ?: return
        val v = view ?: return
        val p = params ?: return
        val size = dp(s, Recorder.bubbleDp(s) + 12)
        val dm = s.resources.displayMetrics
        p.width = size
        p.height = size
        p.x = p.x.coerceIn(0, maxOf(0, dm.widthPixels - size))
        p.y = p.y.coerceIn(0, maxOf(0, dm.heightPixels - size))
        try { wm(s).updateViewLayout(v, p) } catch (_: Exception) {}
        v.invalidate()
    }

    private fun attachTouch(s: PyAccessibilityService, v: BubbleView, p: WindowManager.LayoutParams) {
        val slop = ViewConfiguration.get(s).scaledTouchSlop
        var sx = 0
        var sy = 0
        var tx = 0f
        var ty = 0f
        var moved = false
        v.setOnTouchListener { _, e ->
            val dm = s.resources.displayMetrics
            val inDismiss = e.rawY > dm.heightPixels - dp(s, 120)
            when (e.action) {
                MotionEvent.ACTION_DOWN -> { sx = p.x; sy = p.y; tx = e.rawX; ty = e.rawY; moved = false }
                MotionEvent.ACTION_MOVE -> {
                    val dx = e.rawX - tx
                    val dy = e.rawY - ty
                    if (moved || abs(dx) > slop || abs(dy) > slop) {
                        if (!moved) { hideMenu(); if (Recorder.phase == "idle") showTarget(s) }
                        moved = true
                        p.x = (sx + dx.toInt()).coerceIn(0, maxOf(0, dm.widthPixels - p.width))
                        p.y = (sy + dy.toInt()).coerceIn(0, maxOf(0, dm.heightPixels - p.height))
                        try { wm(s).updateViewLayout(v, p) } catch (_: Exception) {}
                        target?.alpha = if (inDismiss) 1f else 0.6f
                    }
                }
                MotionEvent.ACTION_UP -> {
                    hideTarget()
                    if (!moved) toggleMenu(s)
                    // Never removable mid-recording: the visible overlay is what keeps the mic shared.
                    else if (inDismiss && Recorder.phase == "idle") hide()
                    else {
                        p.x = if (p.x + p.width / 2 < dm.widthPixels / 2) 0 else dm.widthPixels - p.width
                        try { wm(s).updateViewLayout(v, p) } catch (_: Exception) {}
                        Recorder.prefs(s).edit().putInt("x", p.x).putInt("y", p.y).apply()
                    }
                }
                MotionEvent.ACTION_CANCEL -> hideTarget()
            }
            true
        }
    }

    private fun card(s: Context) = GradientDrawable().apply {
        setColor(Color.parseColor("#0c131d"))
        cornerRadius = dp(s, 14).toFloat()
        setStroke(dp(s, 1), Color.argb(26, 255, 255, 255))
    }

    private fun showTarget(s: PyAccessibilityService) {
        hideTarget()
        val t = TextView(s).apply {
            text = "Drop here to hide"
            setTextColor(Color.parseColor("#f3f7fc"))
            textSize = 13f
            background = card(s)
            setPadding(dp(s, 24), dp(s, 16), dp(s, 24), dp(s, 16))
            alpha = 0.6f
        }
        val p = overlay(-2, -2, WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE).apply {
            gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
            y = dp(s, 40)
        }
        try { wm(s).addView(t, p); target = t } catch (_: Exception) {}
    }

    private fun hideTarget() {
        val o = owner
        target?.let { t -> o?.let { try { wm(it).removeView(t) } catch (_: Exception) {} } }
        target = null
    }

    private fun toggleMenu(s: PyAccessibilityService) {
        if (menu != null) { hideMenu(); return }
        val bp = params ?: return
        val box = LinearLayout(s).apply {
            orientation = LinearLayout.VERTICAL
            background = card(s)
            setPadding(dp(s, 4), dp(s, 4), dp(s, 4), dp(s, 4))
        }
        fun row(label: String, action: () -> Unit) {
            box.addView(TextView(s).apply {
                text = label
                textSize = 15f
                setTextColor(Color.parseColor("#f3f7fc"))
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(s, 16), 0, dp(s, 16), 0)
                setOnClickListener { hideMenu(); action() }
            }, LinearLayout.LayoutParams(dp(s, 190), dp(s, 48)))
        }
        when (Recorder.phase) {
            "idle" -> row("\u25CF  Start recording") { Recorder.start(s) }
            "recording", "paused" -> {
                row("\u25A0  End and save") { Recorder.stop(s) }
                row(if (Recorder.phase == "paused") "\u25B6  Resume" else "\u275A\u275A  Pause") { Recorder.togglePause() }
            }
        }
        row("Open recorder") {
            s.startActivity(Intent(s, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        }
        if (Recorder.phase == "idle") row("Hide circle") { hide() }

        val dm = s.resources.displayMetrics
        val width = dp(s, 198)
        val height = dp(s, 48) * box.childCount + dp(s, 8)
        val mp = overlay(width, -2, WindowManager.LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH).apply {
            x = if (bp.x > dm.widthPixels / 2) maxOf(0, bp.x - width - dp(s, 8)) else bp.x + bp.width + dp(s, 8)
            y = bp.y.coerceIn(0, maxOf(0, dm.heightPixels - height - dp(s, 48)))
        }
        box.setOnTouchListener { _, e -> if (e.action == MotionEvent.ACTION_OUTSIDE) hideMenu(); false }
        try {
            wm(s).addView(box, mp)
            menu = box
            Recorder.main.postDelayed(closeMenu, 5000)
        } catch (_: Exception) {}
    }

    private fun hideMenu() {
        Recorder.main.removeCallbacks(closeMenu)
        val o = owner
        menu?.let { m -> o?.let { try { wm(it).removeView(m) } catch (_: Exception) {} } }
        menu = null
    }
}
