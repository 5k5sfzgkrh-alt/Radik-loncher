package com.radik.filetransfer

import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.Typeface
import android.net.wifi.WifiManager
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.WindowManager
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import java.net.Inet4Address
import java.net.NetworkInterface

class MainActivity : Activity() {
    private lateinit var addressView: TextView
    private lateinit var statusView: TextView
    private val handler = Handler(Looper.getMainLooper())
    private val refresh = object : Runnable {
        override fun run() {
            val ip = localIp()
            addressView.text = if (ip == null) "Подключи телевизор к Wi-Fi" else "http://$ip:8765"
            statusView.text = TransferServerService.statusText
            handler.postDelayed(this, 1000)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        startForegroundService(Intent(this, TransferServerService::class.java))

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(36, 24, 36, 24)
            setBackgroundColor(0xFF101820.toInt())
        }
        fun text(value: String, size: Float, bold: Boolean = false) = TextView(this).apply {
            text = value
            textSize = size
            setTextColor(0xFFFFFFFF.toInt())
            gravity = Gravity.CENTER
            if (bold) setTypeface(null, Typeface.BOLD)
            setPadding(8, 10, 8, 10)
        }
        root.addView(text("Трансфер файлов", 30f, true))
        root.addView(text("Открой адрес ниже в Safari на iPhone, выбери APK и отправь его на телевизор.", 18f))
        addressView = text("Получаю адрес Wi-Fi…", 25f, true)
        root.addView(addressView)
        val copy = Button(this).apply {
            this.text = "Скопировать адрес"
            setOnClickListener {
                val value = addressView.text.toString()
                if (value.startsWith("http")) {
                    (getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager)
                        .setPrimaryClip(ClipData.newPlainText("Адрес передачи", value))
                }
            }
        }
        root.addView(copy)
        statusView = text("Запуск приёмника…", 16f)
        root.addView(statusView)
        root.addView(text("Файлы сохраняются в Download/Трансфер файлов", 16f))
        root.addView(text("Не закрывай это приложение во время передачи.", 14f))
        setContentView(root)
    }

    override fun onResume() {
        super.onResume()
        handler.post(refresh)
    }

    override fun onPause() {
        handler.removeCallbacks(refresh)
        super.onPause()
    }

    private fun localIp(): String? {
        try {
            val wifi = applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
            val raw = wifi.connectionInfo.ipAddress
            if (raw != 0) return listOf(raw and 255, raw shr 8 and 255, raw shr 16 and 255, raw shr 24 and 255).joinToString(".")
        } catch (_: Exception) { }
        return try {
            NetworkInterface.getNetworkInterfaces().toList()
                .flatMap { it.inetAddresses.toList() }
                .firstOrNull { it is Inet4Address && !it.isLoopbackAddress && it.hostAddress?.startsWith("169.254.") != true }
                ?.hostAddress
        } catch (_: Exception) { null }
    }
}
