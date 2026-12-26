package com.example.voicerecorder

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.media.MediaRecorder
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.service.quicksettings.TileService
import androidx.core.app.NotificationCompat
import androidx.documentfile.provider.DocumentFile
import java.io.File
import java.io.FileInputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class RecordingService : Service() {

    companion object {
        const val ACTION_START = "com.example.voicerecorder.ACTION_START"
        const val ACTION_STOP = "com.example.voicerecorder.ACTION_STOP"
        const val ACTION_PAUSE_RESUME = "com.example.voicerecorder.ACTION_PAUSE_RESUME"
        private const val CHANNEL_ID = "voice_recorder_channel_v2"
        private const val NOTIF_ID = 1001

        fun getDefaultRecordingsDir(context: Context): File =
            File(context.getExternalFilesDir(null), "Recordings").apply { if (!exists()) mkdirs() }

        fun sendCommand(context: Context, action: String) {
            val i = Intent(context, RecordingService::class.java).setAction(action)
            if (action == ACTION_START) context.startForegroundService(i) else context.startService(i)
        }
    }

    private var mediaRecorder: MediaRecorder? = null
    private var wavRecorder: WavRecorder? = null
    private var currentFile: File? = null
    private var currentFormat = AudioFormatOption.M4A
    private var wakeLock: PowerManager.WakeLock? = null
    private var shakeDetector: ShakeDetector? = null
    private var status = RecorderStatus.IDLE
    private var startElapsed = 0L
    private var accumulatedMs = 0L

    private val handler = Handler(Looper.getMainLooper())
    private val ticker = object : Runnable {
        override fun run() {
            if (status == RecorderStatus.RECORDING) {
                val total = accumulatedMs + (SystemClock.elapsedRealtime() - startElapsed)
                RecordingState.update(RecorderStatus.RECORDING, total, currentFile?.name)
                handler.postDelayed(this, 250)
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_START -> startRecording()
            ACTION_PAUSE_RESUME -> togglePauseResume()
            ACTION_STOP -> stopRecording()
        }
        return START_NOT_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun startRecording() {
        if (status != RecorderStatus.IDLE) return
        currentFormat = Prefs.getFormat(this)
        val sr = Prefs.getSampleRate(this)
        val br = Prefs.getBitrate(this)
        val ts = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        val tempFile = File(getDefaultRecordingsDir(this), "REC_$ts.${currentFormat.ext}")
        currentFile = tempFile

        val notif = buildNotification(false)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(NOTIF_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE)
        } else {
            startForeground(NOTIF_ID, notif)
        }

        try {
            val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
            wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "VoiceRecorder::RecLock")
            wakeLock?.acquire(4 * 60 * 60 * 1000L)

            if (currentFormat == AudioFormatOption.WAV) {
                wavRecorder = WavRecorder(tempFile, sr).also { it.start() }
            } else {
                val rec = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) MediaRecorder(this)
                else @Suppress("DEPRECATION") MediaRecorder()
                rec.apply {
                    setAudioSource(MediaRecorder.AudioSource.MIC)
                    if (currentFormat == AudioFormatOption.M4A) {
                        setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
                        setAudioEncoder(MediaRecorder.AudioEncoder.AAC)
                        setAudioSamplingRate(sr)
                        setAudioEncodingBitRate(br)
                    } else {
                        setOutputFormat(MediaRecorder.OutputFormat.THREE_GPP)
                        setAudioEncoder(MediaRecorder.AudioEncoder.AMR_WB)
                        setAudioSamplingRate(16000)
                    }
                    setOutputFile(tempFile.absolutePath)
                    prepare()
                    start()
                }
                mediaRecorder = rec
            }

            status = RecorderStatus.RECORDING
            accumulatedMs = 0L
            startElapsed = SystemClock.elapsedRealtime()
            RecordingState.update(RecorderStatus.RECORDING, 0L, tempFile.name)
            handler.post(ticker)
            if (Prefs.isShakeEnabled(this)) {
                shakeDetector = ShakeDetector(this) { handler.post { stopRecording() } }
                    .also { it.start(Prefs.getShakeSensitivity(this)) }
            }
            refreshTile()
        } catch (e: Exception) {
            RecordingState.update(RecorderStatus.IDLE, 0L, null, "تعذر بدء التسجيل: ${e.message}")
            cleanup()
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
            refreshTile()
        }
    }

    private fun togglePauseResume() {
        if (status == RecorderStatus.RECORDING) {
            runCatching {
                if (currentFormat == AudioFormatOption.WAV) wavRecorder?.pause() else mediaRecorder?.pause()
                accumulatedMs += (SystemClock.elapsedRealtime() - startElapsed)
                status = RecorderStatus.PAUSED
                RecordingState.update(RecorderStatus.PAUSED, accumulatedMs, currentFile?.name)
                getSystemService(NotificationManager::class.java).notify(NOTIF_ID, buildNotification(true))
            }
        } else if (status == RecorderStatus.PAUSED) {
            runCatching {
                if (currentFormat == AudioFormatOption.WAV) wavRecorder?.resume() else mediaRecorder?.resume()
                startElapsed = SystemClock.elapsedRealtime()
                status = RecorderStatus.RECORDING
                RecordingState.update(RecorderStatus.RECORDING, accumulatedMs, currentFile?.name)
                handler.post(ticker)
                getSystemService(NotificationManager::class.java).notify(NOTIF_ID, buildNotification(false))
            }
        }
    }

    private fun stopRecording() {
        handler.removeCallbacks(ticker)
        val file = currentFile
        runCatching {
            if (currentFormat == AudioFormatOption.WAV) wavRecorder?.stop() else mediaRecorder?.stop()
        }
        cleanup()
        if (file != null && file.exists() && file.length() > 0L) copyToSaf(file)
        status = RecorderStatus.IDLE
        accumulatedMs = 0L
        currentFile = null
        RecordingState.update(RecorderStatus.IDLE, 0L, null)
        refreshTile()
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun copyToSaf(source: File) {
        val treeUri = Prefs.getFolderUri(this) ?: return
        runCatching {
            val dest = DocumentFile.fromTreeUri(this, treeUri)?.createFile(currentFormat.mime, source.name) ?: return
            contentResolver.openOutputStream(dest.uri)?.use { out ->
                FileInputStream(source).use { it.copyTo(out) }
            }
            source.delete()
        }
    }

    private fun cleanup() {
        runCatching { mediaRecorder?.release() }
        mediaRecorder = null
        wavRecorder = null
        runCatching { if (wakeLock?.isHeld == true) wakeLock?.release() }
        wakeLock = null
        shakeDetector?.stop()
        shakeDetector = null
    }

    private fun createNotificationChannel() {
        val ch = NotificationChannel(
            CHANNEL_ID,
            getString(R.string.notif_channel_name),
            NotificationManager.IMPORTANCE_DEFAULT
        ).apply {
            description = getString(R.string.notif_channel_desc)
            setSound(null, null)
            enableVibration(false)
            setShowBadge(false)
        }
        getSystemService(NotificationManager::class.java).createNotificationChannel(ch)
    }

    private fun buildNotification(paused: Boolean): Notification {
        val open = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val pause = PendingIntent.getService(
            this, 1, Intent(this, RecordingService::class.java).setAction(ACTION_PAUSE_RESUME),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val stop = PendingIntent.getService(
            this, 2, Intent(this, RecordingService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_mic)
            .setContentTitle(if (paused) getString(R.string.notif_paused) else getString(R.string.notif_recording))
            .setContentText(currentFile?.name.orEmpty())
            .setContentIntent(open)
            .setOngoing(true)
            .addAction(0, if (paused) getString(R.string.btn_resume) else getString(R.string.btn_pause), pause)
            .addAction(0, getString(R.string.btn_stop), stop)
            .build()
    }

    private fun refreshTile() {
        runCatching {
            TileService.requestListeningState(this, ComponentName(this, QuickRecordTileService::class.java))
        }
    }

    override fun onDestroy() {
        handler.removeCallbacks(ticker)
        cleanup()
        super.onDestroy()
    }
}
