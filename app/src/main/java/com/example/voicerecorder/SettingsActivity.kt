package com.example.voicerecorder

import android.content.Intent
import android.os.Bundle
import android.view.View
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.RadioGroup
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.documentfile.provider.DocumentFile
import com.google.android.material.button.MaterialButton
import com.google.android.material.switchmaterial.SwitchMaterial

class SettingsActivity : AppCompatActivity() {

    private lateinit var tvFolder: TextView

    private val rates = listOf(48000, 44100, 16000)
    private val rateNames = listOf("48000 Hz (دقة عالية)", "44100 Hz (CD)", "16000 Hz (صوت)")

    private val bitrates = listOf(256000, 192000, 128000)
    private val bitrateNames = listOf("256 kbps (عالي)", "192 kbps (متوازن)", "128 kbps (قياسي)")

    private val sensList = ShakeSensitivity.entries.toList()

    private val picker = registerForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        uri ?: return@registerForActivityResult
        runCatching {
            contentResolver.takePersistableUriPermission(
                uri,
                Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
            )
            Prefs.setFolderUri(this, uri)
            updateFolderText()
            Toast.makeText(this, "تم حفظ المجلد", Toast.LENGTH_SHORT).show()
        }.onFailure {
            Toast.makeText(this, "تعذر حفظ صلاحية المجلد", Toast.LENGTH_SHORT).show()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_settings)
        supportActionBar?.setDisplayHomeAsUpEnabled(true)

        tvFolder = findViewById(R.id.tvCurrentFolder)
        val rgFormat = findViewById<RadioGroup>(R.id.rgFormat)
        val swShake = findViewById<SwitchMaterial>(R.id.swShakeEnabled)

        rgFormat.check(
            when (Prefs.getFormat(this)) {
                AudioFormatOption.WAV -> R.id.rbWav
                AudioFormatOption.THREE_GP -> R.id.rb3gp
                else -> R.id.rbM4a
            }
        )
        rgFormat.setOnCheckedChangeListener { _, id ->
            val f = when (id) {
                R.id.rbWav -> AudioFormatOption.WAV
                R.id.rb3gp -> AudioFormatOption.THREE_GP
                else -> AudioFormatOption.M4A
            }
            Prefs.setFormat(this, f)
        }

        setupSpinner(findViewById(R.id.spSampleRate), rateNames, rates.indexOf(Prefs.getSampleRate(this))) {
            Prefs.setSampleRate(this, rates[it])
        }
        setupSpinner(findViewById(R.id.spBitrate), bitrateNames, bitrates.indexOf(Prefs.getBitrate(this))) {
            Prefs.setBitrate(this, bitrates[it])
        }
        setupSpinner(
            findViewById(R.id.spShakeSensitivity),
            sensList.map { it.label },
            sensList.indexOf(Prefs.getShakeSensitivity(this))
        ) {
            Prefs.setShakeSensitivity(this, sensList[it])
        }

        swShake.isChecked = Prefs.isShakeEnabled(this)
        swShake.setOnCheckedChangeListener { _, checked -> Prefs.setShakeEnabled(this, checked) }

        findViewById<MaterialButton>(R.id.btnPickFolder).setOnClickListener {
            picker.launch(Prefs.getFolderUri(this))
        }
        findViewById<MaterialButton>(R.id.btnResetFolder).setOnClickListener {
            Prefs.setFolderUri(this, null)
            updateFolderText()
        }
        updateFolderText()
    }

    private fun setupSpinner(spinner: Spinner, items: List<String>, selected: Int, onPick: (Int) -> Unit) {
        val adapter = ArrayAdapter(this, R.layout.item_spinner, items)
        adapter.setDropDownViewResource(R.layout.item_spinner)
        spinner.adapter = adapter
        spinner.setSelection(if (selected >= 0) selected else 0)
        spinner.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(p: AdapterView<*>, v: View?, pos: Int, id: Long) = onPick(pos)
            override fun onNothingSelected(p: AdapterView<*>) = Unit
        }
    }

    private fun updateFolderText() {
        val uri = Prefs.getFolderUri(this)
        tvFolder.text = uri?.let { DocumentFile.fromTreeUri(this, it)?.name ?: it.toString() }
            ?: getString(R.string.default_folder_label)
    }

    override fun onSupportNavigateUp(): Boolean {
        finish()
        return true
    }
}
