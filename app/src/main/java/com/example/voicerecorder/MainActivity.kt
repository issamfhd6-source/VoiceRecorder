package com.example.voicerecorder

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.media.MediaPlayer
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.BaseAdapter
import android.widget.ListView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import androidx.documentfile.provider.DocumentFile
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.google.android.material.button.MaterialButton
import kotlinx.coroutines.launch
import java.io.File
import java.util.Locale

data class RecordingItem(
    val name: String,
    val sizeBytes: Long,
    val uri: Uri,
    val file: File? = null,
    val docFile: DocumentFile? = null
)

class MainActivity : AppCompatActivity() {

    private lateinit var tvStatus: TextView
    private lateinit var tvTimer: TextView
    private lateinit var tvConfigSummary: TextView
    private lateinit var btnRecordStop: MaterialButton
    private lateinit var btnPauseResume: MaterialButton
    private lateinit var tvEmpty: TextView

    private val items = mutableListOf<RecordingItem>()
    private lateinit var adapter: RecordingsAdapter
    private var mediaPlayer: MediaPlayer? = null
    private var playingUri: Uri? = null
    private var previousStatus: RecorderStatus = RecorderStatus.IDLE
    private var shakeDetector: ShakeDetector? = null
    private var lastBackMs = 0L
    private var uiReady = false

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { results ->
        val micOk = results[Manifest.permission.RECORD_AUDIO] == true || hasMicPermission()
        if (micOk) {
            RecordingService.sendCommand(this, RecordingService.ACTION_START)
        } else {
            Toast.makeText(this, R.string.perm_required, Toast.LENGTH_LONG).show()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        try {
            setContentView(R.layout.activity_main)

            tvStatus = findViewById(R.id.tvStatus)
            tvTimer = findViewById(R.id.tvTimer)
            tvConfigSummary = findViewById(R.id.tvConfigSummary)
            btnRecordStop = findViewById(R.id.btnRecordStop)
            btnPauseResume = findViewById(R.id.btnPauseResume)
            tvEmpty = findViewById(R.id.tvEmpty)

            adapter = RecordingsAdapter()
            findViewById<ListView>(R.id.lvRecordings).adapter = adapter

            btnRecordStop.setOnClickListener {
                if (RecordingState.isActive()) {
                    RecordingService.sendCommand(this, RecordingService.ACTION_STOP)
                } else {
                    requestPermissionsAndStart()
                }
            }
            btnPauseResume.setOnClickListener {
                RecordingService.sendCommand(this, RecordingService.ACTION_PAUSE_RESUME)
            }
            findViewById<MaterialButton>(R.id.btnSettings).setOnClickListener {
                startActivity(Intent(this, SettingsActivity::class.java))
            }
            findViewById<MaterialButton>(R.id.btnExit).setOnClickListener {
                finishAffinity()
            }

            onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
                override fun handleOnBackPressed() {
                    val now = SystemClock.elapsedRealtime()
                    if (now - lastBackMs < 2000L) {
                        finishAffinity()
                    } else {
                        lastBackMs = now
                        Toast.makeText(this@MainActivity, "اضغط رجوع مرة أخرى للخروج", Toast.LENGTH_SHORT).show()
                    }
                }
            })

            uiReady = true
            observeState()

            if (intent?.action == "com.example.voicerecorder.ACTION_QUICK_START") {
                intent.action = null
                if (!RecordingState.isActive()) requestPermissionsAndStart()
            }
        } catch (e: Throwable) {
            showCrashScreen(e)
        }
    }

    override fun onResume() {
        super.onResume()
        if (!uiReady) return
        try {
            updateConfigSummary()
            loadRecordings()
            if (Prefs.isShakeEnabled(this)) {
                shakeDetector = ShakeDetector(this) {
                    runOnUiThread {
                        if (RecordingState.isActive()) {
                            RecordingService.sendCommand(this, RecordingService.ACTION_STOP)
                        } else {
                            requestPermissionsAndStart()
                        }
                    }
                }.also { it.start(Prefs.getShakeSensitivity(this)) }
            }
        } catch (e: Throwable) {
            showCrashScreen(e)
        }
    }

    private fun showCrashScreen(e: Throwable) {
        val tv = TextView(this).apply {
            text = "${e.javaClass.simpleName}: ${e.message}\n\n${e.stackTraceToString().take(1500)}"
            textSize = 12f
            setPadding(32, 80, 32, 32)
            setTextIsSelectable(true)
        }
        setContentView(tv)
    }

    override fun onPause() {
        shakeDetector?.stop()
        shakeDetector = null
        super.onPause()
    }

    override fun onDestroy() {
        stopPlayback()
        super.onDestroy()
    }

    private fun hasMicPermission(): Boolean =
        ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

    private fun requestPermissionsAndStart() {
        val needed = mutableListOf<String>()
        if (!hasMicPermission()) needed.add(Manifest.permission.RECORD_AUDIO)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            needed.add(Manifest.permission.POST_NOTIFICATIONS)
        }
        if (needed.isEmpty()) {
            RecordingService.sendCommand(this, RecordingService.ACTION_START)
        } else {
            permissionLauncher.launch(needed.toTypedArray())
        }
    }

    private fun observeState() {
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                RecordingState.state.collect { snap ->
                    tvTimer.text = formatDuration(snap.elapsedMs)
                    when (snap.status) {
                        RecorderStatus.IDLE -> {
                            tvStatus.text = getString(R.string.status_idle)
                            btnRecordStop.text = getString(R.string.btn_record)
                            btnPauseResume.isEnabled = false
                            btnPauseResume.text = getString(R.string.btn_pause)
                        }
                        RecorderStatus.RECORDING -> {
                            tvStatus.text = getString(R.string.status_recording)
                            btnRecordStop.text = getString(R.string.btn_stop)
                            btnPauseResume.isEnabled = true
                            btnPauseResume.text = getString(R.string.btn_pause)
                        }
                        RecorderStatus.PAUSED -> {
                            tvStatus.text = getString(R.string.status_paused)
                            btnRecordStop.text = getString(R.string.btn_stop)
                            btnPauseResume.isEnabled = true
                            btnPauseResume.text = getString(R.string.btn_resume)
                        }
                    }
                    if (!snap.lastError.isNullOrBlank()) {
                        Toast.makeText(this@MainActivity, snap.lastError, Toast.LENGTH_LONG).show()
                    }
                    if (previousStatus != RecorderStatus.IDLE && snap.status == RecorderStatus.IDLE) {
                        loadRecordings()
                    }
                    previousStatus = snap.status
                }
            }
        }
    }

    private fun updateConfigSummary() {
        val fmt = Prefs.getFormat(this)
        val sr = Prefs.getSampleRate(this)
        val br = Prefs.getBitrate(this) / 1000
        val quality = if (fmt == AudioFormatOption.M4A) "${sr}Hz • ${br}kbps" else "${sr}Hz"
        val folder = if (Prefs.getFolderUri(this) != null) "مجلد مخصص" else "افتراضي"
        val shake = if (Prefs.isShakeEnabled(this)) " • رجّ" else ""
        tvConfigSummary.text = "${fmt.label} • $quality • $folder$shake"
    }

    private fun loadRecordings() {
        items.clear()
        Prefs.getFolderUri(this)?.let { uri ->
            runCatching {
                DocumentFile.fromTreeUri(this, uri)?.listFiles()
                    ?.filter { it.isFile && isAudioName(it.name) }
                    ?.sortedByDescending { it.lastModified() }
                    ?.forEach { items.add(RecordingItem(it.name ?: "rec", it.length(), it.uri, docFile = it)) }
            }
        }
        RecordingService.getDefaultRecordingsDir(this).listFiles()
            ?.filter { it.isFile && isAudioName(it.name) }
            ?.sortedByDescending { it.lastModified() }
            ?.forEach { f ->
                val uri = FileProvider.getUriForFile(this, "$packageName.fileprovider", f)
                items.add(RecordingItem(f.name, f.length(), uri, file = f))
            }
        tvEmpty.visibility = if (items.isEmpty()) View.VISIBLE else View.GONE
        adapter.notifyDataSetChanged()
    }

    private fun isAudioName(name: String?): Boolean {
        val low = name?.lowercase(Locale.US) ?: return false
        return low.endsWith(".m4a") || low.endsWith(".wav") || low.endsWith(".3gp")
    }

    private fun togglePlay(item: RecordingItem) {
        if (playingUri == item.uri) {
            stopPlayback(); adapter.notifyDataSetChanged(); return
        }
        stopPlayback()
        runCatching {
            mediaPlayer = MediaPlayer().apply {
                setDataSource(this@MainActivity, item.uri)
                setOnCompletionListener { stopPlayback(); adapter.notifyDataSetChanged() }
                prepare()
                start()
            }
            playingUri = item.uri
            adapter.notifyDataSetChanged()
        }.onFailure {
            Toast.makeText(this, "تعذر تشغيل الملف", Toast.LENGTH_SHORT).show()
            stopPlayback()
        }
    }

    private fun stopPlayback() {
        runCatching { mediaPlayer?.release() }
        mediaPlayer = null
        playingUri = null
    }

    private fun deleteItem(item: RecordingItem) {
        if (playingUri == item.uri) stopPlayback()
        if (item.file?.delete() == true || item.docFile?.delete() == true) loadRecordings()
        else Toast.makeText(this, "تعذر حذف الملف", Toast.LENGTH_SHORT).show()
    }

    private fun formatDuration(ms: Long): String {
        val s = ms / 1000
        return String.format(Locale.US, "%02d:%02d:%02d", s / 3600, (s % 3600) / 60, s % 60)
    }

    private fun formatSize(b: Long): String = when {
        b >= 1024 * 1024 -> String.format(Locale.US, "%.2f MB", b / (1024.0 * 1024.0))
        b >= 1024 -> String.format(Locale.US, "%.1f KB", b / 1024.0)
        else -> "$b B"
    }

    inner class RecordingsAdapter : BaseAdapter() {
        override fun getCount(): Int = items.size
        override fun getItem(pos: Int): Any = items[pos]
        override fun getItemId(pos: Int): Long = pos.toLong()
        override fun getView(pos: Int, cv: View?, parent: ViewGroup): View {
            val v = cv ?: LayoutInflater.from(parent.context).inflate(R.layout.item_recording, parent, false)
            val item = items[pos]
            v.findViewById<TextView>(R.id.tvFileName).text = item.name
            v.findViewById<TextView>(R.id.tvFileMeta).text = formatSize(item.sizeBytes)
            v.findViewById<MaterialButton>(R.id.btnPlay).apply {
                text = if (playingUri == item.uri) "إيقاف" else "تشغيل"
                setOnClickListener { togglePlay(item) }
            }
            v.findViewById<MaterialButton>(R.id.btnDelete).setOnClickListener { deleteItem(item) }
            return v
        }
    }
}
