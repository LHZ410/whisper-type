package com.aiime.keyboard

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import com.aiime.keyboard.ai.AiException
import com.aiime.keyboard.ai.AiImage
import com.aiime.keyboard.ime.AiImeService
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * 输入法面板里的「图片」按钮借这个透明 Activity 调系统相册。
 *
 * Service 没有 startActivityForResult，IME 自己拿不到相册的 onActivityResult；
 * 用一个一闪而过的 Activity 接住 Uri，转成 data URL 再交回键盘面板。
 */
class ImagePickActivity : AppCompatActivity() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private val picker = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        val uri: Uri? = if (result.resultCode == RESULT_OK) result.data?.data else null
        if (uri == null) {
            finish()
            return@registerForActivityResult
        }
        scope.launch {
            try {
                val encoded = withContext(Dispatchers.IO) {
                    runCatching { AiImage.encode(applicationContext, uri) }
                }
                encoded.onSuccess { url ->
                    // 优先直接交给活着的输入法面板；面板还没起来就寄存，稍后自取
                    if (AiImeService.instance?.onAskImagePicked(url) != true) {
                        AiImage.pending = url
                    }
                }.onFailure { e ->
                    if (e is CancellationException) throw e
                    Toast.makeText(
                        this@ImagePickActivity,
                        (e as? AiException)?.message ?: "图片读取失败",
                        Toast.LENGTH_SHORT
                    ).show()
                }
            } finally {
                if (!isFinishing && !isDestroyed) finish()
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val pick = Intent(Intent.ACTION_GET_CONTENT).apply {
            type = "image/*"
            addCategory(Intent.CATEGORY_OPENABLE)
            flags = Intent.FLAG_GRANT_READ_URI_PERMISSION
        }
        runCatching {
            picker.launch(Intent.createChooser(pick, "选择图片"))
        }.onFailure {
            finish()
        }
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }
}
