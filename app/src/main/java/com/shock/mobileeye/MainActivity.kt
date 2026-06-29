package com.shock.mobileeye

import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.provider.Settings
import android.view.View
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import com.shock.mobileeye.databinding.ActivityMainBinding

class MainActivity : AppCompatActivity() {

    private lateinit var b: ActivityMainBinding
    private lateinit var prefs: SharedPreferences
    private var serverRunning = false

    private val askNotifPerm = registerForActivityResult(ActivityResultContracts.RequestPermission()) { /* ignore */ }
    private val openAllFilesAccess = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        refreshUi()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        b = ActivityMainBinding.inflate(layoutInflater)
        setContentView(b.root)
        prefs = getSharedPreferences("mobileeye", MODE_PRIVATE)
        setSupportActionBar(b.toolbar)

        b.portInput.setText(prefs.getInt(KEY_PORT, WebServerService.DEFAULT_PORT).toString())

        b.toggleBtn.setOnClickListener {
            if (serverRunning) stopServer() else startServer()
        }
        b.copyBtn.setOnClickListener {
            val clip = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            clip.setPrimaryClip(ClipData.newPlainText("URL", b.urlText.text))
            Toast.makeText(this, "URL copied", Toast.LENGTH_SHORT).show()
        }
        b.permissionBtn.setOnClickListener { requestAllFilesAccess() }

        if (Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS)
            != PackageManager.PERMISSION_GRANTED) {
            askNotifPerm.launch(Manifest.permission.POST_NOTIFICATIONS)
        }

        refreshUi()
    }

    override fun onResume() {
        super.onResume()
        refreshUi()
    }

    private fun refreshUi() {
        val ip = WebServerService.getLanIp() ?: "no Wi-Fi"
        val port = (b.portInput.text?.toString()?.toIntOrNull()) ?: WebServerService.DEFAULT_PORT
        b.urlText.text = "http://$ip:$port"
        b.statusText.text = when {
            !hasAllFilesAccess() -> "Storage access not granted yet."
            serverRunning        -> "Running. Other devices can browse the URL above."
            else                 -> "Stopped. Tap “Start server” to share this phone’s storage on LAN."
        }
        b.toggleBtn.text = if (serverRunning) "Stop server" else "Start server"
        b.permissionBtn.visibility = if (hasAllFilesAccess()) View.GONE else View.VISIBLE
    }

    // --- server lifecycle ---------------------------------------------------
    private fun startServer() {
        if (!hasAllFilesAccess()) {
            Toast.makeText(this, "Grant 'All files access' first", Toast.LENGTH_LONG).show()
            requestAllFilesAccess()
            return
        }
        val port = b.portInput.text?.toString()?.toIntOrNull() ?: WebServerService.DEFAULT_PORT
        prefs.edit().putInt(KEY_PORT, port).apply()
        val intent = Intent(this, WebServerService::class.java).apply {
            putExtra(WebServerService.EXTRA_PORT, port)
        }
        ContextCompat.startForegroundService(this, intent)
        serverRunning = true
        refreshUi()
    }

    private fun stopServer() {
        stopService(Intent(this, WebServerService::class.java))
        serverRunning = false
        refreshUi()
    }

    // --- permissions --------------------------------------------------------
    private fun hasAllFilesAccess(): Boolean {
        return if (Build.VERSION.SDK_INT >= 30) {
            Environment.isExternalStorageManager()
        } else {
            ContextCompat.checkSelfPermission(this, Manifest.permission.READ_EXTERNAL_STORAGE) ==
                    PackageManager.PERMISSION_GRANTED
        }
    }

    private fun requestAllFilesAccess() {
        if (Build.VERSION.SDK_INT >= 30) {
            val intent = Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION)
                .setData(Uri.parse("package:$packageName"))
            openAllFilesAccess.launch(intent)
        }
    }

    companion object {
        const val KEY_PORT = "port"
    }
}
