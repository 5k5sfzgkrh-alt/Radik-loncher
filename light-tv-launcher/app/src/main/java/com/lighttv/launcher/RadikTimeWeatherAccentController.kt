// RadikTimeWeatherAccentController.kt
// Легковесный модуль для Android TV (1 ГБ RAM, Android 14 / API 34):
// 1) Часы + дата + день недели (обновление раз в 30 сек, без утечек и фоновых сервисов)
// 2) Погода Open-Meteo без API-ключа в фоне + кэш в SharedPreferences на 3 часа
// 3) Выбор и сохранение акцентного цвета (пресеты + HEX) и градиента обоев

package com.lighttv.launcher

import android.content.Context
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.view.View
import android.widget.TextView
import androidx.annotation.ColorInt
import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.URL
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import kotlin.math.roundToInt

enum class RadikWallpaperPreset(
    val id: String,
    val labelRu: String,
    @ColorInt val startColor: Int,
    @ColorInt val endColor: Int,
    @ColorInt val bottomBarColor: Int
) {
    DEEP_BLUE(
        id = "deep_blue",
        labelRu = "Глубокий синий",
        startColor = Color.parseColor("#081426"),
        endColor = Color.parseColor("#122B4E"),
        bottomBarColor = Color.parseColor("#99071222")
    ),
    PURPLE(
        id = "purple",
        labelRu = "Фиолетовый",
        startColor = Color.parseColor("#140924"),
        endColor = Color.parseColor("#2E1452"),
        bottomBarColor = Color.parseColor("#99110720")
    ),
    EMERALD(
        id = "emerald",
        labelRu = "Изумрудный",
        startColor = Color.parseColor("#061E19"),
        endColor = Color.parseColor("#0D3F34"),
        bottomBarColor = Color.parseColor("#99051A15")
    ),
    GRAPHITE(
        id = "graphite",
        labelRu = "Графитовый",
        startColor = Color.parseColor("#101216"),
        endColor = Color.parseColor("#23272F"),
        bottomBarColor = Color.parseColor("#990D0F13")
    );

    fun toGradientDrawable(): GradientDrawable {
        return GradientDrawable(
            GradientDrawable.Orientation.TL_BR,
            intArrayOf(startColor, endColor)
        ).apply {
            cornerRadius = 0f
        }
    }

    fun toBottomScrimDrawable(): GradientDrawable {
        return GradientDrawable(
            GradientDrawable.Orientation.TOP_BOTTOM,
            intArrayOf(Color.TRANSPARENT, bottomBarColor)
        )
    }

    companion object {
        fun fromId(id: String?): RadikWallpaperPreset {
            return entries.firstOrNull { it.id == id } ?: DEEP_BLUE
        }
    }
}

object RadikAccentPresets {
    val items: List<Pair<String, Int>> = listOf(
        "Синий" to Color.parseColor("#3B82F6"),
        "Голубой" to Color.parseColor("#06B6D4"),
        "Фиолетовый" to Color.parseColor("#8B5CF6"),
        "Зелёный" to Color.parseColor("#10B981"),
        "Оранжевый" to Color.parseColor("#F59E0B"),
        "Розовый" to Color.parseColor("#EC4899")
    )

    fun parseHexOrDefault(rawHex: String?, @ColorInt fallback: Int = Color.parseColor("#3B82F6")): Int {
        if (rawHex.isNullOrBlank()) return fallback
        val normalized = rawHex.trim().let { if (it.startsWith("#")) it else "#$it" }
        return try {
            when (normalized.length) {
                7, 9 -> Color.parseColor(normalized)
                else -> fallback
            }
        } catch (_: IllegalArgumentException) {
            fallback
        }
    }

    fun toHexString(@ColorInt color: Int): String {
        return String.format(Locale.US, "#%06X", 0xFFFFFF and color)
    }
}

data class RadikWeatherConfig(
    val cityName: String = "Краснодар",
    val latitude: Double = 45.0355,
    val longitude: Double = 38.9753
) {
    fun isValid(): Boolean {
        return latitude in -90.0..90.0 && longitude in -180.0..180.0 &&
            !latitude.isNaN() && !longitude.isNaN()
    }

    fun sanitized(): RadikWeatherConfig {
        val cleanCity = cityName.trim().ifEmpty { "Краснодар" }
        val cleanLat = if (latitude in -90.0..90.0 && !latitude.isNaN()) latitude else 45.0355
        val cleanLon = if (longitude in -180.0..180.0 && !longitude.isNaN()) longitude else 38.9753
        return RadikWeatherConfig(cleanCity, cleanLat, cleanLon)
    }
}

data class RadikWeatherData(
    val cityName: String,
    val temperatureC: Int,
    val weatherCode: Int,
    val updatedAtMs: Long
) {
    fun summaryText(): String {
        val sign = if (temperatureC > 0) "+" else ""
        return "${iconForCode(weatherCode)} $sign${temperatureC}°C · ${labelForCode(weatherCode)} · $cityName"
    }

    companion object {
        fun iconForCode(code: Int): String = when (code) {
            0 -> "☀"
            1, 2 -> "⛅"
            3 -> "☁"
            45, 48 -> "🌫"
            51, 53, 55, 56, 57 -> "🌦"
            61, 63, 65, 66, 67, 80, 81, 82 -> "🌧"
            71, 73, 75, 77, 85, 86 -> "❄"
            95, 96, 99 -> "⛈"
            else -> "🌡"
        }

        fun labelForCode(code: Int): String = when (code) {
            0 -> "Ясно"
            1 -> "Малооблачно"
            2 -> "Переменная облачность"
            3 -> "Пасмурно"
            45, 48 -> "Туман"
            51, 53, 55 -> "Морось"
            56, 57 -> "Ледяная морось"
            61, 63, 65 -> "Дождь"
            66, 67 -> "Ледяной дождь"
            71, 73, 75, 77 -> "Снег"
            80, 81, 82 -> "Ливень"
            85, 86 -> "Снегопад"
            95, 96, 99 -> "Гроза"
            else -> "Погода"
        }
    }
}

class RadikTimeWeatherAccentController(
    context: Context,
    private val timeView: TextView,
    private val dateView: TextView,
    private val weatherView: TextView,
    private val rootContainer: View?,
    private val bottomBarView: View?,
    private val onAccentApplied: (accentColor: Int, wallpaper: RadikWallpaperPreset) -> Unit
) {
    private val appContext = context.applicationContext
    private val prefs = appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val mainHandler = Handler(Looper.getMainLooper())
    private val ioExecutor: ExecutorService = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "radik-weather-io").apply { isDaemon = true }
    }

    private val timeFormat = SimpleDateFormat("HH:mm", Locale.getDefault())
    private val dateFormat = SimpleDateFormat("EEE, d MMM", Locale.getDefault())

    private val clockRunnable = object : Runnable {
        override fun run() {
            updateClockNow()
            mainHandler.postDelayed(this, CLOCK_INTERVAL_MS)
        }
    }

    private var isRunning = false
    private var isFetchingWeather = false

    fun onStart() {
        applyThemeNow()
        updateClockNow()
        val cached = readCachedWeather()
        if (cached != null) {
            weatherView.text = cached.summaryText()
        } else {
            weatherView.text = "${getWeatherConfig().cityName} · Погода недоступна"
        }

        if (!isRunning) {
            isRunning = true
            mainHandler.removeCallbacks(clockRunnable)
            mainHandler.postDelayed(clockRunnable, CLOCK_INTERVAL_MS)
        }

        refreshWeatherIfNeeded(force = false)
    }

    fun onStop() {
        isRunning = false
        mainHandler.removeCallbacks(clockRunnable)
    }

    fun onDestroy() {
        onStop()
        mainHandler.removeCallbacksAndMessages(null)
        ioExecutor.shutdownNow()
    }

    fun updateClockNow() {
        val now = Date()
        timeView.text = timeFormat.format(now)
        dateView.text = dateFormat.format(now).replaceFirstChar {
            if (it.isLowerCase()) it.titlecase(Locale.getDefault()) else it.toString()
        }
    }

    fun getAccentColor(): Int {
        val style = RadikThemeManager.current(appContext)
        return if (RadikThemeManager.isLunaPalette(style)) RadikThemeManager.accent(appContext)
        else prefs.getInt(KEY_ACCENT_COLOR, Color.parseColor("#3B82F6"))
    }

    fun setAccentColor(@ColorInt color: Int) {
        prefs.edit().putInt(KEY_ACCENT_COLOR, color).apply()
        applyThemeNow()
    }

    fun setAccentHex(rawHex: String): Boolean {
        val parsed = RadikAccentPresets.parseHexOrDefault(rawHex, Int.MIN_VALUE)
        if (parsed == Int.MIN_VALUE) return false
        setAccentColor(parsed)
        return true
    }

    fun getWallpaperPreset(): RadikWallpaperPreset {
        val storedId = try { prefs.getString(KEY_WALLPAPER_ID, null) } catch (_: ClassCastException) { null }
        if (storedId != null) return RadikWallpaperPreset.fromId(storedId)
        val legacyPreset = when (prefs.getInt("wallpaper_style", 0)) {
            1 -> RadikWallpaperPreset.PURPLE
            2 -> RadikWallpaperPreset.EMERALD
            3 -> RadikWallpaperPreset.GRAPHITE
            else -> RadikWallpaperPreset.DEEP_BLUE
        }
        prefs.edit().putString(KEY_WALLPAPER_ID, legacyPreset.id).apply()
        return legacyPreset
    }

    fun setWallpaperPreset(preset: RadikWallpaperPreset) {
        prefs.edit().putString(KEY_WALLPAPER_ID, preset.id).apply()
        applyThemeNow()
    }

    fun applyThemeNow() {
        val accent = getAccentColor()
        val wallpaper = getWallpaperPreset()
        rootContainer?.background = wallpaper.toGradientDrawable()
        bottomBarView?.background = wallpaper.toBottomScrimDrawable()
        timeView.setShadowLayer(8f, 0f, 2f, Color.parseColor("#AA000000"))
        weatherView.setShadowLayer(6f, 0f, 2f, Color.parseColor("#AA000000"))
        onAccentApplied(accent, wallpaper)
    }

    fun getWeatherConfig(): RadikWeatherConfig {
        val city = prefs.getString(KEY_CITY_NAME, null) ?: prefs.getString("weather_city", "Краснодар") ?: "Краснодар"
        val legacyLat = prefs.getString("weather_latitude", "45.0355")?.toDoubleOrNull() ?: 45.0355
        val legacyLon = prefs.getString("weather_longitude", "38.9753")?.toDoubleOrNull() ?: 38.9753
        val lat = java.lang.Double.longBitsToDouble(prefs.getLong(KEY_LAT_BITS, java.lang.Double.doubleToRawLongBits(legacyLat)))
        val lon = java.lang.Double.longBitsToDouble(prefs.getLong(KEY_LON_BITS, java.lang.Double.doubleToRawLongBits(legacyLon)))
        return RadikWeatherConfig(city, lat, lon).sanitized()
    }

    fun saveWeatherConfigAndRefresh(cityName: String, latText: String, lonText: String): Boolean {
        val lat = latText.trim().replace(',', '.').toDoubleOrNull() ?: return false
        val lon = lonText.trim().replace(',', '.').toDoubleOrNull() ?: return false
        val candidate = RadikWeatherConfig(cityName, lat, lon)
        if (!candidate.isValid()) return false
        val clean = candidate.sanitized()
        prefs.edit()
            .putString(KEY_CITY_NAME, clean.cityName)
            .putLong(KEY_LAT_BITS, java.lang.Double.doubleToRawLongBits(clean.latitude))
            .putLong(KEY_LON_BITS, java.lang.Double.doubleToRawLongBits(clean.longitude))
            .remove(KEY_CACHE_TS)
            .apply()
        refreshWeatherIfNeeded(force = true)
        return true
    }

    fun refreshWeatherIfNeeded(force: Boolean) {
        val config = getWeatherConfig()
        val cached = readCachedWeather()
        val now = System.currentTimeMillis()
        val cacheFresh = cached != null &&
            cached.cityName == config.cityName &&
            (now - cached.updatedAtMs) < CACHE_TTL_MS

        if (!force && cacheFresh) {
            weatherView.text = cached!!.summaryText()
            return
        }

        if (isFetchingWeather) return
        isFetchingWeather = true
        if (cached == null) {
            weatherView.text = "${config.cityName} · Загрузка погоды..."
        }

        ioExecutor.execute {
            var connection: HttpURLConnection? = null
            try {
                val urlStr = String.format(
                    Locale.US,
                    "https://api.open-meteo.com/v1/forecast?latitude=%.4f&longitude=%.4f&current=temperature_2m,weather_code&timezone=auto",
                    config.latitude,
                    config.longitude
                )
                connection = (URL(urlStr).openConnection() as HttpURLConnection).apply {
                    requestMethod = "GET"
                    connectTimeout = 6000
                    readTimeout = 6000
                    setRequestProperty("User-Agent", "RadikTVLauncher/1.0")
                }

                val code = connection.responseCode
                if (code !in 200..299) {
                    throw IllegalStateException("HTTP $code")
                }

                val body = BufferedReader(InputStreamReader(connection.inputStream)).use { reader ->
                    reader.readText()
                }
                val json = JSONObject(body)
                val current = json.getJSONObject("current")
                val tempC = current.getDouble("temperature_2m").roundToInt()
                val wCode = current.optInt("weather_code", -1)

                val fetched = RadikWeatherData(
                    cityName = config.cityName,
                    temperatureC = tempC,
                    weatherCode = wCode,
                    updatedAtMs = System.currentTimeMillis()
                )
                writeCachedWeather(fetched)

                mainHandler.post {
                    weatherView.text = fetched.summaryText()
                }
            } catch (_: Throwable) {
                val fallback = readCachedWeather()
                mainHandler.post {
                    weatherView.text = fallback?.summaryText()
                        ?: "${config.cityName} · Нет сети"
                }
            } finally {
                connection?.disconnect()
                isFetchingWeather = false
            }
        }
    }

    private fun readCachedWeather(): RadikWeatherData? {
        val ts = prefs.getLong(KEY_CACHE_TS, prefs.getLong("weather_cached_at", 0L))
        if (ts <= 0L) return null
        val city = prefs.getString(KEY_CACHE_CITY, null) ?: getWeatherConfig().cityName
        val legacyTemp = prefs.getString("weather_temperature", null)?.toDoubleOrNull()?.roundToInt() ?: Int.MIN_VALUE
        val temp = prefs.getInt(KEY_CACHE_TEMP, legacyTemp)
        if (temp == Int.MIN_VALUE) return null
        val wCode = prefs.getInt(KEY_CACHE_CODE, prefs.getInt("weather_code", -1))
        if (wCode < 0) return null
        return RadikWeatherData(city, temp, wCode, ts)
    }

    private fun writeCachedWeather(data: RadikWeatherData) {
        prefs.edit()
            .putString(KEY_CACHE_CITY, data.cityName)
            .putInt(KEY_CACHE_TEMP, data.temperatureC)
            .putInt(KEY_CACHE_CODE, data.weatherCode)
            .putLong(KEY_CACHE_TS, data.updatedAtMs)
            .putString("weather_temperature", data.temperatureC.toString())
            .putInt("weather_code", data.weatherCode)
            .putLong("weather_cached_at", data.updatedAtMs)
            .apply()
    }

    companion object {
        private const val PREFS_NAME = "radik_home_preferences"
        private const val CLOCK_INTERVAL_MS = 30_000L
        private const val CACHE_TTL_MS = 3L * 60L * 60L * 1000L

        private const val KEY_ACCENT_COLOR = "accent_color"
        private const val KEY_WALLPAPER_ID = "wallpaper_preset_id"
        private const val KEY_CITY_NAME = "weather_city_name"
        private const val KEY_LAT_BITS = "weather_lat_bits"
        private const val KEY_LON_BITS = "weather_lon_bits"

        private const val KEY_CACHE_CITY = "weather_cache_city"
        private const val KEY_CACHE_TEMP = "weather_cache_temp"
        private const val KEY_CACHE_CODE = "weather_cache_code"
        private const val KEY_CACHE_TS = "weather_cache_ts"
    }
}