package com.aiime.keyboard

import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import com.aiime.keyboard.ai.ReplyEngine
import com.aiime.keyboard.data.Prefs
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * 划词处理入口：注册 ACTION_PROCESS_TEXT 后，
 * 用户在任意应用的文字选择菜单里能直接看到「轻语 AI」。
 *
 * 比读屏抓选区可靠得多——不用无障碍权限，选区由系统传进来，
 * 处理完把结果回写给原应用（readOnly=false 时可直接替换原文）。
 */
class ProcessTextActivity : AppCompatActivity() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var sourceText: String = ""
    private var readOnly: Boolean = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        sourceText = intent.getCharSequenceExtra(Intent.EXTRA_PROCESS_TEXT)?.toString().orEmpty()
        readOnly = intent.getBooleanExtra(Intent.EXTRA_PROCESS_TEXT_READONLY, false)
        if (sourceText.isBlank()) {
            finish()
            return
        }
        showActions()
    }

    private fun showActions() {
        val provider = Prefs.activeProvider()
        if (provider == null || !provider.ready) {
            MaterialAlertDialogBuilder(this)
                .setTitle(R.string.pt_title)
                .setMessage(R.string.pt_need_provider)
                .setPositiveButton(R.string.privacy_ok) { _, _ -> finish() }
                .setOnDismissListener { finish() }
                .show()
            return
        }

        val labels = arrayOf(
            getString(R.string.ai_polish),
            getString(R.string.ai_shorten),
            getString(R.string.ai_expand),
            getString(R.string.pt_translate_en),
            getString(R.string.pt_summarize)
        )
        val asks = arrayOf(
            getString(R.string.ai_ask_polish),
            getString(R.string.ai_ask_shorten),
            getString(R.string.ai_ask_expand),
            "翻译成英语",
            "用一句话概括要点"
        )

        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.pt_title)
            .setItems(labels) { _, which ->
                run(asks[which])
            }
            .setOnCancelListener { finish() }
            .show()
    }

    private fun run(instruction: String) {
        val provider = Prefs.activeProvider()
        if (provider == null || !provider.ready) {
            Toast.makeText(this, R.string.pt_need_provider, Toast.LENGTH_SHORT).show()
            finish()
            return
        }
        scope.launch {
            val outcome = try {
                withContext(Dispatchers.IO) {
                    Result.success(ReplyEngine.rewrite(provider, sourceText, instruction))
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                Result.failure(e)
            }
            val result = outcome.getOrNull()
            if (result.isNullOrBlank()) {
                val msg = outcome.exceptionOrNull()?.message?.takeIf { it.isNotBlank() }
                    ?: getString(R.string.voice_failed)
                Toast.makeText(this@ProcessTextActivity, msg, Toast.LENGTH_SHORT).show()
                finish()
                return@launch
            }
            if (readOnly) {
                MaterialAlertDialogBuilder(this@ProcessTextActivity)
                    .setTitle(R.string.pt_title)
                    .setMessage(result)
                    .setPositiveButton(R.string.reply_copy) { _, _ ->
                        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                        cm?.setPrimaryClip(ClipData.newPlainText("aiime", result))
                        Toast.makeText(this@ProcessTextActivity, R.string.toast_copied, Toast.LENGTH_SHORT).show()
                    }
                    .setNegativeButton(R.string.dialog_close, null)
                    .setOnDismissListener { finish() }
                    .show()
                return@launch
            }
            val data = Intent().apply {
                putExtra(Intent.EXTRA_PROCESS_TEXT, result as CharSequence)
            }
            setResult(Activity.RESULT_OK, data)
            finish()
        }
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }
}
