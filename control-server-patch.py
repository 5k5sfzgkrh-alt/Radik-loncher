from pathlib import Path
p=Path("app/src/main/java/com/romayengineer/controlserver/MainActivity.kt")
s=p.read_text()
needle="        setContentView(R.layout.activity_main)"
assert needle in s
s=s.replace(needle,needle+"\n        setupAppearance()")
idx=s.rfind("\n}")
assert idx>0
s=s[:idx]+'''
    private fun setupAppearance() {
        val prefs = getSharedPreferences("appearance", MODE_PRIVATE)
        val root = findViewById<android.view.ViewGroup>(android.R.id.content)
        val page = root.getChildAt(0) as? android.view.ViewGroup ?: return
        val colors = intArrayOf(0xff10131a.toInt(), 0xff172332.toInt(), 0xff231b30.toInt(), 0xff14291f.toInt(), 0xff292929.toInt())
        val accents = intArrayOf(0xff0a84ff.toInt(), 0xffbf5af2.toInt(), 0xff30d158.toInt(), 0xffff9f0a.toInt(), 0xffff375f.toInt())
        val names = arrayOf("Graphite", "Ocean", "Violet", "Forest", "Gray")
        val accentNames = arrayOf("Blue", "Purple", "Green", "Orange", "Pink")
        fun applyColors() {
            val bg = prefs.getInt("background", colors[0])
            val accent = prefs.getInt("accent", accents[0])
            root.setBackgroundColor(bg)
            page.setBackgroundColor(bg)
            findViewById<android.widget.TextView>(R.id.ip_address_text).setTextColor(accent)
            findViewById<android.widget.EditText>(R.id.port_input).backgroundTintList = android.content.res.ColorStateList.valueOf(accent)
        }
        applyColors()
        val button = android.widget.Button(this)
        button.text = "Appearance / Внешний вид"
        button.setTextColor(android.graphics.Color.WHITE)
        button.backgroundTintList = android.content.res.ColorStateList.valueOf(prefs.getInt("accent", accents[0]))
        page.addView(button, 1)
        button.setOnClickListener {
            val options = arrayOf("Background / Фон", "Accent / Акцент", "Reset / Сброс")
            androidx.appcompat.app.AlertDialog.Builder(this).setTitle("Appearance / Внешний вид")
                .setItems(options) { _, which ->
                    when (which) {
                        0 -> androidx.appcompat.app.AlertDialog.Builder(this).setTitle("Background")
                            .setSingleChoiceItems(names, colors.indexOf(prefs.getInt("background", colors[0]))) { dialog, i ->
                                prefs.edit().putInt("background", colors[i]).apply()
                                applyColors()
                                dialog.dismiss()
                            }.show()
                        1 -> androidx.appcompat.app.AlertDialog.Builder(this).setTitle("Accent")
                            .setSingleChoiceItems(accentNames, accents.indexOf(prefs.getInt("accent", accents[0]))) { dialog, i ->
                                prefs.edit().putInt("accent", accents[i]).apply()
                                button.backgroundTintList = android.content.res.ColorStateList.valueOf(accents[i])
                                applyColors()
                                dialog.dismiss()
                            }.show()
                        2 -> {
                            prefs.edit().clear().apply()
                            button.backgroundTintList = android.content.res.ColorStateList.valueOf(accents[0])
                            applyColors()
                        }
                    }
                }.show()
        }
    }
''' +s[idx:]
p.write_text(s)
