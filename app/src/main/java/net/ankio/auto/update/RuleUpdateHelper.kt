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

package net.ankio.auto.update

import android.content.Context
import com.google.gson.Gson
import com.google.gson.JsonArray
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import net.ankio.auto.R
import net.ankio.auto.http.api.RuleManageAPI
import net.ankio.auto.http.license.RuleAPI
import net.ankio.auto.storage.CacheManager
import net.ankio.auto.storage.Logger
import net.ankio.auto.storage.ZipUtils
import net.ankio.auto.ui.api.BaseSheetDialog
import net.ankio.auto.ui.dialog.UpdateDialog
import net.ankio.auto.ui.utils.LoadingUtils
import net.ankio.auto.ui.utils.ToastUtils
import net.ankio.auto.utils.CoroutineUtils.launchOnMain
import net.ankio.auto.utils.CoroutineUtils.withMain
import net.ankio.auto.utils.PrefManager
import org.ezbook.server.constant.DataType
import org.ezbook.server.db.model.RuleModel
import org.ezbook.server.tools.runCatchingExceptCancel
import java.io.File

/**
 * 规则更新工具类：负责检查并执行规则更新。
 *
 * 职责：
 * - 检查云端规则版本
 * - 展示更新对话框
 * - 下载并应用规则包（含规则与分类映射）
 */
object RuleUpdateHelper {
    private val updating = Mutex()

    /** 是否允许自动检查规则更新 */
    fun isAutoCheckEnabled(): Boolean = PrefManager.autoCheckRuleUpdate

    suspend fun check(): UpdateModel? {
        return runCatchingExceptCancel {
            val json = RuleAPI.lastVer(PrefManager.ruleVersion.isEmpty())
            val model = checkNotNull(VersionUtils.fromJSON(json))
            if (VersionUtils.isCloudVersionNewer(
                    PrefManager.ruleVersion,
                    model.version
                )
            ) model else null
        }.onFailure {
            CacheManager.remove("rule_version")
        }.getOrNull()
    }

    /**
     * 检查规则更新，如有更新则弹窗并在用户确认后执行更新。
     *
     * @param context 用于展示 UI
     * @param fromUser 是否用户主动触发（决定提示文案）
     * @param onUpdated 更新完成后的回调（用于刷新 UI）
     */
    suspend fun checkAndShow(context: Context, fromUser: Boolean, onUpdated: (() -> Unit)? = null) {
        if (fromUser) {
            ToastUtils.info(R.string.check_update)
        }

        val update = check()

        if (update == null) {
            if (fromUser) ToastUtils.error(R.string.no_need_to_update)
            return
        }

        withMain {
            BaseSheetDialog.create<UpdateDialog>(context)
                .setUpdateModel(update)
                .setRuleTitle(context.getString(R.string.rule))
                .setOnClickUpdate {
                    launchOnMain {
                        if (updateRule(context, update)) withMain { onUpdated?.invoke() }
                    }
                }
                .show()
        }
    }

    /**
     * 执行规则更新：下载、解压、落库并更新本地版本信息。
     */
    suspend fun updateRule(context: Context, updateModel: UpdateModel): Boolean = updating.withLock {
        withContext(Dispatchers.IO) {
            val file = context.cacheDir.resolve("rule.zip")
            val zipDir = context.cacheDir.resolve("rule")
            var loading: LoadingUtils? = null
            try {
                runCatchingExceptCancel {
                    withMain {
                        loading = LoadingUtils(context)
                        loading?.show(context.getString(R.string.downloading))
                    }
                    check(zipDir.deleteRecursively())
                    if (file.exists()) check(file.delete())
                    check(RuleAPI.download(updateModel.version, file))
                    val passwd = if (VersionUtils.isCloudVersionNewer("v0.5.6", updateModel.version)) {
                        PrefManager.token
                    } else null

                    ZipUtils.unzip(file.absolutePath, zipDir.absolutePath, passwd) { filename ->
                        loading?.setText(
                            context.getString(R.string.unzip, filename.substringAfterLast("/"))
                        )
                    }
                    loading?.setText(context.getString(R.string.unzip_finish))
                    val distDir = if (VersionUtils.isCloudVersionNewer("v0.5.6", updateModel.version)) {
                        zipDir
                    } else {
                        zipDir.resolve("home/runner/work/AutoRule/AutoRule/dist")
                    }

                    applyPack(distDir, updateModel.version)

                    PrefManager.ruleVersion = updateModel.version
                    PrefManager.ruleUpdate = updateModel.date
                    withMain { ToastUtils.info(R.string.update_success) }
                }.onFailure {
                    CacheManager.remove("rule_version")
                    Logger.w("规则更新未完成")
                    withMain { ToastUtils.error(R.string.update_error) }
                }.isSuccess
            } finally {
                zipDir.deleteRecursively()
                file.delete()
                withContext(NonCancellable + Dispatchers.Main) { loading?.close() }
            }
        }
    }

    internal suspend fun applyPack(dist: File, version: String) {
        require(version.isNotBlank())
        val gson = Gson()
        fun read(path: String): String {
            val file = dist.resolve(path)
            require(file.isFile && file.canonicalFile == file.absoluteFile)
            return file.readText().also { require(it.isNotBlank()) }
        }
        fun array(path: String) = gson.fromJson(read(path), JsonArray::class.java)
            .also { require(it.size() > 0) }
        fun text(value: com.google.gson.JsonElement) = value.asJsonPrimitive.run {
            require(isString && asString.isNotBlank() && asString == asString.trim())
            asString
        }
        val categories = array("category.json").map(::text)
        require(categories.distinct().size == categories.size)
        val scripts = mutableSetOf("common.js", "category.js")
        val auto = PrefManager.autoRecordBill
        val rules = array("rules.json").map { item ->
            val row = item.asJsonObject
            val path = text(row["path"]).removePrefix("./")
            require(path.endsWith(".js") && scripts.add(path) && '\\' !in path)
            require(path.split('/').none { it.isBlank() || it == "." || it == ".." })
            RuleModel().apply {
                name = text(row["ruleChineseName"])
                systemRuleName = text(row["ruleName"])
                app = text(row["ruleApp"])
                type = when (text(row["ruleType"])) {
                    "app", "helper" -> DataType.DATA.name
                    "notice" -> DataType.NOTICE.name
                    "ocr" -> DataType.OCR.name
                    else -> error("Unsupported rule type")
                }
                js = read(path)
                creator = "system"
                updateAt = System.currentTimeMillis()
                autoRecord = auto
            }
        }
        require(rules.distinctBy { it.name }.size == rules.size)
        require(rules.distinctBy { it.systemRuleName }.size == rules.size)
        RuleManageAPI.applyRulePack(rules, read("common.js"), read("category.js"), categories, version)
    }
}
