package com.aiime.keyboard.data

import android.app.DownloadManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.core.content.FileProvider
import com.aiime.keyboard.BuildConfig
import com.aiime.keyboard.Diag
import com.aiime.keyboard.Foreground
import com.aiime.keyboard.ui.UpdateNotifier
import com.aiime.keyboard.ui.UpdatePrompt
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URI
import java.net.URL
import java.security.MessageDigest
import java.util.Locale

/**
 * 版本自动更新，数据源是 Gitee / GitHub 的发行版（Release）。
 *
 * 发版流程（不需要额外维护 JSON）：
 *   1. 改 versionCode / versionName，打包
 *   2. 打 tag（v1.1.1）→ 建发行版 → 把 apk 作为附件上传 → 发布
 *   3. 用户打开应用 → 自动读到最新发行版 → 弹窗 → 下载附件 → 安装
 *
 * 版本比较：发行版接口拿不到 versionCode，用 tag 号做语义化比较（v1.1.1 > v1.1.0）；
 * 若想用整数比较，在发行版说明里写一行 `versionCode: 3` 即可优先采用。
 */
object Updater {

    /** 仅调试形态有效：伪造一条最新版本信息看更新弹窗排版，正式包永远返回 null。 */
    fun mockLatest(): Info? {
        if (!BuildConfig.DEBUG) return null
        return Info(
            versionCode = Int.MAX_VALUE,
            versionName = "9.9.9",
            apkUrl = "https://127.0.0.1/update.apk",
            changelog = "新增按键声音效；修复状态栏图标;\n优化启动速度：版本号已带序号不会重复编号",
            force = false,
            sizeBytes = 12L * 1024 * 1024,
            sha256 = ""
        )
    }

    data class Info(
        val versionCode: Int,
        val versionName: String,
        val apkUrl: String,
        val changelog: String,
        val force: Boolean,
        val sizeBytes: Long,
        val sha256: String
    ) {
        val displayName: String get() = versionName.ifBlank { "新版本" }
    }

    /** 仓库还没有发行版 / 发行版没挂 apk：既不是错误，也不该弹窗。 */
    class NoReleaseException(message: String) : IOException(message)

    private const val TIMEOUT_CONNECT = 10_000
    private const val TIMEOUT_READ = 20_000

    /** 已下载、等用户授权「安装未知应用」后续装的包 */
    @Volatile
    var pendingApk: File? = null

    /**
     * 正在等用户去开「安装未知应用」权限。
     *
     * 区分两种「有包待装」：刚从授权页回来要直接续装；
     * 上次下完一直没装（比如今天下明天点）要先问一句，别硬弹安装器。
     */
    @Volatile
    var awaitingPermission: Boolean = false

    /**
     * 最近一次检查到的新版本。键盘里查过一次后存这里，
     * 主界面（同一个进程）拿到就直接弹窗，不必重复请求接口。
     */
    @Volatile
    var cachedLatest: Info? = null

    /**
     * 自动检查的节流间隔：12 小时。
     *
     * 弹键盘 / 回前台这类静默检查走这个节流，避免每次都打版本源
     * （Gitee 匿名接口有频控，弹一次键盘查一次容易触发限流）；
     * 用户在设置页主动点「检查更新」不受此限制，永远实时。
     */
    const val AUTO_CHECK_INTERVAL_MS = 12L * 60 * 60 * 1000

    /** 仅允许 https:// 且带合法 host 的 URL（拒绝 http://、file:// 等非安全协议）。 */
    internal fun isHttpsUrl(url: String): Boolean {
        val trimmed = url.trim()
        if (!trimmed.startsWith("https://", ignoreCase = true)) return false
        return runCatching {
            val uri = URI(trimmed)
            uri.scheme.equals("https", ignoreCase = true) && !uri.host.isNullOrBlank()
        }.getOrDefault(false)
    }

    /** 支持多个源，用 ; 或 , 分隔，按顺序尝试（仅保留 https://）。 */
    fun manifestUrls(): List<String> =
        BuildConfig.UPDATE_MANIFEST_URL
            .split(';', ',', ' ', '\n')
            .map { it.trim() }
            .filter { isHttpsUrl(it) }

    /** 兼容旧调用方：只关心「有没有配置源」时用这个。 */
    fun manifestUrl(): String = manifestUrls().firstOrNull() ?: ""

    /** 有新版本返回 Info，已是最新返回 null；全部源都失败才抛异常。 */
    fun checkForUpdate(): Info? {
        val urls = manifestUrls()
        if (urls.isEmpty()) return null
        var seenNoRelease: NoReleaseException? = null
        var lastError: Exception? = null

        for (url in urls) {
            try {
                val info = parse(httpGet(url), url)
                Diag.d(
                    "update: ${info.versionName}(${info.versionCode}) via ${hostOf(url)} " +
                        "local=${BuildConfig.VERSION_NAME}(${BuildConfig.VERSION_CODE})"
                )
                return if (isNewer(info)) info else null
            } catch (e: NoReleaseException) {
                Diag.d("update: no release at ${hostOf(url)} (${e.message})")
                seenNoRelease = e
            } catch (e: Exception) {
                Diag.d("update: source failed ${hostOf(url)} ${e.message}")
                lastError = e
            }
        }
        // 所有源都只是「没发布」→ 当作已是最新，别打扰用户
        if (lastError == null) throw seenNoRelease ?: IOException("没有可用的版本源")
        throw lastError
    }

    fun isNewer(info: Info): Boolean {
        if (info.versionCode > 0) return info.versionCode > BuildConfig.VERSION_CODE
        return compareVersion(info.versionName, BuildConfig.VERSION_NAME) > 0
    }

    // region 解析

    private fun parse(body: String, baseUrl: String): Info {
        val trimmed = body.trimStart()
        if (trimmed.startsWith("[")) {
            // /releases 列表：优先稳定版，其次最新一条
            val arr = JSONArray(body)
            val candidates = (0 until arr.length()).mapNotNull { arr.optJSONObject(it) }
            val picked = candidates.firstOrNull { !it.optBoolean("prerelease") && !it.optBoolean("draft") }
                ?: candidates.firstOrNull()
                ?: throw NoReleaseException("发行版列表为空")
            return parseRelease(picked, baseUrl)
        }

        val root = runCatching { JSONObject(body) }.getOrElse { throw IOException("版本接口返回的不是 JSON") }
        val json = root.optJSONObject("latest") ?: root.optJSONObject("update") ?: root

        if (json.optString("tag_name").isNotBlank()) return parseRelease(json, baseUrl)

        // 自定义清单（保留兼容）：{ versionCode, versionName, apkUrl, changelog, force }
        val apk = json.optString("apkUrl")
            .ifBlank { json.optString("apk_url") }
            .ifBlank { json.optString("url") }
        if (apk.isBlank()) throw NoReleaseException("没有找到 apk 地址")
        return Info(
            versionCode = json.optInt("versionCode", json.optInt("version_code", json.optInt("code", 0))),
            versionName = normalize(
                json.optString("versionName")
                    .ifBlank { json.optString("version_name") }
                    .ifBlank { json.optString("version") }
                    .ifBlank { json.optString("tag_name") }
            ),
            apkUrl = absolute(apk, baseUrl),
            changelog = plainText(json.optString("changelog").ifBlank { json.optString("body") }),
            force = json.optBoolean("force", false),
            sizeBytes = json.optLong("size", json.optLong("sizeBytes", 0L)),
            sha256 = json.optString("sha256")
        )
    }

    /** Gitee / GitHub 发行版对象：tag_name + body + assets[]。 */
    private fun parseRelease(json: JSONObject, baseUrl: String): Info {
        val tag = normalize(json.optString("tag_name"))
        if (tag.isBlank()) throw NoReleaseException("发行版缺少 tag")

        val assets = json.optJSONArray("assets") ?: JSONArray()
        var apkUrl = ""
        var size = 0L
        for (i in 0 until assets.length()) {
            val a = assets.optJSONObject(i) ?: continue
            if (!a.optString("name").endsWith(".apk", ignoreCase = true)) continue
            apkUrl = a.optString("browser_download_url").ifBlank { a.optString("download_url") }
            size = a.optLong("size", 0L)
            if (apkUrl.isNotBlank()) break
        }
        if (apkUrl.isBlank()) throw NoReleaseException("发行版没有挂 apk 附件")

        val body = plainText(json.optString("body"))
        return Info(
            versionCode = versionCodeFrom(json.optString("body")),
            versionName = tag,
            apkUrl = absolute(apkUrl, baseUrl),
            changelog = body,
            force = json.optBoolean("force", false) || json.optString("body").contains("[强制更新]"),
            sizeBytes = size,
            sha256 = json.optString("sha256")
        )
    }

    /**
     * 发行版接口没有 versionCode。想用整数比较（更稳）就在发行版说明里写一行：
     *   versionCode: 3
     * 不写就走 tag 号比较。
     */
    private fun versionCodeFrom(body: String): Int =
        Regex("(?i)versioncode\\s*[:=]\\s*(\\d+)").find(body)?.groupValues?.get(1)?.toIntOrNull() ?: 0

    private fun normalize(raw: String): String =
        raw.trim().removePrefix("v").removePrefix("V").trim()

    /** 相对路径按清单所在目录补全，且仅允许 https:// 地址。 */
    private fun absolute(link: String, baseUrl: String): String {
        val trimmed = link.trim()
        val resolved = if (trimmed.contains("://")) {
            trimmed
        } else {
            val base = baseUrl.substringBeforeLast('/', "")
            if (base.isEmpty()) trimmed else "$base/${trimmed.removePrefix("/")}"
        }
        if (!isHttpsUrl(resolved)) throw IOException("仅支持 HTTPS 下载地址")
        return resolved
    }

    /** 1.10.0 > 1.9.9，逐段数字比较，非数字段按 0 处理。 */
    fun compareVersion(a: String, b: String): Int {
        val pa = segments(a)
        val pb = segments(b)
        for (i in 0 until maxOf(pa.size, pb.size)) {
            val x = pa.getOrNull(i) ?: 0
            val y = pb.getOrNull(i) ?: 0
            if (x != y) return if (x > y) 1 else -1
        }
        return 0
    }

    private fun segments(v: String): List<Int> =
        normalize(v).split('.', '-', '_', '+')
            .map { s -> s.takeWhile { it.isDigit() }.toIntOrNull() ?: 0 }

    /** 发行版说明是 Markdown，弹窗里只展示纯文本。 */
    private fun plainText(raw: String): String {
        if (raw.isBlank()) return ""
        var s = raw.replace("\r\n", "\n")
        s = s.replace(Regex("!\\[[^]]*]\\([^)]*\\)"), "")
        s = s.replace(Regex("\\[([^]]+)]\\([^)]*\\)"), "$1")
        s = s.replace(Regex("(?m)^\\s{0,3}#{1,6}\\s*"), "")
        s = s.replace(Regex("(?m)^\\s*[-*+]\\s+"), "· ")
        s = s.replace(Regex("(?m)^\\s*[-*_]{3,}\\s*$"), "")
        s = s.replace(Regex("`{1,3}"), "")
        s = s.replace(Regex("\\*\\*|__|~~"), "")
        s = s.replace(Regex("(?m)^>\\s?"), "")
        s = s.replace(Regex("[ \\t]+\\n"), "\n")
        s = s.replace(Regex("\n{3,}"), "\n\n")
        return s.trim()
    }

    // endregion

    // region 后台下载（系统下载器接管）

    private const val DOWNLOAD_DIR = "update"

    /**
     * 系统下载器里的任务快照。
     *
     * status 用 DownloadManager.STATUS_* 的原值，reason 同样是它的错误码。
     */
    data class DownloadState(
        val id: Long,
        val status: Int,
        val downloaded: Long,
        val total: Long,
        val reason: Int,
        val file: File?
    ) {
        val running: Boolean
            get() = status == DownloadManager.STATUS_PENDING ||
                status == DownloadManager.STATUS_RUNNING ||
                status == DownloadManager.STATUS_PAUSED

        val done: Boolean get() = status == DownloadManager.STATUS_SUCCESSFUL
        val failed: Boolean get() = status == DownloadManager.STATUS_FAILED

        /** -1 表示服务器没给总长度，进度未知。 */
        val percent: Int
            get() = if (total > 0) ((downloaded * 100) / total).toInt().coerceIn(0, 100) else -1
    }

    /** 下载进度：弹窗和看门狗共用一份，避免两边各查一遍。 */
    private val _progress = MutableStateFlow<DownloadState?>(null)
    val progress: StateFlow<DownloadState?> = _progress.asStateFlow()

    /** 看门狗：盯住系统下载器，下载完了自动校验签名并交给安装流程。 */
    private var watcher: Job? = null

    /** 应用级作用域：看门狗不能绑在 Activity 上，用户切后台时还要继续盯着。 */
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    /** 避免轮询与系统广播同时进入同一个 APK 的校验与安装流程。 */
    private val handlingLock = Any()
    private var handlingPath: String? = null

    /**
     * 开始（或接上）一次后台下载，返回系统下载器的任务 id（URL 非法或入队失败返回 -1）。
     *
     * 已经在下同一个包就直接接着看，不会重复入队。
     */
    fun startDownload(context: Context, info: Info): Long {
        if (!isHttpsUrl(info.apkUrl)) {
            Diag.e("update: reject non-https download url")
            return -1L
        }
        val app = context.applicationContext
        val old = Prefs.updateDownloadId
        if (old >= 0 && (watcher?.isActive == true || _progress.value?.let { it.id == old && it.running } == true)) {
            watch(app)
            return old
        }
        val id = runCatching { enqueueDownload(app, info) }
            .onFailure { Diag.e("update: enqueue download failed ${it.message}") }
            .getOrDefault(-1L)
        if (id >= 0) watch(app)
        return id
    }

    /**
     * 把 apk 交给系统下载器下载。
     *
     * 为什么不用自己的线程：系统下载器跑在 system 进程，App 被杀、息屏、
     * 断网重连都不影响进度；自带断点续传、失败重试、通知栏进度。
     */
    private fun enqueueDownload(context: Context, info: Info): Long {
        if (!isHttpsUrl(info.apkUrl)) throw IOException("仅支持 HTTPS 下载地址")
        val dm = context.getSystemService(Context.DOWNLOAD_SERVICE) as DownloadManager
        val name = apkName(info)
        // 系统下载器只能写入外部私有目录：<external-files>/update/，FileProvider 已授权
        val dir = context.getExternalFilesDir(DOWNLOAD_DIR)
            ?: throw IOException("外部存储不可用，无法使用系统下载器")
        dir.mkdirs()
        val target = resolveSafeFile(dir, name) ?: throw IOException("安装包文件名非法")
        // 清掉上一版的包：既省空间，也避免系统下载器因同名而另起一个带后缀的文件
        dir.listFiles()?.forEach {
            if (it.name.startsWith("aiime-") && it.name.endsWith(".apk")) it.delete()
        }

        val req = DownloadManager.Request(Uri.parse(info.apkUrl)).apply {
            setTitle("轻语输入法 ${info.displayName}")
            setDescription("正在下载新版本")
            // 下载中显示系统进度条，完成后保留一条系统通知。
            setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED)
            setAllowedOverMetered(true)
            setAllowedOverRoaming(true)
            setDestinationInExternalFilesDir(context, DOWNLOAD_DIR, target.name)
            // Gitee 附件会校验 Referer / UA，缺了容易 403
            addRequestHeader("User-Agent", "AiIme/${BuildConfig.VERSION_NAME} (Android)")
            refererOf(info.apkUrl)?.let { addRequestHeader("Referer", it) }
        }
        val id = dm.enqueue(req)
        Prefs.setUpdateDownloadState(id, info.apkUrl, info.displayName, info.sha256, info.sizeBytes)
        _progress.value = DownloadState(id, DownloadManager.STATUS_PENDING, 0L, info.sizeBytes, 0, null)
        Diag.d("update: enqueue system download id=$id host=${hostOf(info.apkUrl)}")
        return id
    }

    /** 查任务状态。系统把任务清掉了会返回 null。 */
    fun queryDownload(context: Context, id: Long): DownloadState? {
        if (id < 0) return null
        val dm = context.getSystemService(Context.DOWNLOAD_SERVICE) as DownloadManager
        return try {
            dm.query(DownloadManager.Query().setFilterById(id)).use { c ->
                if (!c.moveToFirst()) return null
                val status = c.getInt(c.getColumnIndexOrThrow(DownloadManager.COLUMN_STATUS))
                val reason = c.getInt(c.getColumnIndexOrThrow(DownloadManager.COLUMN_REASON))
                val soFar = c.getLong(c.getColumnIndexOrThrow(DownloadManager.COLUMN_BYTES_DOWNLOADED_SO_FAR))
                // API 29 起 COLUMN_TOTAL_SIZE 已被移除，只剩 COLUMN_TOTAL_SIZE_BYTES
                val total = c.getLong(c.getColumnIndexOrThrow(DownloadManager.COLUMN_TOTAL_SIZE_BYTES))
                val local = c.getString(c.getColumnIndexOrThrow(DownloadManager.COLUMN_LOCAL_URI))
                val file = local
                    ?.let { runCatching { File(Uri.parse(it).path ?: "") }.getOrNull() }
                    ?.takeIf { it.exists() && it.length() > 0 }
                DownloadState(id, status, soFar, total, reason, file)
            }
        } catch (e: Exception) {
            Diag.e("update: query download failed ${e.message}")
            null
        }
    }

    /** 放弃这次更新（清任务 + 清记录）。 */
    fun cancelDownload(context: Context) {
        val id = Prefs.updateDownloadId
        if (id >= 0) {
            runCatching {
                val dm = context.getSystemService(Context.DOWNLOAD_SERVICE) as DownloadManager
                dm.remove(id)
            }
        }
        Prefs.clearUpdateDownloadState(clearUrl = true, clearSha = true)
    }

    /**
     * 看门狗：在 IO 线程轮询系统下载器，下载完了自动校验签名、落待安装记录、按前台/后台分别处理。
     */
    fun watch(context: Context) {
        if (watcher?.isActive == true) return
        watcher = scope.launch(Dispatchers.IO) {
            val app = context.applicationContext
            while (isActive) {
                val id = Prefs.updateDownloadId
                if (id < 0) break
                val st = queryDownload(app, id)
                if (st == null) {
                    // 任务记录可能被系统删掉了（Android 14+ 下载完就删记录），
                    // 但文件可能已经下完，别急着当失败
                    val apk = completedApk(app)
                    if (apk != null) {
                        Diag.d("update: task record gone but apk complete ${apk.name}")
                        onDownloadDone(
                            app,
                            DownloadState(id, DownloadManager.STATUS_SUCCESSFUL, apk.length(), apk.length(), 0, apk),
                            alreadyVerified = false,
                            signerVerified = true
                        )
                    } else {
                        Prefs.clearUpdateDownloadState(clearUrl = false, clearSha = false)
                        _progress.value = DownloadState(id, DownloadManager.STATUS_FAILED, 0L, 0L, DownloadManager.ERROR_UNKNOWN, null)
                        Diag.d("update: task record gone and no apk")
                    }
                    break
                }
                _progress.value = st
                if (st.done) {
                    onDownloadDone(app, st)
                    break
                }
                if (st.failed) {
                    onDownloadFailed(app, st)
                    break
                }
                delay(500)
            }
        }
    }

    /**
     * 用落地的文件判断这次下载是不是真的完成了。
     * 只接受与当前期望版本号精确匹配（经路径消毒）的文件，绝不回退到目录里任意其他 APK。
     */
    private fun completedApk(context: Context): File? {
        val version = Prefs.updateDownloadVersion.trim()
        if (version.isBlank()) return null
        val dir = context.getExternalFilesDir(DOWNLOAD_DIR) ?: return null
        val picked = resolveSafeFile(dir, apkNameForVersion(version)) ?: return null
        if (!picked.isFile || picked.length() <= 0) return null
        // 服务器给了大小就挡住明显没下完的半截包；发行版里的 size 偶尔有误差，留 5% 余量。
        val expected = Prefs.updateDownloadSize
        if (expected > 0 && picked.length() < expected * 0.95) return null
        if (!verifySigner(context, picked)) return null
        return picked
    }

    /** 系统下载器广播「下载完成」（兼容旧调用）。 */
    fun onSystemDownloadComplete(context: Context, id: Long) {
        onSystemDownloadCompleteAsync(context, id) {}
    }

    /** 供 BroadcastReceiver 配合 goAsync() 使用：全部异步 IO 与校验完成后再回调 [onFinished]。 */
    internal fun onSystemDownloadCompleteAsync(context: Context, id: Long, onFinished: () -> Unit) {
        val app = context.applicationContext
        scope.launch(Dispatchers.IO) {
            try {
                handleSystemDownloadComplete(app, id)
            } finally {
                onFinished()
            }
        }
    }

    private suspend fun handleSystemDownloadComplete(app: Context, id: Long) {
        val st = queryDownload(app, id)
        Diag.d("update: system download complete id=$id status=${st?.status}")
        if (st != null && st.done && st.file != null) {
            onDownloadDone(app, st)
            return
        }
        // 任务记录被系统删了 / 广播来得比查询早：直接按精确版本号检查文件
        val apk = completedApk(app)
        if (apk != null) {
            onDownloadDone(
                app,
                DownloadState(id, DownloadManager.STATUS_SUCCESSFUL, apk.length(), apk.length(), 0, apk),
                alreadyVerified = false,
                signerVerified = true
            )
        } else {
            Diag.d("update: complete broadcast but no valid apk on disk")
        }
    }

    /** App 启动 / 回到前台时调用：在后台 IO 线程恢复待安装包并接上未完成的系统下载任务。 */
    fun resumeBackground(context: Context) {
        val app = context.applicationContext
        scope.launch(Dispatchers.IO) {
            restorePending(app)
            var id = Prefs.updateDownloadId
            if (id < 0) {
                id = findSystemDownload(app, Prefs.updateDownloadUrl) ?: -1L
                if (id >= 0) {
                    Prefs.updateDownloadId = id
                    Diag.d("update: recover download id=$id from system downloader")
                }
            }
            if (id < 0) return@launch
            val st = queryDownload(app, id)
            if (st == null || st.failed) {
                val apk = if (st == null) completedApk(app) else null
                if (apk != null) {
                    Diag.d("update: resume found completed apk ${apk.name}")
                    onDownloadDone(
                        app,
                        DownloadState(id, DownloadManager.STATUS_SUCCESSFUL, apk.length(), apk.length(), 0, apk),
                        alreadyVerified = false,
                        signerVerified = true
                    )
                } else {
                    Prefs.clearUpdateDownloadState(clearUrl = false, clearSha = false)
                }
                return@launch
            }
            watch(app)
        }
    }

    /** 按精确地址到系统下载器里反查自己排的任务。 */
    private fun findSystemDownload(context: Context, url: String): Long? {
        if (url.isBlank() || !isHttpsUrl(url)) return null
        val dm = context.getSystemService(Context.DOWNLOAD_SERVICE) as DownloadManager
        return try {
            dm.query(DownloadManager.Query()).use { c ->
                val uriIdx = c.getColumnIndex(DownloadManager.COLUMN_URI)
                val idIdx = c.getColumnIndex(DownloadManager.COLUMN_ID)
                var found: Long? = null
                while (c.moveToNext()) {
                    val u = c.getString(uriIdx) ?: continue
                    if (u != url) continue
                    found = c.getLong(idIdx)
                }
                found
            }
        } catch (e: Exception) {
            Diag.e("update: find system download failed ${e.message}")
            null
        }
    }

    /** 从磁盘记录恢复「待安装的包」（进程被杀过也能续上，且必须重新校验目录与签名）。 */
    fun restorePending(context: Context) {
        val path = Prefs.updatePendingApk
        if (path.isBlank()) return
        val f = File(path)
        if (!f.exists() || f.length() <= 0 || !isInUpdateDir(context, f)) {
            pendingApk = null
            Prefs.updatePendingApk = ""
            return
        }
        if (!verifySigner(context, f)) {
            f.delete()
            pendingApk = null
            Prefs.updatePendingApk = ""
            return
        }
        pendingApk = f
    }

    /** 下载完成：校验 → 落待安装 → 前台就直接装，后台就发通知。 */
    private suspend fun onDownloadDone(
        context: Context,
        st: DownloadState,
        alreadyVerified: Boolean = false,
        signerVerified: Boolean = false
    ) {
        val file = st.file
        if (file == null) {
            onDownloadFailed(
                context,
                DownloadState(st.id, DownloadManager.STATUS_FAILED, st.downloaded, st.total, DownloadManager.ERROR_FILE_ERROR, null)
            )
            return
        }
        val path = file.absolutePath
        synchronized(handlingLock) {
            if (pendingApk?.absolutePath == path || handlingPath == path) {
                Diag.d("update: package already handled ${file.name}")
                return
            }
            handlingPath = path
        }
        try {
            if (!alreadyVerified) {
                // 签名必须与已装应用一致，否则删除并直接报校验失败（不能触发重下同一坏包）
                if (!signerVerified && !verifySigner(context, file)) {
                    file.delete()
                    Prefs.clearUpdateDownloadState(clearUrl = true, clearSha = true)
                    _progress.value = DownloadState(
                        st.id, DownloadManager.STATUS_FAILED, st.downloaded, st.total, DownloadManager.ERROR_FILE_ERROR, null
                    )
                    reportFailure(context, "安装包签名与当前版本不一致，已阻止安装")
                    return
                }
                val sha = Prefs.updateDownloadSha
                if (sha.isNotBlank() && !sha256(file).equals(sha, ignoreCase = true)) {
                    file.delete()
                    Prefs.clearUpdateDownloadState(clearUrl = true, clearSha = true)
                    _progress.value = DownloadState(
                        st.id, DownloadManager.STATUS_FAILED, st.downloaded, st.total, DownloadManager.ERROR_FILE_ERROR, null
                    )
                    reportFailure(context, "安装包校验失败，请重试")
                    return
                }
            }
            pendingApk = file
            Prefs.setUpdateReady(path)
            _progress.value = DownloadState(st.id, DownloadManager.STATUS_SUCCESSFUL, file.length(), file.length(), 0, file)
            Diag.d("update: background download done $path ${file.length()} bytes")

            val activity = Foreground.current
            if (activity is androidx.appcompat.app.AppCompatActivity && !activity.isFinishing && !activity.isDestroyed) {
                withContext(Dispatchers.Main) { UpdatePrompt.installNow(activity, file) }
            } else {
                UpdateNotifier.notifyReady(context, Prefs.updateDownloadVersion)
            }
        } finally {
            synchronized(handlingLock) {
                if (handlingPath == path) handlingPath = null
            }
        }
    }

    /**
     * 下载失败。
     *
     * 有一类失败是「文件写不进去」（个别 ROM 的系统下载器进不了应用私有目录），
     * 这时退回 App 自己直连下载到内部存储，功能不倒退。
     */
    private suspend fun onDownloadFailed(context: Context, st: DownloadState) {
        val reason = st.reason
        val fileError = reason == DownloadManager.ERROR_FILE_ERROR ||
            reason == DownloadManager.ERROR_FILE_ALREADY_EXISTS ||
            reason == DownloadManager.ERROR_CANNOT_RESUME
        if (fileError) {
            Diag.e("update: system download file error ($reason), fallback to in-app download")
            fallbackDownload(context, st.id)
            return
        }
        Prefs.clearUpdateDownloadState(clearUrl = true, clearSha = false)
        _progress.value = st
        Diag.e("update: download failed reason=$reason")
        reportFailure(context, "下载失败（系统返回 $reason），请检查网络后重试")
    }

    private suspend fun reportFailure(context: Context, message: String) {
        val activity = Foreground.current
        if (activity is androidx.appcompat.app.AppCompatActivity && !activity.isFinishing && !activity.isDestroyed) {
            withContext(Dispatchers.Main) {
                UpdatePrompt.showError(activity, message)
            }
        } else {
            UpdateNotifier.notifyFailed(context)
        }
    }

    /** 兜底：系统下载器写不了文件时，用 App 内直连下载到内部 filesDir/update/。 */
    private fun fallbackDownload(context: Context, taskId: Long) {
        val info = cachedLatest ?: run {
            Prefs.clearUpdateDownloadState(clearUrl = true, clearSha = false)
            _progress.value = DownloadState(taskId, DownloadManager.STATUS_FAILED, 0L, 0L, DownloadManager.ERROR_UNKNOWN, null)
            scope.launch { reportFailure(context, "下载失败，请重试") }
            return
        }
        if (!isHttpsUrl(info.apkUrl)) {
            Prefs.clearUpdateDownloadState(clearUrl = true, clearSha = false)
            _progress.value = DownloadState(taskId, DownloadManager.STATUS_FAILED, 0L, 0L, DownloadManager.ERROR_UNKNOWN, null)
            scope.launch { reportFailure(context, "仅支持 HTTPS 下载地址") }
            return
        }
        Prefs.clearUpdateDownloadState(clearUrl = false, clearSha = false)
        scope.launch(Dispatchers.IO) {
            try {
                val apk = download(context, info) { _, done, total ->
                    _progress.value = DownloadState(
                        id = taskId,
                        status = DownloadManager.STATUS_RUNNING,
                        downloaded = done,
                        total = total,
                        reason = 0,
                        file = null
                    )
                }
                // download() 已经完成 sha256 与签名校验，直接进入完成流程避免重复读取
                onDownloadDone(
                    context,
                    DownloadState(taskId, DownloadManager.STATUS_SUCCESSFUL, apk.length(), apk.length(), 0, apk),
                    alreadyVerified = true
                )
            } catch (e: Exception) {
                Diag.e("update: fallback download failed ${e.message}")
                Prefs.clearUpdateDownloadState(clearUrl = true, clearSha = false)
                _progress.value = DownloadState(taskId, DownloadManager.STATUS_FAILED, 0L, 0L, DownloadManager.ERROR_UNKNOWN, null)
                reportFailure(context, e.message ?: "下载失败")
            }
        }
    }

    /** 过滤版本号里的路径穿越、斜杠与控制字符，避免构造出目录外的文件路径。 */
    internal fun apkName(info: Info): String = apkNameForVersion(info.displayName)

    private fun apkNameForVersion(version: String): String {
        val safe = version
            .replace(Regex("[^A-Za-z0-9._-]"), "_")
            .replace(Regex("\\.{2,}"), "_")
            .trim('.', '_', ' ')
            .take(64)
            .ifBlank { "update" }
        return "aiime-$safe.apk"
    }

    private fun resolveSafeFile(dir: File, name: String): File? {
        val dirCanon = runCatching { dir.canonicalFile }.getOrNull() ?: return null
        val fileCanon = runCatching { File(dirCanon, name).canonicalFile }.getOrNull() ?: return null
        return fileCanon.takeIf { it.parentFile == dirCanon }
    }

    private fun isInUpdateDir(context: Context, file: File): Boolean {
        val canon = runCatching { file.canonicalFile }.getOrNull() ?: return false
        val dirs = listOfNotNull(
            File(context.filesDir, DOWNLOAD_DIR),
            context.getExternalFilesDir(DOWNLOAD_DIR)
        )
        return dirs.any { d ->
            val dCanon = runCatching { d.canonicalFile }.getOrNull()
            dCanon != null && canon.parentFile == dCanon
        }
    }

    private fun refererOf(url: String): String? =
        runCatching { URL(url).let { "${it.protocol}://${it.host}/" } }.getOrNull()

    // endregion

    // region 下载与安装

    /** 直连下载到内部私有目录 filesDir/update/，边下边回报百分比（-1 表示服务器没给总长度）。 */
    fun download(
        context: Context,
        info: Info,
        onProgress: (percent: Int, downloaded: Long, total: Long) -> Unit
    ): File {
        if (!isHttpsUrl(info.apkUrl)) throw IOException("仅支持 HTTPS 下载地址")
        val dir = File(context.filesDir, DOWNLOAD_DIR).apply { mkdirs() }
        val target = resolveSafeFile(dir, apkName(info)) ?: throw IOException("安装包文件名非法")
        // 清掉上一版的残留，避免占空间
        dir.listFiles()?.forEach { if (it.name != target.name && it.name.endsWith(".apk")) it.delete() }

        val tmp = File(dir, target.name + ".part")
        if (tmp.exists()) tmp.delete()

        val conn = open(info.apkUrl)
        try {
            if (conn.responseCode !in 200..299) throw IOException("下载失败（HTTP ${conn.responseCode}）")
            if (!isHttpsUrl(conn.url.toString())) throw IOException("仅支持 HTTPS 下载地址")
            val total = conn.contentLengthLong.takeIf { it > 0 } ?: info.sizeBytes
            var downloaded = 0L
            var lastPercent = -2
            conn.inputStream.use { input ->
                tmp.outputStream().use { out ->
                    val buf = ByteArray(64 * 1024)
                    while (true) {
                        val n = input.read(buf)
                        if (n < 0) break
                        out.write(buf, 0, n)
                        downloaded += n
                        val percent = if (total > 0) (downloaded * 100 / total).toInt() else -1
                        if (percent != lastPercent) {
                            lastPercent = percent
                            onProgress(percent, downloaded, total)
                        }
                    }
                }
            }
            if (target.exists()) target.delete()
            if (!tmp.renameTo(target)) {
                tmp.copyTo(target, overwrite = true)
                tmp.delete()
            }
        } catch (e: Exception) {
            tmp.delete()
            throw if (e is IOException) e else IOException(e.message ?: "下载中断")
        } finally {
            conn.disconnect()
        }

        if (info.sha256.isNotBlank()) {
            val actual = sha256(target)
            if (!actual.equals(info.sha256, ignoreCase = true)) {
                target.delete()
                throw IOException("安装包校验失败，请重试")
            }
        }
        // 终极校验：即使 sha256 为空（如 GitHub Release API 兜底），签名证书也必须与已装应用一致。
        if (!verifySigner(context, target)) {
            target.delete()
            throw IOException("安装包签名与当前版本不一致，已阻止安装")
        }
        Diag.d("update: downloaded ${target.absolutePath} ${target.length()} bytes")
        return target
    }

    /**
     * 下载到的 apk 是否由同一张证书签名。返回 false 说明包被替换过（或本机装的是别处来源的包）。
     * API 28+ 走 GET_SIGNING_CERTIFICATES，API 26–27 回退 GET_SIGNATURES。
     */
    fun verifySigner(context: Context, apk: File): Boolean {
        if (!apk.exists() || apk.length() <= 0) return false
        val pm = context.packageManager
        val flags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            PackageManager.GET_SIGNING_CERTIFICATES
        } else {
            @Suppress("DEPRECATION")
            PackageManager.GET_SIGNATURES
        }
        val self = runCatching {
            signingCertDigests(pm.getPackageInfo(context.packageName, flags))
        }.getOrNull()
        if (self.isNullOrEmpty()) return false
        val target = runCatching {
            signingCertDigests(pm.getPackageArchiveInfo(apk.absolutePath, flags))
        }.getOrNull()
        if (target.isNullOrEmpty()) return false
        val same = self == target
        if (!same) Diag.e("update: signer mismatch self=$self target=$target")
        return same
    }

    private fun signingCertDigests(info: android.content.pm.PackageInfo?): Set<String>? {
        if (info == null) return null
        val certs = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            info.signingInfo?.apkContentsSigners
        } else {
            @Suppress("DEPRECATION")
            info.signatures
        }
        return certs?.map { sha256Of(it.toByteArray()) }?.toSet()?.takeIf { it.isNotEmpty() }
    }

    fun canInstall(context: Context): Boolean =
        Build.VERSION.SDK_INT < Build.VERSION_CODES.O || context.packageManager.canRequestPackageInstalls()

    /** 跳「安装未知应用」授权页，用户返回后由 Activity.onResume 续装。 */
    fun openInstallPermission(context: Context) {
        val intent = Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:${context.packageName}"))
        if (runCatching { context.startActivity(intent) }.isFailure) {
            runCatching { context.startActivity(Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES)) }
        }
    }

    /** 拉起系统安装器；安装前始终重新校验目录与签名，没权限时记下待装包并返回 false。 */
    fun installApk(context: Context, apk: File): Boolean {
        if (!apk.exists() || apk.length() <= 0 || !isInUpdateDir(context, apk)) return false
        if (!verifySigner(context, apk)) {
            apk.delete()
            pendingApk = null
            Prefs.updatePendingApk = ""
            return false
        }
        if (!canInstall(context)) {
            pendingApk = apk
            awaitingPermission = true
            return false
        }
        val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", apk)
        val intent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, "application/vnd.android.package-archive")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        val ok = runCatching { context.startActivity(intent) }.isSuccess
        if (ok) {
            pendingApk = null
            Prefs.updatePendingApk = ""
        }
        return ok
    }

    // endregion

    private fun open(url: String): HttpURLConnection {
        if (!isHttpsUrl(url)) throw IOException("仅支持 HTTPS 连接")
        val conn = URL(url).openConnection() as HttpURLConnection
        conn.connectTimeout = TIMEOUT_CONNECT
        conn.readTimeout = TIMEOUT_READ
        conn.instanceFollowRedirects = true
        conn.setRequestProperty("User-Agent", "AiIme/${BuildConfig.VERSION_NAME} (Android)")
        // Gitee 附件下载会校验 Referer，缺了容易被 403
        runCatching { URL(url) }.getOrNull()?.let {
            conn.setRequestProperty("Referer", "${it.protocol}://${it.host}/")
        }
        return conn
    }

    private fun httpGet(url: String): String {
        Diag.d("update: GET ${hostOf(url)}")
        val conn = open(url)
        try {
            conn.setRequestProperty("Accept", "application/json, text/plain, */*")
            conn.setRequestProperty("Cache-Control", "no-cache")
            val code = conn.responseCode
            if (!isHttpsUrl(conn.url.toString())) throw IOException("仅支持 HTTPS 连接")
            val text = (if (code in 200..299) conn.inputStream else conn.errorStream)
                ?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }.orEmpty()
            return when (code) {
                in 200..299 -> text
                403 -> throw IOException("仓库未公开或接口受限（403）")
                404 -> {
                    // Gitee 对私有/不存在的仓库也回 404，靠 body 区分：
                    // 仓库不可见 → 真错误；仓库可见但没发版 → 静默当作已是最新
                    if (text.contains("Not Found Project", ignoreCase = true)) {
                        throw IOException("仓库不存在或未公开（404）")
                    }
                    throw NoReleaseException("还没有发布版本（404）")
                }
                else -> throw IOException("版本接口不可用（HTTP $code）")
            }
        } finally {
            conn.disconnect()
        }
    }

    private fun hostOf(url: String): String =
        runCatching { URL(url).host }.getOrDefault(url.take(40))

    private fun sha256(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buf = ByteArray(64 * 1024)
            while (true) {
                val n = input.read(buf)
                if (n < 0) break
                digest.update(buf, 0, n)
            }
        }
        return digest.digest().joinToString("") { String.format(Locale.ROOT, "%02x", it) }
    }

    private fun sha256Of(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { String.format(Locale.ROOT, "%02x", it) }
}
