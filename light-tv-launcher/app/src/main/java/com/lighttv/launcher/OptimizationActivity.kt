package com.lighttv.launcher

import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.graphics.Color
import android.net.Uri
import android.os.Bundle
import android.text.TextWatcher
import android.text.Editable
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import java.util.concurrent.TimeUnit

/**
 * TV system audit. Inventory and service/process inspection are read-only.
 * System/vendor packages are never disabled from this screen until a device-specific
 * replacement and dependency assessment has been verified.
 */
class OptimizationActivity : Activity() {
    private val bg = Color.rgb(16, 24, 32)
    private val surface = Color.rgb(35, 45, 55)
    private val blue = Color.rgb(0, 120, 215)
    private val teal = Color.rgb(0, 145, 135)
    private val orange = Color.rgb(205, 105, 25)
    private val red = Color.rgb(170, 45, 50)
    private val white = Color.WHITE
    private val grey = Color.rgb(190, 205, 218)
    private val prefs by lazy { getSharedPreferences("radik_optimization", MODE_PRIVATE) }

    private lateinit var body: LinearLayout
    private var packages = emptyList<PackageRow>()
    private var systemPackages = emptySet<String>()
    private var disabledPackages = emptySet<String>()
    private var serviceDump = ""
    private var serviceRegistryDump = ""
    private var halDump = ""
    private var processDump = ""
    private var rootConfirmed = false
    private var filter = Filter.ALL
    private var searchText = ""

    private enum class Filter { ALL, SYSTEM, USER, PROTECTED }
    private data class PackageRow(
        val name: String,
        val label: String,
        val system: Boolean,
        val disabled: Boolean,
        val protected: Boolean
    )
    private data class ProcessRow(
        val user: String,
        val pid: Int,
        val name: String,
        val packageRow: PackageRow?,
        val protected: Boolean
    )

    private val protectedExact = setOf(
        "android",
        "com.android.systemui",
        "com.android.settings",
        "com.android.providers.settings",
        "com.android.providers.media",
        "com.android.providers.tv",
        "com.android.permissioncontroller",
        "com.android.packageinstaller",
        "com.android.shell",
        "com.android.inputdevices",
        "com.android.bluetooth",
        "com.android.networkstack",
        "com.android.networkstack.tethering",
        "com.android.keychain",
        "com.android.providers.downloads",
        "com.android.providers.downloads.ui",
        "com.google.android.gms",
        "com.google.android.webview",
        "com.android.webview",
        "com.android.vending",
        "com.radik.launcher.tv.standalone"
    )

    private val protectedTokens = listOf(
        "systemui", "settingsprovider", "permissioncontroller", "packageinstaller",
        "networkstack", "bluetooth", "inputmethod", "inputdevices", "keychain",
        "telephony", "phone", "launcher", "tvprovider", "media.provider",
        "wifi", "connectivity", "surfaceflinger", "audioserver"
    )

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.statusBarColor = bg
        window.navigationBarColor = bg
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(22, 14, 22, 14)
            setBackgroundColor(bg)
        }
        root.addView(TextView(this).apply {
            text = "СИСТЕМА И ОПТИМИЗАЦИЯ"
            textSize = 25f
            setTextColor(white)
            setPadding(4, 8, 4, 6)
        })
        root.addView(TextView(this).apply {
            text = "Аудит приложений, служб и процессов. Проверка не меняет систему. APK, разделы и файлы не удаляются."
            textSize = 13f
            setTextColor(grey)
            setPadding(4, 4, 4, 12)
        })
        val scroll = ScrollView(this).apply { isFillViewport = true; overScrollMode = View.OVER_SCROLL_NEVER }
        body = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        scroll.addView(body)
        root.addView(scroll, LinearLayout.LayoutParams(-1, 0, 1f))
        root.addView(actionButton("← НАЗАД", surface) { finish() })
        setContentView(root)
        renderLoading("Подготовка аудита…")
        scanDevice()
    }

    private fun scanDevice() {
        renderLoading("Проверяю ROOT и инвентаризирую пакеты…")
        rootCommand(listOf("id")) { rootCode, rootOutput ->
            rootConfirmed = rootCode == 0 && rootOutput.contains("uid=0")
            if (!rootConfirmed) {
                renderRootUnavailable(rootOutput)
                return@rootCommand
            }
            rootCommand(listOf("pm", "list", "packages")) { allCode, allOutput ->
                rootCommand(listOf("pm", "list", "packages", "-s")) { sysCode, sysOutput ->
                    rootCommand(listOf("pm", "list", "packages", "-d")) { disabledCode, disabledOutput ->
                        rootCommand(listOf("dumpsys", "activity", "services")) { _, services ->
                            rootCommand(listOf("dumpsys", "-l")) { _, serviceRegistry ->
                                rootCommand(listOf("lshal")) { _, hals ->
                                    rootCommand(listOf("ps", "-A", "-o", "USER,PID,NAME")) { _, processes ->
                                        if (allCode != 0 || sysCode != 0 || disabledCode != 0) {
                                            renderError("Не удалось получить полный список пакетов",
                                                "pm list packages: $allCode\npm list packages -s: $sysCode\npm list packages -d: $disabledCode\n\n$allOutput\n$sysOutput\n$disabledOutput")
                                            return@rootCommand
                                        }
                                        systemPackages = parsePackages(sysOutput).toSet()
                                        disabledPackages = parsePackages(disabledOutput).toSet()
                                        serviceDump = services
                                        serviceRegistryDump = serviceRegistry
                                        halDump = hals
                                        processDump = processes
                                        packages = parsePackages(allOutput).map { pkg ->
                                            val app = try { packageManager.getApplicationInfo(pkg, 0) } catch (_: Exception) { null }
                                            val label = try { app?.loadLabel(packageManager)?.toString()?.takeIf { it.isNotBlank() } ?: pkg } catch (_: Exception) { pkg }
                                            val isSystem = pkg in systemPackages || app == null || (app.flags and ApplicationInfo.FLAG_SYSTEM) != 0
                                            PackageRow(pkg, label, isSystem, pkg in disabledPackages, isProtected(pkg))
                                        }.sortedWith(compareBy<PackageRow>({ it.protected.not() }, { it.system.not() }, { it.label.lowercase() }))
                                        runOnUiThread { renderAudit() }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    private fun parsePackages(output: String): List<String> = output.lineSequence()
        .map { it.trim().removePrefix("package:").substringBefore("=") }
        .filter { it.matches(Regex("[A-Za-z0-9_.]+")) }
        .distinct().toList()

    private fun isProtected(pkg: String): Boolean {
        val p = pkg.lowercase()
        return pkg in protectedExact || protectedTokens.any { p.contains(it) } ||
            p.startsWith("com.hisilicon.") && listOf("system", "display", "audio", "video", "tv", "hdmi", "input", "wifi", "bluetooth").any { p.contains(it) }
    }

    private fun renderLoading(message: String) {
        body.removeAllViews()
        body.addView(info(message))
    }

    private fun renderRootUnavailable(output: String) {
        body.removeAllViews()
        body.addView(status("ROOT НЕ ПОДТВЕРЖДЁН", red))
        body.addView(info("Инвентаризация с повышенными правами не выполнена. Никаких изменений не сделано.\n\nОтвет su 0 id:\n$output"))
        body.addView(actionButton("ПОВТОРИТЬ ПРОВЕРКУ", teal) { scanDevice() })
    }

    private fun renderError(title: String, details: String) {
        body.removeAllViews()
        body.addView(status(title, red))
        body.addView(info(details.take(12000)))
        body.addView(actionButton("ПОВТОРИТЬ АУДИТ", teal) { scanDevice() })
    }

    private fun renderAudit() {
        if (isFinishing || isDestroyed) return
        body.removeAllViews()
        val userCount = packages.count { !it.system }
        val systemCount = packages.size - userCount
        body.addView(status("ROOT подтверждён · пакетов: ${packages.size} · системных: $systemCount · пользовательских: $userCount", teal))
        body.addView(info("Категории: ЗАЩИЩЁННЫЕ — не отключать; СИСТЕМНЫЕ — требуется проверка платы и зависимостей; ПОЛЬЗОВАТЕЛЬСКИЕ — можно отдельно оценить. Само наличие пакета не доказывает, что он безопасен для отключения."))
        body.addView(actionButton("ОБНОВИТЬ ПОЛНЫЙ АУДИТ", teal) { scanDevice() })
        body.addView(actionButton("ЗАПУЩЕННЫЕ СЛУЖБЫ ПРИЛОЖЕНИЙ", blue) {
            showLongText("Службы Android · dumpsys activity services", serviceDump, 18000)
        })
        body.addView(actionButton("СИСТЕМНЫЕ СЛУЖБЫ ANDROID", blue) {
            showLongText("Список служб · dumpsys -l", serviceRegistryDump, 16000)
        })
        body.addView(actionButton("VENDOR HAL / HARDWARE SERVICES", blue) {
            showLongText("HAL · lshal (если поддерживается прошивкой)", halDump, 16000)
        })
        body.addView(actionButton("ПРОЦЕССЫ · УПРАВЛЕНИЕ", blue) {
            showProcessManager()
        })
        body.addView(actionButton("ПРАВИЛА БЕЗОПАСНОСТИ", orange) {
            showLongText("Правила аудита",
                "ПОДТВЕРЖДЁННЫЕ защищённые пакеты не отключаются.\n\nСИСТЕМНЫЕ и vendor-пакеты не отключаются автоматически: для этого нужны точная модель платы, назначение компонента, подтверждённая замена и проверка зависимостей.\n\nAndroid не предоставляет универсального полного графа обратных зависимостей. dumpsys package и список служб помогают выявить связи, но не доказывают отсутствие всех вызовов.\n\nОтключение пользовательского пакета доступно только после просмотра его сведений и отдельного подтверждения. Восстановление — через pm enable. Удаление APK, изменение system/vendor, boot/recovery/vbmeta/DTB/DTBO запрещено этим разделом.", 12000)
        })
        val search = EditText(this).apply {
            hint = "Поиск по названию или package ID"
            setSingleLine(true)
            setTextColor(white)
            setHintTextColor(grey)
            setPadding(12, 8, 12, 8)
            setText(searchText)
            setBackgroundColor(surface)
            addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                    searchText = s?.toString().orEmpty()
                    renderPackageList()
                }
                override fun afterTextChanged(s: Editable?) = Unit
            })
        }
        body.addView(search, LinearLayout.LayoutParams(-1, 48).apply { setMargins(0, 8, 0, 8) })
        val filters = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        listOf("ВСЕ" to Filter.ALL, "СИСТЕМА" to Filter.SYSTEM, "ПОЛЬЗ." to Filter.USER, "ЗАЩИТА" to Filter.PROTECTED).forEach { (label, value) ->
            filters.addView(actionButton(label, if (filter == value) teal else surface) {
                filter = value
                renderPackageList()
            }, LinearLayout.LayoutParams(0, 44, 1f).apply { setMargins(2, 2, 2, 6) })
        }
        body.addView(filters)
        val list = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; tag = "package-list" }
        body.addView(list)
        renderPackageList()
        body.addView(info("Список обновлён из Package Manager. Для просмотра деталей нажмите на пакет. В разделе «Процессы · управление» у каждого некрасного процесса есть отдельное действие."))
    }

    private fun renderPackageList() {
        val list = body.findViewWithTag<LinearLayout>("package-list") ?: return
        list.removeAllViews()
        val q = searchText.trim().lowercase()
        val visible = packages.filter { row ->
            (q.isBlank() || row.name.lowercase().contains(q) || row.label.lowercase().contains(q)) &&
            when (filter) {
                Filter.ALL -> true
                Filter.SYSTEM -> row.system
                Filter.USER -> !row.system
                Filter.PROTECTED -> row.protected
            }
        }
        list.addView(info("Найдено: ${visible.size}"))
        visible.forEach { row ->
            val category = when {
                row.protected -> "ЗАПРЕЩЕНО ОТКЛЮЧАТЬ"
                row.system -> "УСЛОВНОЕ · НУЖЕН АУДИТ"
                else -> "КАНДИДАТ НА ОЦЕНКУ"
            }
            val item = actionButton("${row.label}\n$category · ${row.name}${if (row.disabled) " · ОТКЛЮЧЕНО" else ""}", if (row.protected) red else if (row.system) surface else blue) {
                inspectPackage(row)
            }
            item.textSize = 12f
            item.gravity = android.view.Gravity.START or android.view.Gravity.CENTER_VERTICAL
            list.addView(item, LinearLayout.LayoutParams(-1, 62).apply { setMargins(0, 3, 0, 3) })
        }
        if (visible.isEmpty()) list.addView(info("По этому фильтру ничего не найдено."))
    }

    private fun parseProcessRows(output: String): List<ProcessRow> {
        val lines = output.lineSequence().map { it.trim() }.filter { it.isNotBlank() }.toList()
        return lines.drop(1).mapNotNull { line ->
            val columns = line.split(Regex("\\s+"), limit = 3)
            if (columns.size < 3) return@mapNotNull null
            val pid = columns[1].toIntOrNull() ?: return@mapNotNull null
            val user = columns[0]
            val name = columns[2].substringBefore(" ")
            val pkg = packages.firstOrNull { row ->
                name == row.name || name.startsWith(row.name + ":")
            }
            val lower = name.lowercase()
            val protectedProcessTokens = listOf(
                "init", "kthreadd", "kworker", "rcu_", "migration", "watchdog",
                "servicemanager", "hwservicemanager", "vndservicemanager",
                "surfaceflinger", "system_server", "zygote", "zygote64",
                "audioserver", "cameraserver", "mediaserver", "media.swcodec",
                "netd", "vold", "logd", "ueventd", "lmkd", "installd",
                "keystore", "gatekeeper", "wificond", "hostapd"
            )
            val privilegedUser = user in setOf("root", "system", "radio", "media", "wifi", "bluetooth", "graphics", "secure", "shell")
            val protected = pid <= 2 || privilegedUser ||
                protectedProcessTokens.any { lower == it || lower.startsWith("${it}.") || lower.startsWith("${it}-") } ||
                (pkg?.protected == true)
            ProcessRow(user, pid, name, pkg, protected)
        }.distinctBy { it.pid }.sortedBy { it.name.lowercase() }
    }

    private fun showProcessManager() {
        val rows = parseProcessRows(processDump)
        val panel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(12, 8, 12, 8)
        }
        panel.addView(info("Красные строки — защищённые: действий нет, процессы не завершаются и пакеты не отключаются. Для остальных доступно отключение приложения или временное завершение процесса."))
        panel.addView(actionButton("ОБНОВИТЬ СПИСОК", teal) { scanDevice() })
        val disabled = packages.filter { it.disabled }
        if (disabled.isNotEmpty()) {
            panel.addView(info("ОТКЛЮЧЁННЫЕ ПАКЕТЫ · ${disabled.size}"))
            disabled.forEach { row ->
                val restore = actionButton("ВОССТАНОВИТЬ · ${row.label}\n${row.name}", teal) {
                    confirmRestore(row)
                }
                restore.textSize = 11f
                panel.addView(restore, LinearLayout.LayoutParams(-1, 54).apply { setMargins(0, 3, 0, 3) })
            }
        }
        panel.addView(info("ЗАПУЩЕННЫЕ ПРОЦЕССЫ · ${rows.size}"))
        rows.forEach { row ->
            val state = when {
                row.protected -> "ЗАЩИЩЁН · НЕ ТРОГАТЬ"
                row.packageRow != null -> if (row.packageRow.system) "СИСТЕМНЫЙ ПАКЕТ · ОТКЛЮЧЕНИЕ С ПОДТВЕРЖДЕНИЕМ" else "ПРИЛОЖЕНИЕ · МОЖНО ОТКЛЮЧИТЬ"
                else -> "ОТДЕЛЬНЫЙ ПРОЦЕСС · ЗАВЕРШЕНИЕ ВРЕМЕННОЕ"
            }
            val item = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(8, 7, 8, 7)
                setBackgroundColor(if (row.protected) red else surface)
            }
            item.addView(TextView(this).apply {
                text = "${row.name}\nPID ${row.pid} · ${row.user}\n$state"
                textSize = 12f
                setTextColor(white)
            })
            if (!row.protected) {
                val action = if (row.packageRow != null) {
                    actionButton("ОТКЛЮЧИТЬ ПРИЛОЖЕНИЕ", orange) { confirmDisableFromProcess(row.packageRow) }
                } else {
                    actionButton("ЗАВЕРШИТЬ ПРОЦЕСС", orange) { confirmTerminateProcess(row) }
                }
                action.textSize = 11f
                item.addView(action)
            } else {
                item.addView(TextView(this).apply {
                    text = "ЗАЩИЩЁННЫЙ ПРОЦЕСС — НИКАКИХ КОМАНД НЕ ВЫПОЛНЯЕТСЯ"
                    textSize = 10f
                    setTextColor(Color.WHITE)
                    setPadding(0, 6, 0, 2)
                })
            }
            panel.addView(item, LinearLayout.LayoutParams(-1, -2).apply { setMargins(0, 3, 0, 3) })
        }
        val scroll = ScrollView(this).apply {
            addView(panel)
            isFillViewport = true
        }
        AlertDialog.Builder(this).setTitle("ПРОЦЕССЫ · УПРАВЛЕНИЕ")
            .setView(scroll)
            .setPositiveButton("ЗАКРЫТЬ", null)
            .show()
    }

    private fun confirmDisableFromProcess(row: PackageRow) {
        if (row.protected || row.name == packageName || row.name.contains("radik", true)) {
            Toast.makeText(this, "Этот пакет защищён.", Toast.LENGTH_LONG).show()
            return
        }
        val warning = if (row.system) {
            "Это системный пакет. Его отключение может нарушить функции телевизора или вызвать сбой. Продолжайте только если точно знаете назначение пакета и готовы восстановить его через этот же экран."
        } else {
            "Это пользовательское приложение. APK и данные сохранятся; действие обратимо через «ВОССТАНОВИТЬ»."
        }
        AlertDialog.Builder(this)
            .setTitle("Отключить пакет?")
            .setMessage("Пакет: ${row.name}\n\n$warning\n\nБудет выполнено pm disable-user --user 0. Продолжить?")
            .setPositiveButton("ОТКЛЮЧИТЬ") { _, _ ->
                rootCommand(listOf("pm", "disable-user", "--user", "0", row.name)) { code, output ->
                    showResult("Результат отключения", code, output)
                    if (code == 0) scanDevice()
                }
            }
            .setNegativeButton("ОТМЕНА", null)
            .show()
    }

    private fun confirmTerminateProcess(row: ProcessRow) {
        if (row.protected || row.pid <= 2) return
        AlertDialog.Builder(this)
            .setTitle("Завершить процесс?")
            .setMessage("Процесс: ${row.name}\nPID: ${row.pid}\n\nЭто только временное завершение через kill -TERM. Android или служба могут запустить его снова. Это НЕ отключает приложение и не запрещает автозапуск. Если процесс неизвестен, безопаснее отменить.")
            .setPositiveButton("ЗАВЕРШИТЬ") { _, _ ->
                rootCommand(listOf("kill", "-TERM", row.pid.toString())) { code, output ->
                    showResult("Результат завершения процесса", code, output)
                    if (code == 0) scanDevice()
                }
            }
            .setNegativeButton("ОТМЕНА", null)
            .show()
    }

    private fun inspectPackage(row: PackageRow) {
        rootCommand(listOf("pm", "path", row.name)) { pathCode, path ->
            rootCommand(listOf("dumpsys", "package", row.name)) { dumpCode, dump ->
                val dependencySignals = collectDependencySignals(row.name, dump)
                val details = buildString {
                    appendLine("Название: ${row.label}")
                    appendLine("Package ID: ${row.name}")
                    appendLine("Тип: ${if (row.system) "системный" else "пользовательский"}")
                    appendLine("Защита: ${if (row.protected) "защищённый компонент" else "не входит в список жёсткой защиты"}")
                    appendLine("Состояние: ${if (row.disabled) "отключён" else "включён"}")
                    appendLine("pm path, код $pathCode:")
                    appendLine(path)
                    appendLine("ПРИЗНАКИ ЗАВИСИМОСТЕЙ")
                    appendLine(dependencySignals)
                    appendLine()
                    appendLine("Полный вывод dumpsys package, код $dumpCode:")
                    appendLine(dump.take(9000))
                    appendLine()
                    appendLine("Ограничение: Android не предоставляет здесь полный граф обратных зависимостей. Отсутствие упоминаний не доказывает, что пакет никому не нужен. Системные и vendor-пакеты не отключаются этим экраном.")
                }
                showPackageDialog(row, details)
            }
        }
    }

    private fun collectDependencySignals(packageId: String, packageDump: String): String {
        val patterns = listOf(
            "usesLibraries", "usesOptionalLibraries", "sharedUser", "requested permissions",
            "install permissions", "runtime permissions", "declared permissions",
            "Services:", "Receivers:", "Providers:", "User 0:"
        )
        val packageLines = packageDump.lineSequence()
            .filter { line -> patterns.any { line.contains(it, ignoreCase = true) } }
            .take(80)
            .toList()
        val activeServiceLines = serviceDump.lineSequence()
            .filter { it.contains(packageId, ignoreCase = true) }
            .take(30)
            .toList()
        val processLines = processDump.lineSequence()
            .filter { it.contains(packageId, ignoreCase = true) }
            .take(20)
            .toList()
        return buildString {
            appendLine("Из package manager:")
            if (packageLines.isEmpty()) appendLine("Структурированные строки зависимостей не обнаружены.")
            else packageLines.forEach { appendLine(it.trim()) }
            appendLine()
            appendLine("Упоминания в запущенных службах:")
            if (activeServiceLines.isEmpty()) appendLine("Прямых упоминаний не найдено.")
            else activeServiceLines.forEach { appendLine(it.trim()) }
            appendLine()
            appendLine("Упоминания в процессах:")
            if (processLines.isEmpty()) appendLine("Прямых упоминаний не найдено.")
            else processLines.forEach { appendLine(it.trim()) }
        }
    }

    private fun showPackageDialog(row: PackageRow, details: String) {
        val builder = AlertDialog.Builder(this)
            .setTitle(row.label)
            .setMessage(details)
            .setPositiveButton("ЗАКРЫТЬ", null)
            .setNegativeButton("ИСКАТЬ ЗАМЕНУ") { _, _ -> openReplacementSearch(row) }
        if (!row.system && !row.protected && row.name != packageName &&
            row.name != "io.github.jqssun.airplay" && !row.name.contains("radik", true)) {
            if (row.disabled) {
                builder.setNeutralButton("ВОССТАНОВИТЬ") { _, _ -> confirmRestore(row) }
            } else {
                builder.setNeutralButton("ОТКЛЮЧИТЬ") { _, _ -> confirmDisable(row) }
            }
        }
        builder.show()
    }

    private fun openReplacementSearch(row: PackageRow) {
        val query = Uri.encode(row.label + " Android TV")
        val url = "https://play.google.com/store/search?q=$query&c=apps"
        try {
            startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
        } catch (_: Exception) {
            Toast.makeText(this, "Не удалось открыть поиск замен. Проверьте совместимость приложения вручную.", Toast.LENGTH_LONG).show()
        }
    }

    private fun confirmDisable(row: PackageRow) {
        AlertDialog.Builder(this)
            .setTitle("Отключить приложение?")
            .setMessage("Пакет: ${row.name}\n\nЭто пользовательское приложение, не системный/vendor-компонент. Перед продолжением убедитесь, что оно не используется для пульта, AirPlay, ввода, запуска ТВ или других функций.\n\nБудет выполнено только pm disable-user --user 0. APK и данные не удаляются. Отключать?")
            .setPositiveButton("ОТКЛЮЧИТЬ") { _, _ ->
                rootCommand(listOf("pm", "disable-user", "--user", "0", row.name)) { code, output ->
                    showResult("Результат отключения", code, output)
                    if (code == 0) scanDevice()
                }
            }
            .setNegativeButton("ОТМЕНА", null)
            .show()
    }

    private fun confirmRestore(row: PackageRow) {
        AlertDialog.Builder(this)
            .setTitle("Восстановить приложение?")
            .setMessage("Будет выполнено pm enable --user 0 ${row.name}. APK и данные не удалялись.")
            .setPositiveButton("ВОССТАНОВИТЬ") { _, _ ->
                rootCommand(listOf("pm", "enable", "--user", "0", row.name)) { code, output ->
                    showResult("Результат восстановления", code, output)
                    if (code == 0) scanDevice()
                }
            }
            .setNegativeButton("ОТМЕНА", null)
            .show()
    }

    private fun showResult(title: String, code: Int, output: String) {
        AlertDialog.Builder(this).setTitle(title)
            .setMessage("Код завершения: $code\nОтвет:\n${output.take(5000)}")
            .setPositiveButton("OK", null).show()
    }

    private fun showLongText(title: String, text: String, limit: Int) {
        val view = TextView(this).apply {
            this.text = if (text.isBlank()) "Команда не вернула данных." else text.take(limit)
            setTextColor(white)
            textSize = 12f
            setPadding(18, 12, 18, 12)
        }
        val scroll = ScrollView(this).apply { addView(view) }
        AlertDialog.Builder(this).setTitle(title).setView(scroll)
            .setPositiveButton("ЗАКРЫТЬ", null).show()
    }

    private fun renderErrorMessage(message: String) {
        Toast.makeText(this, message, Toast.LENGTH_LONG).show()
    }

    private fun info(value: String) = TextView(this).apply {
        text = value
        textSize = 12f
        setTextColor(grey)
        setPadding(5, 6, 5, 8)
    }

    private fun status(value: String, color: Int) = TextView(this).apply {
        text = value
        textSize = 14f
        setTextColor(color)
        setPadding(5, 8, 5, 8)
    }

    private fun actionButton(label: String, color: Int, action: () -> Unit) = Button(this).apply {
        text = label
        isAllCaps = false
        textSize = 13f
        setTextColor(white)
        setBackgroundColor(color)
        stateListAnimator = null
        isFocusable = true
        setPadding(10, 7, 10, 7)
        setOnFocusChangeListener { view, focused ->
            view.alpha = if (focused) 1f else 0.9f
            view.scaleX = if (focused) 1.01f else 1f
            view.scaleY = if (focused) 1.01f else 1f
        }
        setOnClickListener { action() }
    }

    private fun rootCommand(args: List<String>, callback: (Int, String) -> Unit) {
        Thread {
            var code = -1
            var output = ""
            try {
                val process = ProcessBuilder(listOf("su", "0") + args).redirectErrorStream(true).start()
                val reader = Thread {
                    try { output = process.inputStream.bufferedReader().use { it.readText() } }
                    catch (_: Exception) { }
                }
                reader.start()
                if (process.waitFor(25, TimeUnit.SECONDS)) {
                    code = process.exitValue()
                    reader.join(1500)
                } else {
                    process.destroyForcibly()
                    output = "Тайм-аут команды su (25 секунд)."
                }
            } catch (e: Exception) {
                output = "${e.javaClass.simpleName}: ${e.message}"
            }
            val resultCode = code
            val resultOutput = output
            runOnUiThread { if (!isFinishing && !isDestroyed) callback(resultCode, resultOutput) }
        }.start()
    }
}
