// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import android.view.Gravity
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Native views only. No model, image loader, player, Compose theme or script runtime. */
internal fun ComponentActivity.showStartupRecovery(continueStartup: () -> Unit) {
    val original = RuntimeSafety.next.mode
    val inset = (resources.displayMetrics.density * 28).toInt()
    val column = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        gravity = Gravity.CENTER_VERTICAL
        setPadding(inset, inset, inset, inset)
    }
    fun label(message: String, size: Float) {
        column.addView(TextView(this).apply {
            text = message
            textSize = size
            setPadding(0, 0, 0, inset)
        })
    }
    label("Coda 启动恢复", 24f)
    label("检测到启动异常。安全模式不会清除数据。进入应用后，可在「设置 › 日志与诊断」恢复正常模式。", 16f)
    label("图形安全模式停用玻璃、动态封面和复杂动效。完整安全模式还暂停自动混音、音源脚本和后台任务，保留基础播放。", 15f)
    var submitting = false
    fun option(title: String, mode: RuntimeMode, reason: ModeReason) {
        column.addView(Button(this).apply {
            text = title
            setOnClickListener {
                if (submitting) return@setOnClickListener
                submitting = true
                val choice = ModeChoice(mode, reason)
                lifecycleScope.launch {
                    val saved = withContext(Dispatchers.IO) { RuntimeSafety.schedule(applicationContext, choice) }
                    if (!saved) Toast.makeText(applicationContext, "无法保存，本次仍按所选模式启动", Toast.LENGTH_LONG).show()
                    if (!RuntimeSafety.resumeStartup(choice)) return@launch
                    (application as CodaApplication).startRuntime()
                    continueStartup()
                }
            }
        })
    }
    for (mode in listOf(RuntimeMode.Full, RuntimeMode.Graphics, RuntimeMode.Normal)) {
        if (mode == original) option("重试原模式（${mode.title}）", mode, ModeReason.Retry)
        else option(if (mode == RuntimeMode.Full) "完整安全模式（推荐）" else mode.title, mode, ModeReason.Recovery)
    }
    setContentView(ScrollView(this).apply {
        isFillViewport = true
        addView(column)
    })
}
