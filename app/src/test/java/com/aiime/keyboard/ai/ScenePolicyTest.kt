package com.aiime.keyboard.ai

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** 场景识别与策略映射单测（不含已移除的 defaultVoiceLevel）。 */
class ScenePolicyTest {

    @Test
    fun `of 按包名精准识别各类应用`() {
        assertEquals(AppScene.CHAT, ScenePolicy.of("com.tencent.mm"))
        assertEquals(AppScene.CHAT, ScenePolicy.of("org.telegram.messenger"))
        assertEquals(AppScene.MAIL, ScenePolicy.of("com.google.android.gm"))
        assertEquals(AppScene.MAIL, ScenePolicy.of("com.netease.mail"))
        assertEquals(AppScene.DOC, ScenePolicy.of("md.obsidian"))
        assertEquals(AppScene.DOC, ScenePolicy.of("com.microsoft.office.word"))
        assertEquals(AppScene.CODE, ScenePolicy.of("com.termux"))
        assertEquals(AppScene.CODE, ScenePolicy.of("com.jetbrains"))
        assertEquals(AppScene.SOCIAL, ScenePolicy.of("com.xingin.xhs"))
        assertEquals(AppScene.SOCIAL, ScenePolicy.of("com.zhihu.android"))
        assertEquals(AppScene.OTHER, ScenePolicy.of("com.example.unknown"))
    }

    @Test
    fun `of 在包名未知时按应用名关键词兜底`() {
        assertEquals(AppScene.CHAT, ScenePolicy.of("unknown.pkg", "微信分身"))
        assertEquals(AppScene.CHAT, ScenePolicy.of(null, "QQ轻聊版"))
        assertEquals(AppScene.MAIL, ScenePolicy.of(null, "企业邮箱"))
        assertEquals(AppScene.MAIL, ScenePolicy.of("", "我的邮件"))
        assertEquals(AppScene.DOC, ScenePolicy.of(null, "腾讯文档"))
        assertEquals(AppScene.DOC, ScenePolicy.of(null, "学习笔记"))
        assertEquals(AppScene.CODE, ScenePolicy.of(null, "Termux Nightly"))
        assertEquals(AppScene.SOCIAL, ScenePolicy.of(null, "小红书"))
        assertEquals(AppScene.SOCIAL, ScenePolicy.of(null, "微博国际版"))
        assertEquals(AppScene.OTHER, ScenePolicy.of(null, null))
        assertEquals(AppScene.OTHER, ScenePolicy.of("", ""))
    }

    @Test
    fun `toneFor 按场景拼接语气指令`() {
        assertEquals("自然", ScenePolicy.toneFor(AppScene.OTHER, "自然"))
        assertTrue(ScenePolicy.toneFor(AppScene.CHAT, "幽默").startsWith("幽默"))
        assertTrue(ScenePolicy.toneFor(AppScene.MAIL, "幽默").contains("正式"))
        assertTrue(ScenePolicy.toneFor(AppScene.MAIL, "幽默").contains("幽默"))
        assertTrue(ScenePolicy.toneFor(AppScene.DOC, "热情").contains("书面"))
        assertTrue(ScenePolicy.toneFor(AppScene.CODE, "热情").contains("不要润色"))
        assertTrue(ScenePolicy.toneFor(AppScene.SOCIAL, "简洁").contains("简洁"))
    }

    @Test
    fun `maxChars 与 allowsAutoSend 符合场景预期`() {
        assertEquals(30, ScenePolicy.maxChars(AppScene.CHAT))
        assertEquals(80, ScenePolicy.maxChars(AppScene.MAIL))
        assertEquals(60, ScenePolicy.maxChars(AppScene.DOC))
        assertEquals(80, ScenePolicy.maxChars(AppScene.CODE))
        assertEquals(40, ScenePolicy.maxChars(AppScene.SOCIAL))
        assertEquals(30, ScenePolicy.maxChars(AppScene.OTHER))

        assertTrue(ScenePolicy.allowsAutoSend(AppScene.CHAT))
        assertFalse(ScenePolicy.allowsAutoSend(AppScene.MAIL))
        assertFalse(ScenePolicy.allowsAutoSend(AppScene.DOC))
        assertFalse(ScenePolicy.allowsAutoSend(AppScene.CODE))
        assertFalse(ScenePolicy.allowsAutoSend(AppScene.SOCIAL))
        assertFalse(ScenePolicy.allowsAutoSend(AppScene.OTHER))
    }
}
