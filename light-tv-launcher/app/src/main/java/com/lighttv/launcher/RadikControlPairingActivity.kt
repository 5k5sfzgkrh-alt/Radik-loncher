package com.lighttv.launcher

import android.app.Activity
import android.app.AlertDialog
import android.net.Uri
import android.provider.Settings
import android.graphics.Bitmap
import android.graphics.Color
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import com.google.zxing.BarcodeFormat
import com.google.zxing.qrcode.QRCodeWriter

/** QR pairing for the persistent local iPhone remote. No screen mirroring or capture permission. */
class RadikControlPairingActivity : Activity() {
    companion object {
        const val EXTRA_REMOTE_TAB = "remote_tab"
    }
    private lateinit var status: TextView
    private lateinit var qr: ImageView
    private lateinit var address: TextView
    private var overlayPromptShown = false
    private val handler = android.os.Handler(android.os.Looper.getMainLooper())
    private val refresh = object : Runnable {
        override fun run() {
            val statusInfo = RadikRemoteIpc.status(this@RadikControlPairingActivity)
            val url = statusInfo.getString("url").orEmpty()
            if (statusInfo.getBoolean("ready") && url.isNotBlank()) {
                if (address.text.toString() != url) {
                    address.text = url
                    qr.setImageBitmap(makeQr(remoteLaunchUrl(url, intent.getStringExtra(EXTRA_REMOTE_TAB))))
                }
                status.text = if (intent.getStringExtra(EXTRA_REMOTE_TAB) == "files")
                    "Готово · QR откроет файлы в Safari на iPhone"
                else "Готово · QR откроет системный тачпад Radik"
            } else {
                status.text = "Запуск локального сервера…"
                handler.postDelayed(this, 300L)
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.statusBarColor = RadikMetroTheme.background
        window.navigationBarColor = RadikMetroTheme.background
        @Suppress("DEPRECATION")
        window.decorView.systemUiVisibility = View.SYSTEM_UI_FLAG_FULLSCREEN or
            View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(32, 20, 32, 20)
            setBackground(RadikThemeManager.wallpaper(this@RadikControlPairingActivity))
        }
        root.addView(TextView(this).apply {
            text = "RADIK REMOTE"
            textSize = 28f
            setTextColor(RadikMetroTheme.text)
            gravity = Gravity.CENTER
        })
        root.addView(TextView(this).apply {
            text = "Тачпад · ввод текста · управление всей системой"
            textSize = 15f
            setTextColor(Color.LTGRAY)
            gravity = Gravity.CENTER
            setPadding(8, 8, 8, 12)
        })
        qr = ImageView(this).apply { adjustViewBounds = true; scaleType = ImageView.ScaleType.FIT_CENTER }
        root.addView(qr, LinearLayout.LayoutParams(260, 260))
        address = TextView(this).apply {
            textSize = 13f
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
            setPadding(8, 10, 8, 4)
        }
        root.addView(address)
        status = TextView(this).apply {
            text = "Запуск сервера…"
            textSize = 14f
            setTextColor(RadikMetroTheme.teal)
            gravity = Gravity.CENTER
            setPadding(8, 4, 8, 10)
        }
        root.addView(status)
        root.addView(Button(this).apply {
            text = "Настроить клавиатуру Radik"
            isAllCaps = false
            setTextColor(RadikMetroTheme.text)
            backgroundTintList = null
            background = RadikMetroTheme.tile(RadikMetroTheme.blue)
            setOnFocusChangeListener { view, focused -> view.background = RadikMetroTheme.tile(RadikMetroTheme.blue, focused) }
            setOnClickListener {
                try {
                    startActivity(android.content.Intent(android.provider.Settings.ACTION_INPUT_METHOD_SETTINGS))
                } catch (_: Exception) {
                    startActivity(android.content.Intent(android.provider.Settings.ACTION_SETTINGS))
                }
            }
        })
        root.addView(TextView(this).apply {
            text = "Для ввода текста с iPhone один раз включи «Клавиатура Радик» в настройках ввода Android."
            textSize = 12f
            setTextColor(Color.LTGRAY)
            gravity = Gravity.CENTER
            setPadding(12, 8, 12, 8)
        })
        root.addView(Button(this).apply {
            text = "Вернуться в Радик"
            isAllCaps = false
            setTextColor(RadikMetroTheme.text)
            backgroundTintList = null
            background = RadikMetroTheme.tile(RadikMetroTheme.blue)
            setOnFocusChangeListener { view, focused -> view.background = RadikMetroTheme.tile(RadikMetroTheme.blue, focused) }
            setOnClickListener { finish() }
        })
        setContentView(root)

        val serviceIntent = android.content.Intent(this, RadikControlService::class.java)
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O) startForegroundService(serviceIntent)
        else startService(serviceIntent)
        handler.post(refresh)
    }

    override fun onResume() {
        super.onResume()
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.M &&
            !Settings.canDrawOverlays(this) && !overlayPromptShown
        ) {
            overlayPromptShown = true
            AlertDialog.Builder(this)
                .setTitle("Разрешить системный курсор")
                .setMessage("Чтобы курсор Radik отображался поверх любых приложений телевизора, разреши Radik показывать окна поверх других приложений. Это не включает трансляцию или запись экрана.")
                .setPositiveButton("Открыть настройки") { _, _ ->
                    try {
                        startActivity(
                            android.content.Intent(
                                Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                                Uri.parse("package:$packageName")
                            )
                        )
                    } catch (_: Exception) {
                        startActivity(android.content.Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION))
                    }
                }
                .setNegativeButton("Позже", null)
                .show()
        } else if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.M &&
            Settings.canDrawOverlays(this) && ::status.isInitialized
        ) {
            status.text = "Разрешение системного курсора активно · управление всей системой"
        }
    }

    private fun remoteLaunchUrl(value: String, tab: String?): String {
        if (tab != "files") return value
        val separator = if (value.contains("?")) "&" else "?"
        return value + separator + "tab=files"
    }

    private fun makeQr(value: String): Bitmap {
        val matrix = QRCodeWriter().encode(value, BarcodeFormat.QR_CODE, 520, 520)
        return Bitmap.createBitmap(520, 520, Bitmap.Config.RGB_565).also { bitmap ->
            for (y in 0 until 520) for (x in 0 until 520) {
                bitmap.setPixel(x, y, if (matrix[x, y]) Color.BLACK else Color.WHITE)
            }
        }
    }

    override fun onDestroy() {
        handler.removeCallbacks(refresh)
        super.onDestroy()
    }
}
