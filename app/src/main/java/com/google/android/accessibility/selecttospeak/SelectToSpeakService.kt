/*
 * Copyright (C) 2026 ankio(ankio@ankio.net)
 * Licensed under the Apache License, Version 3.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *         http://www.apache.org/licenses/LICENSE-3.0
 *
 *  Unless required by applicable law or agreed to in writing, software
 *  distributed under the License is distributed on an "AS IS" BASIS,
 *  WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 *  See the License for the specific language governing permissions and
 *   limitations under the License.
 */

@file:Suppress("DEPRECATION")

package com.google.android.accessibility.selecttospeak

import android.accessibilityservice.AccessibilityService
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import com.google.android.accessibility.selecttospeak.SelectToSpeakService.Companion.instance
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull
import net.ankio.auto.service.AnalysisUtils
import net.ankio.auto.service.OcrService
import net.ankio.auto.service.ocr.PageSignatureManager
import net.ankio.auto.storage.Logger
import net.ankio.auto.utils.PrefManager
import net.ankio.auto.utils.Debounce

/**
 * OCR 无障碍服务
 *
 * 职责：
 * - 跟踪当前前台应用包名及 Activity（通过窗口变化事件）
 * - 页面切换时自动触发 OCR：当切换到已记住页面或白名单应用时
 * - 通过 takeScreenshot 获取屏幕截图
 * - 提供收起通知栏能力（performGlobalAction）
 *
 * 该服务仅在用户选择「无障碍」授权方式时由系统启动，
 * 通过静态 [instance] 引用供 [net.ankio.auto.service.ocr.OcrTools] 访问。
 */
class SelectToSpeakService : AccessibilityService() {

    companion object {
        /** 当前服务实例，null 表示服务未运行 */
        @Volatile
        var instance: SelectToSpeakService? = null
            private set

        /** 最近一次检测到的前台应用包名 */
        @Volatile
        var topPackage: String? = null
            private set

        /** 最近一次检测到的 Activity 类名（TYPE_WINDOW_STATE_CHANGED 时 event.className） */
        @Volatile
        var topActivity: String? = null
            private set

        private var lastContentFingerprint: String? = null
        private var reservedAt = 0L
        private var ticket = 0L

        @Synchronized
        internal fun reserve(fingerprint: String, now: Long): Long? {
            if (lastContentFingerprint == fingerprint && now - reservedAt in 0 until 5_000L) return null
            lastContentFingerprint = fingerprint
            reservedAt = now
            return ++ticket
        }

        @Synchronized
        fun releaseFailed(id: Long) {
            if (id != 0L && id == ticket) lastContentFingerprint = null
        }

        var structFp: String? = null

    }

    /** 内容变化防抖：最后一次变化后 500ms 执行，保证一定会执行 */
    private val contentChangeDebounce = Debounce<Unit>(delayMs = 500) {
        processContentChange()
    }

    private fun filterPkg(pkg: String?): Boolean {
        if (pkg.isNullOrEmpty()) {
            Logger.d("Package name is null or empty, skip")
            return false
        }

        val p = pkg.lowercase()

        // 1. 过滤标准 Android 系统组件
        if (p == "android" || p.startsWith("com.android.")) {
            Logger.d("Filter out Android system package: $pkg")
            return false
        }

        // 2. 过滤常见的厂商系统/设置/安全弹窗组件
        if (p.contains("systemui") || p.contains("settings") ||
            p.contains("safecenter") || p.contains("permissioncontroller")
        ) {
            Logger.d("Filter out system/settings package: $pkg")
            return false
        }

        // 3. 过滤桌面 (Launcher)

        val androidLauncherList = listOf<String>(
            "com.google.android.apps.nexuslauncher",   // Google Pixel (Pixel Launcher)
            "com.sec.android.app.launcher",             // 三星 (One UI Home)
            "com.miui.home",                            // 小米/红米 (MIUI/HyperOS)
            "com.huawei.android.launcher",              // 华为 (HarmonyOS/EMUI)
            "com.hihonor.android.launcher",             // 荣耀 (MagicOS)
            "com.oppo.launcher",                        // OPPO (ColorOS)
            "com.vivo.launcher",                        // vivo (部分海外版或新机型)
            "net.oneplus.launcher",                     // 一加 (氢OS/早期氧OS)
            "com.meizu.flyme.launcher",                 // 魅族 (Flyme)
            "com.motorola.launcher3",                   // 摩托罗拉
            "com.android.launcher3",                    // AOSP/原生安卓/类原生
            "com.transsion.hilauncher",                 // 传音 (Tecno/Infinix)
            "com.nothing.launcher"                      // Nothing Phone
        )

        if (androidLauncherList.any { p.contains(it) }) {
            Logger.d("Filter out known launcher package: $pkg")
            return false
        }

        return true
    }

    suspend fun getTopPackage(): String? = withTimeoutOrNull(10_000L) {
        topPackage?.takeIf { it.isNotBlank() }?.let { return@withTimeoutOrNull it }
        while (instance === this@SelectToSpeakService) {
            val node = runCatching { rootInActiveWindow }.getOrNull()
            if (node != null) {
                val pkg = try { node.packageName?.toString() } finally { node.recycle() }
                return@withTimeoutOrNull pkg?.takeIf(::filterPkg)?.also { topPackage = it }
            }
            delay(500)
        }
        null
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        Logger.d("Accessibility service connected")
        // 每次 onServiceConnected 都启动主 Activity 会把用户从待识别 App（银行/微信等）强行拉回自动记账，
        // 且此时 topPackage 尚未更新，易触发「无法正确识别前台应用」。
        // 从系统设置开启无障碍后，用户按返回键即可回到原应用。
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        event ?: return
        val pkg = event.packageName?.toString() ?: return
        if (!filterPkg(pkg)) return

        when (event.eventType) {
            AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED -> {
                topPackage = pkg
                topActivity = event.className?.toString()?.takeIf { it.isNotBlank() }
                Logger.d("[OcrTopApp] cache updated: topPackage=$pkg topActivity=$topActivity")
            }

            AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED -> {
                if (!PrefManager.ocrAccessibilityAutoTrigger) return
                contentChangeDebounce.run()
            }

            else -> {

            }
        }
    }

    /** 防抖后的实际处理：收集结构指纹进行匹配，内容指纹去重 */
    private fun processContentChange() {
        val pkg = topPackage ?: return
        val activity = topActivity ?: ""
        // 收集视图结构指纹用于精确匹配页面，并同步到伴生对象供手动 OCR 记住页面复用
        val currentStructFp = collectStructureFingerprint()
        structFp = currentStructFp
        if (!PageSignatureManager.matches(pkg, activity, currentStructFp)) {
            Logger.d("Page not matched: pkg=$pkg, activity=$activity")
            return
        }

        val rawText = collectPageText(maxDepth = 50)
        if (rawText.isBlank()) {
            Logger.d("Page text empty, skip: pkg=$pkg")
            return
        }
        if (!AnalysisUtils.inWhitelist(rawText) || AnalysisUtils.inBlackList(rawText)) return
        if (!PrefManager.aiBillRecognition) return
        val contentFp = generateFingerprint("$pkg|$activity|$rawText")
        val id = reserve(contentFp, android.os.SystemClock.elapsedRealtime()) ?: return
        OcrService.request(this, manual = false, reservation = id)
    }

    /** 交易内容独立于结构匹配。保留金额、单号及时间，仅缓存摘要。 */
    fun generateFingerprint(ocrText: String): String {
        if (ocrText.isBlank()) return ""
        val normalized = ocrText.replace(Regex("(?<=\\d),(?=\\d)"), "")
            .replace(Regex("\\s+"), " ").trim()
        val bytes = java.security.MessageDigest.getInstance("SHA-256").digest(normalized.toByteArray())
        return android.util.Base64.encodeToString(bytes, android.util.Base64.NO_WRAP)
    }

    /**
     * 收集页面视图结构指纹：类名 + id + name 骨架。
     * 不含文本，不受数据变化影响；同一页面布局始终产生近似结果。
     * - class: 节点类名（短名）
     * - id: viewIdResourceName 最后一段（如 btn_submit）
     * - name: contentDescription 归一化后（数字替换为 #，截断 30 字符）
     */
    fun collectStructureFingerprint(): String {
        val root = runCatching { rootInActiveWindow }.getOrNull()
        if (root == null) {
            Logger.d("rootInActiveWindow is null, cannot collect structure")
            return ""
        }
        return try { buildStructureSkeleton(root, 0, 5) } finally { root.recycle() }
    }


    /**
     * 递归构建结构骨架：class + id + name，每层最多取前 10 个子节点。
     * 格式：cls / cls#id / cls@name / cls#id@name
     */
    private fun buildStructureSkeleton(
        node: AccessibilityNodeInfo,
        depth: Int,
        maxDepth: Int
    ): String {
        if (depth > maxDepth) return ""
        val descriptor = buildNodeDescriptor(node)
        val childCount = minOf(node.childCount, 10)
        val children = (0 until childCount).mapNotNull { i ->
            node.getChild(i)?.let { child ->
                try { buildStructureSkeleton(child, depth + 1, maxDepth) } finally { child.recycle() }
            }
        }.filter { it.isNotEmpty() }
        return if (children.isEmpty()) descriptor else "$descriptor[${children.joinToString(",")}]"
    }

    /**
     * 构建单节点描述符：class + id(viewIdResourceName) + name(contentDescription)
     * - id: 取 viewIdResourceName 最后一段，如 "com.xx:id/btn_ok" -> "btn_ok"
     * - name: contentDescription 归一化（数字->#，空白归一，截断 30 字符）
     */
    private fun buildNodeDescriptor(node: AccessibilityNodeInfo): String {
        val cls = node.className?.toString()?.substringAfterLast('.') ?: "?"
        val id =
            node.viewIdResourceName?.substringAfterLast('/')?.takeIf { it.isNotBlank() }
        val name = node.contentDescription?.toString()
            ?.replace(Regex("\\d+(\\.\\d+)?"), "#")
            ?.replace(Regex("\\s+"), " ")
            ?.trim()
            ?.take(30)
            ?.takeIf { it.isNotBlank() }
        return buildString {
            append(cls)
            id?.let { append("#$it") }
            name?.let { append("@$it") }
        }
    }

    /**
     * 从当前窗口无障碍树收集文本（最多 [maxDepth] 层）
     * 用于生成内容指纹，供 [PageSignatureManager.matches] 模糊匹配
     *
     * 策略：
     * 1. 常规遍历收集原生控件文本
     * 2. 专项处理 WebView：findAccessibilityNodeInfosByText 对 WebView 无效，需先递归找出 WebView 节点再遍历其子控件
     * 3. WebView 子控件无 ID，只能获取 contentDescription 等有限信息；加载完成后可获取包括屏幕外在内的全部内容
     */
    private fun collectPageText(maxDepth: Int): String {
        val root = runCatching { rootInActiveWindow }.getOrNull()
        if (root == null) {
            Logger.d("rootInActiveWindow is null, cannot collect page text")
            return ""
        }
        return try { collectTextFromNodeWithWebView(root, 0, maxDepth) } finally { root.recycle() }
    }

    /**
     * 遍历收集文本，遇到 WebView 时专项遍历其子控件
     */
    private fun collectTextFromNodeWithWebView(
        node: AccessibilityNodeInfo,
        depth: Int,
        maxDepth: Int
    ): String {
        if (depth > maxDepth) return ""
        val texts = mutableListOf<String>()
        val childCount = node.childCount
        if (childCount > 0) {
            for (i in 0 until childCount) {
                node.getChild(i)?.let { child ->
                    try {
                    val grandchildCount = child.childCount
                    if (grandchildCount > 0) {
                        texts.add(collectTextFromNodeWithWebView(child, depth + 1, maxDepth))
                    } else {
                        child.text?.toString()?.takeIf { it.isNotBlank() }?.let { texts.add(it) }
                        child.contentDescription?.toString()?.takeIf { it.isNotBlank() }
                            ?.let { texts.add(it) }
                    }
                    } finally { child.recycle() }
                }
            }
        } else {
            node.text?.toString()?.takeIf { it.isNotBlank() }?.let { texts.add(it) }
            node.contentDescription?.toString()?.takeIf { it.isNotBlank() }?.let { texts.add(it) }
        }
        return texts.filter { it.isNotBlank() }.joinToString(" ")
    }

    override fun onInterrupt() {
        Logger.w("Accessibility service interrupted")
    }

    override fun onDestroy() {
        super.onDestroy()
        Logger.d("Accessibility service destroyed")
        contentChangeDebounce.cancel()
        if (instance !== this) return
        instance = null
        lastContentFingerprint = null
        structFp = null
        topPackage = null
        topActivity = null
    }
}
