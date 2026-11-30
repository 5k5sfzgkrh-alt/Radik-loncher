package com.lighttv.launcher

import android.app.Activity
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Color
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import com.google.zxing.BarcodeFormat
import com.google.zxing.qrcode.QRCodeWriter

/** QR pairing screen. The foreground server is owned by RadikControlService, not this Activity. */
class RadikControlPairingActivity : Activity() {
    private lateinit var status: TextView
    private lateinit var qr: ImageView
    private lateinit var address: TextView
    private val handler = Handler(Looper.getMainLooper())
    private val refresh = object : Runnable {
        override fun run() {
            val url = RadikControlService.serverUrl
            if (RadikControlService.serverReady && url.isNotBlank()) {
                if (address.text.toString() != url) {
                    address.text = url
                    qr.setImageBitmap(makeQr(url))
                }
                status.text = "Пульт активен · сервер продолжит работу после выхода"
            } else {
                status.text = "Запуск защищённого локального сервера…"
                handler.postDelayed(this, 300L)
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.statusBarColor = Color.rgb(16, 24, 32)
        window.navigationBarColor = Color.rgb(16, 24, 32)
        @Suppress("DEPRECATION")
        window.decorView.systemUiVisibility = View.SYSTEM_UI_FLAG_FULLSCREEN or
            View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(32, 20, 32, 20)
            setBackgroundColor(Color.rgb(16, 24, 32))
        }
        root.addView(TextView(this).apply {
            text = "RADIK CONTROL"
            textSize = 28f
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
        })
        root.addView(TextView(this).apply {
            text = "1. Подключи iPhone к той же сети Wi-Fi.\n2. Один раз отсканируй QR-код и открой ссылку в Safari.\n3. В Safari нажми «Поделиться» → «На экран Домой» → «Добавить».\n4. В дальнейшем запускай пульт с иконки Радик на экране iPhone — он откроется отдельным окном, без новой вкладки Safari.\n\nСсылка и QR-код сохраняются между перезапусками сервиса."
            textSize = 16f
            setTextColor(Color.LTGRAY)
            gravity = Gravity.CENTER
            setPadding(8, 14, 8, 14)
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
            setTextColor(Color.rgb(0, 190, 120))
            gravity = Gravity.CENTER
            setPadding(8, 4, 8, 10)
        }
        root.addView(status)
        root.addView(Button(this).apply {
            text = "Вернуться в Радик"
            isAllCaps = false
            setOnClickListener { finish() }
        })
        setContentView(root)

        val serviceIntent = Intent(this, RadikControlService::class.java)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) startForegroundService(serviceIntent)
        else startService(serviceIntent)
        handler.post(refresh)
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
        // Do not stop the foreground service: iPhone control must survive this Activity.
        super.onDestroy()
    }
}
