/*
 * 作者：sky言午
 */

package com.lite.keybutton

import android.app.Activity
import android.app.AlertDialog
import android.content.SharedPreferences
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.GridLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast

/**
 * 自定义键位编辑：显示当前键盘每个键，点按可重新映射为任意 HID 键。
 * 覆盖存储在 SharedPreferences："keymap_<原action>" -> "新action"
 * action 格式 "h:<hid>" 或 "s:<keycode>"。
 */
class KeyMapActivity : Activity() {

    data class KeyDef(val label: String, val action: String)

    /** 默认键位顺序（与悬浮键盘布局一致） */
    private val defaults = listOf(
        // 功能行
        KeyDef("Esc", "h:41"), KeyDef("F1", "h:58"), KeyDef("F2", "h:59"),
        KeyDef("F3", "h:60"), KeyDef("F4", "h:61"), KeyDef("F5", "h:62"),
        KeyDef("F6", "h:63"), KeyDef("F7", "h:64"), KeyDef("F8", "h:65"),
        KeyDef("F9", "h:66"), KeyDef("F10", "h:67"), KeyDef("F11", "h:68"),
        KeyDef("F12", "h:69"), KeyDef("Del", "h:76"),
        // 数字行
        KeyDef("`", "h:53"), KeyDef("1", "h:30"), KeyDef("2", "h:31"),
        KeyDef("3", "h:32"), KeyDef("4", "h:33"), KeyDef("5", "h:34"),
        KeyDef("6", "h:35"), KeyDef("7", "h:36"), KeyDef("8", "h:37"),
        KeyDef("9", "h:38"), KeyDef("0", "h:39"), KeyDef("-", "h:45"),
        KeyDef("=", "h:46"), KeyDef("⌫", "h:42"),
        // QWERTY
        KeyDef("Tab", "h:43"), KeyDef("Q", "h:20"), KeyDef("W", "h:26"),
        KeyDef("E", "h:8"), KeyDef("R", "h:21"), KeyDef("T", "h:23"),
        KeyDef("Y", "h:28"), KeyDef("U", "h:24"), KeyDef("I", "h:12"),
        KeyDef("O", "h:18"), KeyDef("P", "h:19"), KeyDef("[", "h:47"),
        KeyDef("]", "h:48"), KeyDef("\\", "h:49"),
        // ASDF
        KeyDef("Caps", "h:57"), KeyDef("A", "h:4"), KeyDef("S", "h:22"),
        KeyDef("D", "h:7"), KeyDef("F", "h:9"), KeyDef("G", "h:10"),
        KeyDef("H", "h:11"), KeyDef("J", "h:13"), KeyDef("K", "h:14"),
        KeyDef("L", "h:15"), KeyDef(";", "h:51"), KeyDef("'", "h:52"),
        KeyDef("Enter", "h:40"),
        // Shift 行
        KeyDef("Z", "h:29"), KeyDef("X", "h:27"), KeyDef("C", "h:6"),
        KeyDef("V", "h:25"), KeyDef("B", "h:5"), KeyDef("N", "h:17"),
        KeyDef("M", "h:16"), KeyDef(",", "h:54"), KeyDef(".", "h:55"),
        KeyDef("/", "h:56"),
        // 底行
        KeyDef("Win", "h:227"), KeyDef("空格", "h:44"),
        KeyDef("←", "h:80"), KeyDef("↑", "h:82"),
        KeyDef("↓", "h:81"), KeyDef("→", "h:79")
    )

    /** 可选键目录取自 defaults，外加常用系统键 */
    private val catalog = defaults + listOf(
        KeyDef("返回", "s:4"), KeyDef("主页", "s:3"), KeyDef("多任务", "s:187"),
        KeyDef("音量+", "s:24"), KeyDef("音量-", "s:25")
    )

    private lateinit var prefs: SharedPreferences
    private lateinit var grid: GridLayout
    private val cells = mutableListOf<Pair<KeyDef, TextView>>()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        prefs = getSharedPreferences("keybutton_prefs", MODE_PRIVATE)
        title = "自定义键位"

        val dm = resources.displayMetrics
        fun dp(v: Int) = (v * dm.density).toInt()

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), dp(14), dp(14), dp(14))
        }

        val hint = TextView(this).apply {
            text = "点按一个键，把它改成你需要的动作。改完直接返回即可生效。"
            textSize = 13f
            setTextColor(0xFF666666.toInt())
            setPadding(0, 0, 0, dp(10))
        }
        root.addView(hint)

        grid = GridLayout(this).apply {
            columnCount = 5
        }
        root.addView(grid)

        buildGrid()

        val scroll = ScrollView(this).apply { addView(root) }
        setContentView(scroll)
    }

    private fun buildGrid() {
        grid.removeAllViews()
        cells.clear()
        val dm = resources.displayMetrics
        fun dp(v: Int) = (v * dm.density).toInt()

        for (def in defaults) {
            val override = prefs.getString("keymap_" + def.action, null)
            val displayLabel = if (override != null) {
                // 显示新映射的 label
                catalog.firstOrNull { it.action == override }?.label ?: override
            } else {
                def.label
            }
            val tv = TextView(this).apply {
                text = displayLabel
                textSize = 13f
                gravity = Gravity.CENTER
                setTextColor(if (override != null) 0xFF1565C0.toInt() else 0xFF222222.toInt())
                setPadding(dp(6), dp(10), dp(6), dp(10))
                background = android.graphics.drawable.GradientDrawable().apply {
                    cornerRadius = dp(6).toFloat()
                    setColor(if (override != null) 0xFFE3F2FD.toInt() else 0xFFEEEEEE.toInt())
                }
                val params = GridLayout.LayoutParams().apply {
                    width = 0
                    height = dp(44)
                    columnSpec = GridLayout.spec(GridLayout.UNDEFINED, 1f)
                    setMargins(dp(3), dp(3), dp(3), dp(3))
                }
                layoutParams = params
                setOnClickListener { showPicker(def) }
            }
            cells.add(def to tv)
            grid.addView(tv)
        }
    }

    private fun showPicker(def: KeyDef) {
        val items = catalog.map { it.label + "  (" + it.action + ")" }.toTypedArray()
        AlertDialog.Builder(this)
            .setTitle("把「${def.label}」改成")
            .setItems(items) { _, which ->
                val chosen = catalog[which]
                prefs.edit().putString("keymap_" + def.action, chosen.action).apply()
                Toast.makeText(this, "${def.label} → ${chosen.label}", Toast.LENGTH_SHORT).show()
                buildGrid()
            }
            .setNeutralButton("清除自定义") { _, _ ->
                prefs.edit().remove("keymap_" + def.action).apply()
                buildGrid()
            }
            .show()
    }

    companion object {
        /** 由 FloatService 调用：取某原 action 的覆盖；无则返回 null */
        fun resolveOverride(prefs: SharedPreferences, defaultAction: String): String? {
            return prefs.getString("keymap_$defaultAction", null)
        }
    }
}
