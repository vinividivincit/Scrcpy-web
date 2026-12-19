package io.github.scrcpyweb

import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Color
import android.os.Build
import android.os.Bundle
import android.view.View
import android.widget.ImageView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import com.google.zxing.BarcodeFormat
import com.google.zxing.qrcode.QRCodeWriter
import io.github.scrcpyweb.databinding.ActivityMainBinding
import io.github.scrcpyweb.service.MirrorService
import io.github.scrcpyweb.shizuku.ShizukuController
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private lateinit var appConfig: AppConfig
    private lateinit var shizukuController: ShizukuController

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        appConfig = AppConfig(this)
        shizukuController = ShizukuController(this).also { it.register() }

        requestNotificationPermissionIfNeeded()
        loadSettingsIntoUi()
        setupClickListeners()
        observeState()
    }

    override fun onResume() {
        super.onResume()
        shizukuController.refreshStatus()
    }

    override fun onDestroy() {
        shizukuController.unregister()
        super.onDestroy()
    }

    private fun requestNotificationPermissionIfNeeded() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS)
                != PackageManager.PERMISSION_GRANTED
            ) {
                ActivityCompat.requestPermissions(
                    this,
                    arrayOf(Manifest.permission.POST_NOTIFICATIONS),
                    2001
                )
            }
        }
    }

    private fun loadSettingsIntoUi() {
        val s = appConfig.load()
        binding.inputMaxSize.setText(s.maxSize.toString())
        binding.inputBitrate.setText(s.videoBitRateMbps.toString())
        binding.inputFps.setText(s.maxFps.toString())
        binding.switchAudio.isChecked = s.audioEnabled
        binding.switchStayAwake.isChecked = s.stayAwake
        binding.switchScreenOffClose.isChecked = s.powerOffOnClose
        binding.switchRequirePin.isChecked = s.requirePin
    }

    private fun saveSettingsFromUi() {
        val current = appConfig.load()
        val updated = current.copy(
            maxSize = binding.inputMaxSize.text.toString().toIntOrNull()?.coerceIn(0, 4096) ?: current.maxSize,
            videoBitRateMbps = binding.inputBitrate.text.toString().toIntOrNull()?.coerceIn(1, 50) ?: current.videoBitRateMbps,
            maxFps = binding.inputFps.text.toString().toIntOrNull()?.coerceIn(0, 120) ?: current.maxFps,
            audioEnabled = binding.switchAudio.isChecked,
            stayAwake = binding.switchStayAwake.isChecked,
            powerOffOnClose = binding.switchScreenOffClose.isChecked,
            requirePin = binding.switchRequirePin.isChecked
        )
        appConfig.save(updated)
    }

    private fun setupClickListeners() {
        binding.btnGrantShizuku.setOnClickListener {
            shizukuController.requestPermission()
        }

        binding.btnToggleServer.setOnClickListener {
            saveSettingsFromUi()
            if (MirrorService.state.value.running) {
                MirrorService.stop(this)
            } else {
                val st = shizukuController.refreshStatus()
                if (!st.binderAlive) {
                    Toast.makeText(this, "Start Shizuku first (via Wireless Debugging)", Toast.LENGTH_LONG).show()
                } else if (!st.permissionGranted) {
                    shizukuController.requestPermission()
                }
                MirrorService.start(this)
            }
        }

        binding.btnCopyHttps.setOnClickListener {
            copyToClipboard("ScrcpyWeb HTTPS URL", MirrorService.state.value.httpsUrl)
        }

        binding.btnCopyHttp.setOnClickListener {
            copyToClipboard("ScrcpyWeb HTTP URL", MirrorService.state.value.httpUrl)
        }

        binding.btnRegenPin.setOnClickListener {
            MirrorService.regeneratePin(this)
        }

        binding.btnShowQr.setOnClickListener {
            val st = MirrorService.state.value
            if (!st.running || st.httpsUrl.isEmpty()) return@setOnClickListener
            val qrUrl = if (st.requirePin && st.quickToken.isNotEmpty()) {
                "${st.httpsUrl}/?token=${st.quickToken}"
            } else {
                st.httpsUrl
            }
            showQrDialog(qrUrl)
        }

        binding.btnClearLogs.setOnClickListener {
            LogBuffer.clear()
        }
    }

    private fun observeState() {
        lifecycleScope.launch {
            shizukuController.status.collectLatest { st ->
                val text = when {
                    !st.binderAlive -> "Shizuku: Not running (start via Wireless Debugging)"
                    !st.permissionGranted -> "Shizuku: Running — permission needed"
                    st.serviceBound -> "Shizuku: Ready (shell uid=${st.shellUid})"
                    else -> "Shizuku: Ready"
                }
                binding.textShizukuStatus.text = text
                binding.btnGrantShizuku.visibility =
                    if (st.binderAlive && !st.permissionGranted) View.VISIBLE else View.GONE
            }
        }

        lifecycleScope.launch {
            MirrorService.state.collectLatest { st ->
                binding.btnToggleServer.text = if (st.running) "Stop Server" else "Start Server"
                binding.cardConnection.visibility = if (st.running) View.VISIBLE else View.GONE
                binding.textHttpsUrl.text = st.httpsUrl
                binding.textHttpUrl.text = st.httpUrl
                binding.textPin.text = if (st.requirePin) st.pin else "Disabled"
                binding.textViewers.text = buildString {
                    append("Viewers: ").append(st.viewerCount)
                    if (st.resolution.isNotEmpty()) append(" • ").append(st.resolution)
                    if (st.audioActive) append(" • Audio")
                }
                if (!st.lastError.isNullOrEmpty()) {
                    binding.textError.text = st.lastError
                    binding.textError.visibility = View.VISIBLE
                } else {
                    binding.textError.visibility = View.GONE
                }
            }
        }

        lifecycleScope.launch {
            LogBuffer.logs.collectLatest { text ->
                binding.textLogs.text = if (text.isEmpty()) "No logs yet." else text
            }
        }
    }

    private fun copyToClipboard(label: String, text: String) {
        if (text.isEmpty()) return
        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        cm.setPrimaryClip(ClipData.newPlainText(label, text))
        Toast.makeText(this, "Copied", Toast.LENGTH_SHORT).show()
    }

    private fun showQrDialog(url: String) {
        val size = 600
        val matrix = QRCodeWriter().encode(url, BarcodeFormat.QR_CODE, size, size)
        val bmp = Bitmap.createBitmap(size, size, Bitmap.Config.RGB_565)
        for (x in 0 until size) {
            for (y in 0 until size) {
                bmp.setPixel(x, y, if (matrix.get(x, y)) Color.BLACK else Color.WHITE)
            }
        }
        val iv = ImageView(this).apply {
            setImageBitmap(bmp)
            setPadding(32, 32, 32, 32)
            adjustViewBounds = true
        }
        AlertDialog.Builder(this)
            .setTitle("Scan to Open (HTTPS)")
            .setMessage("Accept the self-signed certificate warning once in your browser for WebCodecs low-latency mode.")
            .setView(iv)
            .setPositiveButton("Close", null)
            .show()
    }
}
