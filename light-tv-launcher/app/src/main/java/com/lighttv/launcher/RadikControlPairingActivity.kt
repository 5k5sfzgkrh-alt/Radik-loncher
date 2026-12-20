package com.lighttv.launcher

import android.app.Activity
import android.content.Intent
import android.media.projection.MediaProjectionManager
import android.media.projection.MediaProjectionConfig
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
    companion object {
        private const val REQUEST_SCREEN_CAPTURE = 4107
        const val EXTRA_AUTO_REQUEST_CAPTURE = "auto_request_screen_capture"
        const val EXTRA_REMOTE_TAB = "remote_tab"
    }
    private var autoRequestCapture = false
    private var captureRequestStarted = false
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
                    qr.setImageBitmap(makeQr(remoteLaunchUrl(url, intent.getStringExtra(EXTRA_REMOTE_TAB))))
                }
                status.text = if (intent.getStringExtra(EXTRA_REMOTE_TAB) == "files") "Готово · QR откроет проводник в Safari на iPhone" else "Готово · QR откроет пульт в браузере iPhone"
            } else {
                status.text = "Starting secure local server…"
                handler.postDelayed(this, 300L)
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        autoRequestCapture = intent.getBooleanExtra(EXTRA_AUTO_REQUEST_CAPTURE, false)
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
            text = "Radik Remote"
            textSize = 28f
            setTextColor(RadikMetroTheme.text)
            gravity = Gravity.CENTER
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
            text = "Разрешить видеотрансляцию"
            isAllCaps = false
            setTextColor(RadikMetroTheme.text)
            backgroundTintList = null
            background = RadikMetroTheme.tile(this@RadikControlPairingActivity, RadikMetroTheme.blue)
            setOnFocusChangeListener { view, focused -> view.background = RadikMetroTheme.tile(this@RadikControlPairingActivity, RadikMetroTheme.blue, focused) }
            setOnClickListener { requestScreenCapture() }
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

        val serviceIntent = Intent(this, RadikControlService::class.java)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) startForegroundService(serviceIntent)
        else startService(serviceIntent)
        handler.post(refresh)
        // Android 14 MediaProjection consent is single-use and is lost when the
        // app process/service is recreated. Request it automatically once per
        // pairing Activity session; a denial finishes this auto-launched Activity,
        // so this does not create a consent loop. The system "Start now" action
        // remains mandatory and cannot be bypassed by an app.
        if (autoRequestCapture && !RadikControlService.screenCaptureReady) {
            handler.postDelayed({ requestScreenCapture() }, 350L)
        }
    }

    private fun requestScreenCapture() {
        if (captureRequestStarted || isFinishing || isDestroyed) return
        captureRequestStarted = true
        if (autoRequestCapture) getSharedPreferences("radik_capture_state", MODE_PRIVATE).edit()
            .putBoolean("auto_prompt_attempted", true).putString("last_result", "pending").apply()
        status.text = "Подтверди системный запрос Android для автоматического видео на iPhone"
        val manager = getSystemService(MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        val captureIntent = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            manager.createScreenCaptureIntent(MediaProjectionConfig.createConfigForDefaultDisplay())
        } else {
            manager.createScreenCaptureIntent()
        }
        @Suppress("DEPRECATION")
        startActivityForResult(captureIntent, REQUEST_SCREEN_CAPTURE)
    }

    @Deprecated("Deprecated in Android API; retained for TV compatibility")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != REQUEST_SCREEN_CAPTURE) return
        if (resultCode != RESULT_OK || data == null) {
            captureRequestStarted = false
            getSharedPreferences("radik_capture_state", MODE_PRIVATE).edit().putString("last_result", "denied").apply()
            status.text = "Видеотрансляция не разрешена · кнопки пульта работают"
            if (autoRequestCapture) finish()
            return
        }
        getSharedPreferences("radik_capture_state", MODE_PRIVATE).edit().putString("last_result", "granted_pending_service").apply()
        val serviceIntent = Intent(this, RadikControlService::class.java).apply {
            action = RadikControlService.ACTION_START_SCREEN_CAPTURE
            putExtra(RadikControlService.EXTRA_PROJECTION_RESULT, resultCode)
            putExtra(RadikControlService.EXTRA_PROJECTION_DATA, data)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) startForegroundService(serviceIntent)
        else startService(serviceIntent)
        status.text = "Разрешение получено · проверяю запуск захвата"
        handler.postDelayed({
            if (isFinishing || isDestroyed) return@postDelayed
            val state = getSharedPreferences("radik_capture_state", MODE_PRIVATE)
            if (RadikControlService.screenCaptureReady) {
                state.edit().putString("last_result", "accepted").apply()
                status.text = "Разрешение принято · Chrome Remote подключится автоматически"
                if (autoRequestCapture) handler.postDelayed({ if (!isFinishing && !isDestroyed) finish() }, 500L)
            } else {
                captureRequestStarted = false
                state.edit().putString("last_result", "service_failed").apply()
                status.text = "Android не принял разрешение · повтори вручную"
            }
        }, 900L)
    }

    /** Keep the normal HTTP URL so the iPhone camera opens its default browser (Safari). */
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
        // Do not stop the foreground service: iPhone control must survive this Activity.
        super.onDestroy()
    }
}
