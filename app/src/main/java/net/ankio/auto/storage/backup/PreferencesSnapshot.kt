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

package net.ankio.auto.storage.backup

import java.io.File

/**
 * 备份包中用户配置（shared_prefs 与 MMKV）的读写，纯文件操作，不依赖 Context，便于单元测试。
 *
 * 备份包结构：
 * - 新版（MMKV）：data_dir/files/mmkv/... + data_dir/shared_prefs/...
 * - 中间版（XML 快照）：data_dir/shared_prefs/...
 * - 旧版：根目录 settings.xml
 */
object PreferencesSnapshot {

    const val SNAPSHOT_PREFS_PATH = "data_dir/shared_prefs"
    const val SNAPSHOT_MMKV_PATH = "data_dir/files/mmkv"
    const val LEGACY_SETTINGS_FILE = "settings.xml"

    enum class RestoreResult { Snapshot, Legacy, Nothing }

    /**
     * 把 [dataDir]/shared_prefs（含主题等配置）与 [dataDir]/files/mmkv（PrefManager 主配置）
     * 复制到 [backupDir] 下的对应快照目录。
     * @return 至少复制了一个配置目录时返回 true，两者都不存在时返回 false
     */
    fun backup(dataDir: File, backupDir: File): Boolean {
        var copied = false
        val prefsDir = File(dataDir, "shared_prefs")
        if (prefsDir.exists()) {
            val snapshot = File(backupDir, SNAPSHOT_PREFS_PATH)
            prefsDir.copyRecursively(snapshot, overwrite = true)
            deleteBackupXmlFiles(snapshot)
            copied = true
        }
        val mmkvDir = File(dataDir, "files/mmkv")
        if (mmkvDir.exists()) {
            mmkvDir.copyRecursively(File(backupDir, SNAPSHOT_MMKV_PATH), overwrite = true)
            copied = true
        }
        return copied
    }

    /**
     * 从备份包恢复配置到 [dataDir]：
     * - 含 MMKV 快照：恢复 files/mmkv 与 shared_prefs（清理残留 .bak，不删除其它运行时文件）
     * - 仅含 shared_prefs 或旧版 settings.xml：恢复 XML 并清空现有 files/mmkv，
     *   让重启后的 PrefManager 重新执行一次性 XML → MMKV 迁移，避免因已有迁移标记导致静默丢配置。
     */
    fun restore(backupDir: File, dataDir: File): RestoreResult {
        val targetPrefsDir = File(dataDir, "shared_prefs")
        val targetMmkvDir = File(dataDir, "files/mmkv")
        val snapshotPrefsDir = File(backupDir, SNAPSHOT_PREFS_PATH)
        val snapshotMmkvDir = File(backupDir, SNAPSHOT_MMKV_PATH)

        if (snapshotMmkvDir.exists()) {
            if (snapshotPrefsDir.exists()) {
                restoreSharedPrefs(snapshotPrefsDir, targetPrefsDir)
            }
            clearDir(targetMmkvDir)
            targetMmkvDir.mkdirs()
            snapshotMmkvDir.copyRecursively(targetMmkvDir, overwrite = true)
            return RestoreResult.Snapshot
        }

        if (snapshotPrefsDir.exists()) {
            restoreSharedPrefs(snapshotPrefsDir, targetPrefsDir)
            // 清空现有 MMKV（含 _mmkv_migrated_v1 标记），重启后自动从恢复的 settings.xml 重迁
            clearDir(targetMmkvDir)
            return RestoreResult.Snapshot
        }

        val legacy = File(backupDir, LEGACY_SETTINGS_FILE)
        if (!legacy.exists()) return RestoreResult.Nothing
        targetPrefsDir.mkdirs()
        deleteBackupXmlFiles(targetPrefsDir)
        legacy.copyTo(File(targetPrefsDir, LEGACY_SETTINGS_FILE), overwrite = true)
        legacy.delete()
        clearDir(targetMmkvDir)
        return RestoreResult.Legacy
    }

    private fun restoreSharedPrefs(srcDir: File, dstDir: File) {
        dstDir.mkdirs()
        deleteBackupXmlFiles(dstDir)
        srcDir.copyRecursively(dstDir, overwrite = true)
        deleteBackupXmlFiles(dstDir)
    }

    /** 清理 *.xml.bak，防止 Android SharedPreferencesImpl 启动时误用旧备份回滚覆盖 settings.xml */
    private fun deleteBackupXmlFiles(prefsDir: File) {
        prefsDir.listFiles()?.forEach { file ->
            if (file.isFile && file.name.endsWith(".xml.bak")) {
                check(file.delete())
            }
        }
    }

    private fun clearDir(dir: File) {
        if (dir.exists()) {
            check(dir.deleteRecursively())
        }
    }
}
