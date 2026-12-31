package com.aiime.keyboard.data

import android.app.DownloadManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

import java.util.concurrent.atomic.AtomicBoolean

/**
 * 接收系统下载器的「下载完成」广播。
 *
 * 为什么不能只靠轮询：App 一进后台就可能被系统冻结进程，主线程的 Handler
 * 不再被调度，轮询协程自然也停了，用户下载完根本不知道。
 * 系统广播能把被冻结的进程唤醒，这是后台下载唯一可靠的完成信号。
 */
class UpdateReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != DownloadManager.ACTION_DOWNLOAD_COMPLETE) return
        val id = intent.getLongExtra(DownloadManager.EXTRA_DOWNLOAD_ID, -1L)
        if (id < 0) return

        // 校验签名和哈希均在 IO 协程内完成，等异步流程真正结束后再 finish()
        val pending = goAsync()
        val finished = AtomicBoolean(false)
        val finishOnce = {
            if (finished.compareAndSet(false, true)) {
                pending.finish()
            }
        }
        try {
            Updater.onSystemDownloadCompleteAsync(context.applicationContext, id, finishOnce)
        } catch (_: Throwable) {
            finishOnce()
        }
    }
}
