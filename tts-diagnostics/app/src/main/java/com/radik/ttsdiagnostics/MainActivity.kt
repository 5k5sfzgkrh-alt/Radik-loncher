package com.radik.ttsdiagnostics

import android.app.Activity
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.speech.tts.TextToSpeech
import android.speech.tts.Voice
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import java.util.Locale

class MainActivity : Activity() {
    private lateinit var reportView: TextView
    private var reportText = "Нажми «Собрать отчёт», чтобы проверить установленные движки и русские голоса."
    private var defaultTts: TextToSpeech? = null
    private var scanning = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        buildUi()
        initializeDefaultTts()
    }

    private fun buildUi() {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(28, 22, 28, 22)
            setBackgroundColor(0xFF101820.toInt())
        }
        val title = TextView(this).apply {
            text = "Проверка голоса Android"
            textSize = 25f
            setTextColor(0xFFFFFFFF.toInt())
        }
        val intro = TextView(this).apply {
            text = "Диагностика только читает сведения о синтезаторах речи. Настройки системы не меняются."
            textSize = 16f
            setTextColor(0xFFCAD5DF.toInt())
            setPadding(0, 10, 0, 14)
        }
        val scan = makeButton("Собрать отчёт") { scanEngines() }
        val test = makeButton("Прослушать штатный голос") { speakTest() }
        val share = makeButton("Отправить отчёт") { shareReport() }
        reportView = TextView(this).apply {
            text = reportText
            textSize = 15f
            setTextColor(0xFFEAF0F5.toInt())
            setTextIsSelectable(true)
            setPadding(0, 16, 0, 20)
        }
        root.addView(title)
        root.addView(intro)
        root.addView(scan)
        root.addView(test)
        root.addView(share)
        val scroll = ScrollView(this).apply { isFillViewport = true; addView(reportView) }
        root.addView(scroll, LinearLayout.LayoutParams(-1, 0, 1f))
        setContentView(root)
        scan.requestFocus()
    }

    private fun makeButton(label: String, action: () -> Unit): Button =
        Button(this).apply {
            text = label
            textSize = 16f
            isAllCaps = false
            gravity = Gravity.CENTER
            setOnClickListener { action() }
            layoutParams = LinearLayout.LayoutParams(-1, -2).apply {
                bottomMargin = 8
            }
        }

    private fun initializeDefaultTts() {
        defaultTts = TextToSpeech(this) { status ->
            if (status == TextToSpeech.SUCCESS) {
                val engine = defaultTts?.defaultEngine ?: "не определён"
                appendStatus("Штатный TextToSpeech готов. Движок: $engine")
            } else {
                appendStatus("Штатный TextToSpeech не удалось инициализировать (код $status).")
            }
        }
    }

    private fun speakTest() {
        val tts = defaultTts
        if (tts == null || tts.defaultEngine.isNullOrBlank()) {
            appendStatus("Синтезатор ещё не готов. Сначала нажми «Собрать отчёт».")
            return
        }
        val result = tts.setLanguage(Locale.forLanguageTag("ru-RU"))
        if (result == TextToSpeech.LANG_MISSING_DATA || result == TextToSpeech.LANG_NOT_SUPPORTED) {
            appendStatus("Тест не запущен: штатный движок не подтвердил поддержку русского языка.")
            return
        }
        tts.setSpeechRate(1.0f)
        tts.setPitch(1.0f)
        val speakResult = tts.speak(
            "Здравствуйте! Это проверка стандартного голоса Android. Как вам звучит мой голос?",
            TextToSpeech.QUEUE_FLUSH,
            null,
            "radik_tts_diagnostic_test"
        )
        appendStatus(if (speakResult == TextToSpeech.SUCCESS) "Запущен тест штатного голоса." else "Не удалось запустить озвучку: код $speakResult.")
    }

    private fun scanEngines() {
        if (scanning) return
        scanning = true
        reportView.text = "Сканирование движков синтеза речи…"
        val pm = packageManager
        val services = pm.queryIntentServices(
            Intent(TextToSpeech.Engine.INTENT_ACTION_TTS_SERVICE),
            0
        )
        val packages = services.mapNotNull { it.serviceInfo?.packageName }.distinct().sorted()
        val defaultEngine = Settings.Secure.getString(contentResolver, "tts_default_synth")
            ?: "(не задан в Settings.Secure)"
        val out = StringBuilder()
        out.appendLine("ОТЧЁТ ДИАГНОСТИКИ ANDROID TTS")
        out.appendLine("Устройство: ${Build.MANUFACTURER} ${Build.MODEL}")
        out.appendLine("Android: ${Build.VERSION.RELEASE} (SDK ${Build.VERSION.SDK_INT})")
        out.appendLine("Build fingerprint: ${Build.FINGERPRINT}")
        out.appendLine("Движок по умолчанию (Settings.Secure): $defaultEngine")
        out.appendLine("Найдено служб TTS: ${packages.size}")
        out.appendLine()

        if (packages.isEmpty()) {
            out.appendLine("Службы TTS через PackageManager не обнаружены.")
            finishScan(out.toString())
            return
        }
        scanNext(packages, 0, out)
    }

    private fun scanNext(packages: List<String>, index: Int, out: StringBuilder) {
        if (index >= packages.size) {
            finishScan(out.toString())
            return
        }
        val packageName = packages[index]
        out.appendLine("ДВИЖОК: $packageName")
        val probe = TtsProbe(applicationContext, packageName) { lines ->
            out.append(lines)
            out.appendLine()
            scanNext(packages, index + 1, out)
        }
        probe.start()
    }

    private fun finishScan(text: String) {
        scanning = false
        reportText = text
        reportView.text = text
    }

    private fun appendStatus(line: String) {
        if (!::reportView.isInitialized) return
        reportText = if (reportText.isBlank()) line else "$reportText\n\n$line"
        reportView.text = reportText
    }

    private fun shareReport() {
        val intent = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_SUBJECT, "Диагностика голоса Android TV")
            putExtra(Intent.EXTRA_TEXT, reportText)
        }
        startActivity(Intent.createChooser(intent, "Отправить отчёт"))
    }

    override fun onDestroy() {
        defaultTts?.stop()
        defaultTts?.shutdown()
        defaultTts = null
        super.onDestroy()
    }
}

private class TtsProbe(
    private val context: android.content.Context,
    private val packageName: String,
    private val onDone: (String) -> Unit
) {
    private val handler = Handler(Looper.getMainLooper())
    private var tts: TextToSpeech? = null
    private var finished = false
    private val timeout = Runnable {
        finish("  Инициализация: тайм-аут — движок не ответил за 12 секунд.")
    }

    fun start() {
        handler.postDelayed(timeout, 12_000L)
        try {
            tts = TextToSpeech(context, { status ->
                if (finished) return@TextToSpeech
                val engine = tts
                val result = StringBuilder()
                if (status != TextToSpeech.SUCCESS || engine == null) {
                    result.appendLine("  Инициализация: ошибка (код $status)")
                    finish(result.toString())
                    return@TextToSpeech
                }
                try {
                    val ru = Locale.forLanguageTag("ru-RU")
                    val langStatus = engine.isLanguageAvailable(ru)
                    result.appendLine("  Русский язык: ${languageStatusName(langStatus)}")
                    val voices: List<Voice> = engine.voices?.filter {
                        it.locale.language.equals("ru", ignoreCase = true)
                    }?.sortedBy { it.name } ?: emptyList()
                    result.appendLine("  Русских голосов в списке: ${voices.size}")
                    voices.forEach { voice ->
                        result.appendLine("  • ${voice.name}; locale=${voice.locale}; quality=${voice.quality}; latency=${voice.latency}; networkRequired=${voice.isNetworkConnectionRequired}; features=${voice.features.joinToString(",")}")
                    }
                    if (voices.isEmpty() && langStatus >= TextToSpeech.LANG_AVAILABLE) {
                        result.appendLine("  Движок принимает русский язык, но отдельные Voice-объекты не перечислены.")
                    }
                } catch (e: Exception) {
                    result.appendLine("  Ошибка чтения голосов: ${e.javaClass.simpleName}: ${e.message}")
                }
                finish(result.toString())
            }, packageName)
        } catch (e: Exception) {
            finish("  Инициализация: исключение ${e.javaClass.simpleName}: ${e.message}")
        }
    }

    private fun finish(text: String) {
        if (finished) return
        finished = true
        handler.removeCallbacks(timeout)
        tts?.shutdown()
        tts = null
        onDone(text)
    }

    private fun languageStatusName(status: Int): String = when (status) {
        TextToSpeech.LANG_AVAILABLE -> "полная поддержка"
        TextToSpeech.LANG_COUNTRY_AVAILABLE -> "поддержка языка и страны"
        TextToSpeech.LANG_COUNTRY_VAR_AVAILABLE -> "поддержка варианта языка"
        TextToSpeech.LANG_MISSING_DATA -> "нет голосовых данных"
        TextToSpeech.LANG_NOT_SUPPORTED -> "не поддерживается"
        else -> "неизвестный статус ($status)"
    }
}
