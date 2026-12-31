package com.aiime.keyboard.data

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.File
import java.io.IOException
import java.lang.reflect.InvocationTargetException
import java.nio.file.Files

class UpdaterTest {

    private val base = "https://gitee.com/junjie2048/whisper-type/raw/master/update.json"

    private fun parse(body: String, url: String = base): Updater.Info {
        val m = Updater::class.java.getDeclaredMethod("parse", String::class.java, String::class.java)
        m.isAccessible = true
        return m.invoke(Updater, body, url) as Updater.Info
    }

    @Test
    fun `版本号逐段比较而非字符串比较`() {
        assertTrue(Updater.compareVersion("1.10.0", "1.9.9") > 0)
        assertTrue(Updater.compareVersion("v1.2.12", "1.2.12") == 0)
        assertTrue(Updater.compareVersion("1.2.12", "1.2.13") < 0)
        assertTrue(Updater.compareVersion("2.0", "1.99.99") > 0)
        assertEquals(0, Updater.compareVersion("1.2", "1.2.0"))
    }

    @Test
    fun `发行版列表跳过预发布并读取正文版本号`() {
        val apk = JSONObject()
            .put("name", "aiime.apk")
            .put("browser_download_url", "https://gitee.com/aiime.apk")
            .put("size", 1000)
        val arr = JSONArray()
            .put(JSONObject().put("tag_name", "v9.9.9").put("prerelease", true)
                .put("assets", JSONArray().put(apk)))
            .put(JSONObject().put("tag_name", "v1.2.13").put("draft", false)
                .put("body", "versionCode: 16\n**更新说明**")
                .put("assets", JSONArray().put(apk)))

        val info = parse(arr.toString())
        assertEquals("1.2.13", info.versionName)
        assertEquals(16, info.versionCode)
        assertEquals("https://gitee.com/aiime.apk", info.apkUrl)
        assertEquals(1000L, info.sizeBytes)
        assertTrue(info.changelog.contains("更新说明"))
        assertFalse(info.changelog.contains("**"))
    }

    @Test
    fun `发行版没挂apk视为没有新版本`() {
        val json = JSONObject().put("tag_name", "v1.2.13").put("assets", JSONArray())
        try {
            parse(json.toString())
            fail("没有 apk 附件应该抛 NoReleaseException")
        } catch (e: InvocationTargetException) {
            assertTrue(e.cause is Updater.NoReleaseException)
        }
    }

    @Test
    fun `自定义清单的相对地址按源地址补全`() {
        val json = JSONObject()
            .put("versionCode", 16)
            .put("versionName", "1.2.13")
            .put("apkUrl", "aiime-1.2.13.apk")
            .put("size", 123)
        val info = parse(json.toString())
        assertEquals(
            "https://gitee.com/junjie2048/whisper-type/raw/master/aiime-1.2.13.apk",
            info.apkUrl
        )
        assertEquals("1.2.13", info.displayName)
    }

    @Test
    fun `下载进度边界`() {
        assertEquals(50, Updater.DownloadState(1, 2, 50, 100, 0, null).percent)
        assertEquals(100, Updater.DownloadState(1, 2, 150, 100, 0, null).percent)
        assertEquals(-1, Updater.DownloadState(1, 2, 0, 0, 0, null).percent)
        // running/done/failed 只是 DownloadManager.STATUS_* 常量比较；
        // JVM 的 mockable android.jar 把这些常量全置 0，测不出东西，留给真机验证。
        assertEquals("新版本", Updater.Info(0, "", "", "", false, 0, "").displayName)
    }

    private fun apkNameFor(version: String): String =
        Updater.apkName(Updater.Info(0, version, "", "", false, 0, ""))

    private fun resolveSafeFile(dir: File, name: String): File? {
        val m = Updater::class.java.getDeclaredMethod("resolveSafeFile", File::class.java, String::class.java)
        m.isAccessible = true
        return m.invoke(Updater, dir, name) as File?
    }

    @Test
    fun `isHttpsUrl 仅放行合法 HTTPS 地址`() {
        assertTrue(Updater.isHttpsUrl("https://github.com/LHZ410/whisper-type/releases/download/v1.0/app.apk"))
        assertTrue(Updater.isHttpsUrl("HTTPS://example.com/update.json"))
        assertTrue(Updater.isHttpsUrl("  https://example.com/a.apk  "))

        assertFalse(Updater.isHttpsUrl("http://example.com/update.apk"))
        assertFalse(Updater.isHttpsUrl("file:///etc/passwd"))
        assertFalse(Updater.isHttpsUrl("javascript:alert(1)"))
        assertFalse(Updater.isHttpsUrl("https://"))
        assertFalse(Updater.isHttpsUrl("https://bad host/a.apk"))
        assertFalse(Updater.isHttpsUrl(""))
        assertFalse(Updater.isHttpsUrl("   "))
    }

    @Test
    fun `清单解析拒绝非 HTTPS 下载地址`() {
        val httpJson = JSONObject()
            .put("versionCode", 16)
            .put("versionName", "1.2.13")
            .put("apkUrl", "http://example.com/aiime.apk")
        try {
            parse(httpJson.toString())
            fail("http:// apkUrl 应被拒绝")
        } catch (e: InvocationTargetException) {
            assertTrue(e.cause is IOException)
        }

        val relJson = JSONObject()
            .put("versionCode", 16)
            .put("versionName", "1.2.13")
            .put("apkUrl", "aiime.apk")
        try {
            parse(relJson.toString(), url = "http://example.com/update.json")
            fail("相对地址补全为 http:// 时应被拒绝")
        } catch (e: InvocationTargetException) {
            assertTrue(e.cause is IOException)
        }

        val fileJson = JSONObject()
            .put("versionCode", 16)
            .put("versionName", "1.2.13")
            .put("apkUrl", "file:///data/local/tmp/evil.apk")
        try {
            parse(fileJson.toString())
            fail("file:// apkUrl 应被拒绝")
        } catch (e: InvocationTargetException) {
            assertTrue(e.cause is IOException)
        }
    }

    @Test
    fun `apkName 清洗路径穿越 斜杠与控制字符`() {
        assertEquals("aiime-1.2.13.apk", apkNameFor("1.2.13"))

        val traversal = apkNameFor("../../evil")
        assertEquals("aiime-evil.apk", traversal)
        assertFalse(traversal.contains(".."))
        assertFalse(traversal.contains('/'))
        assertFalse(traversal.contains('\\'))

        val dirty = apkNameFor("1.0/..\\foo\r\n\u0000bar")
        assertTrue(dirty.startsWith("aiime-") && dirty.endsWith(".apk"))
        assertFalse(dirty.contains(".."))
        assertFalse(dirty.contains('/'))
        assertFalse(dirty.contains('\\'))
        assertFalse(dirty.any { it.isISOControl() })

        assertEquals("aiime-update.apk", apkNameFor("../..///"))

        val longName = apkNameFor("1".repeat(100))
        assertEquals("aiime-".length + 64 + ".apk".length, longName.length)
    }

    @Test
    fun `resolveSafeFile 阻止越界路径`() {
        val dir = Files.createTempDirectory("updater-test").toFile()
        try {
            val ok = resolveSafeFile(dir, "aiime-1.2.3.apk")
            assertNotNull(ok)
            assertEquals(dir.canonicalFile, ok!!.parentFile)

            assertNull(resolveSafeFile(dir, "../escape.apk"))
            assertNull(resolveSafeFile(dir, "sub/a.apk"))
            assertNull(resolveSafeFile(dir, "/etc/passwd"))
        } finally {
            dir.deleteRecursively()
        }
    }
}
