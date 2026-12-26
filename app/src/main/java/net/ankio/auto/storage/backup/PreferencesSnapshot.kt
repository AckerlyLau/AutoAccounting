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
    internal fun stage(backupDir: File, dataDir: File, workspace: File): Replacement {
        val prefs = backupDir.resolve(SNAPSHOT_PREFS_PATH)
        val kv = backupDir.resolve(SNAPSHOT_MMKV_PATH)
        val legacy = backupDir.resolve(LEGACY_SETTINGS_FILE)
        require(!prefs.exists() || prefs.isDirectory)
        require(!kv.exists() || kv.isDirectory)
        require(!legacy.exists() || legacy.isFile)
        val result = when {
            prefs.isDirectory || kv.isDirectory -> RestoreResult.Snapshot
            legacy.isFile -> RestoreResult.Legacy
            else -> RestoreResult.Nothing
        }
        val moves = mutableListOf<Pair<File, File>>()
        fun target(path: String): File {
            val live = dataDir.resolve(path)
            val parent = requireNotNull(live.parentFile)
            check((parent.isDirectory || parent.mkdirs()) && parent.canWrite())
            check(!live.exists() || live.isDirectory && live.canRead() && live.canWrite())
            check(!java.nio.file.Files.isSymbolicLink(live.toPath()))
            val candidate = workspace.resolve("new-${live.name}")
            moves += live to candidate
            return candidate
        }
        if (prefs.isDirectory || result == RestoreResult.Legacy) {
            val candidate = target("shared_prefs")
            val current = dataDir.resolve("shared_prefs")
            if (current.exists()) current.copyRecursively(candidate) else check(candidate.mkdir())
            if (result == RestoreResult.Legacy) legacy.copyTo(candidate.resolve(legacy.name), true)
            else prefs.copyRecursively(candidate, overwrite = true)
            deleteBackupXmlFiles(candidate)
        }
        if (result != RestoreResult.Nothing) {
            val candidate = target("files/mmkv")
            if (kv.isDirectory) kv.copyRecursively(candidate)
        }
        return Replacement(result, moves)
    }

    internal class Replacement(
        val result: RestoreResult,
        private val moves: List<Pair<File, File>>,
    ) {
        private val installed = mutableListOf<Pair<File, File>>()

        fun install() {
            try {
                for ((live, next) in moves) {
                    val old = next.resolveSibling("old-${live.name}")
                    if (live.exists()) check(live.renameTo(old))
                    installed += live to old
                    if (next.exists()) check(next.renameTo(live))
                }
            } catch (e: Throwable) {
                rollback()
                throw e
            }
        }

        fun rollback() {
            for ((live, old) in installed.asReversed()) {
                if (live.exists()) check(live.deleteRecursively())
                if (old.exists()) check(old.renameTo(live))
            }
            installed.clear()
        }
    }

    fun restore(backupDir: File, dataDir: File): RestoreResult {
        val workspace = java.nio.file.Files.createTempDirectory(dataDir.toPath(), "prefs-").toFile()
        try {
            val replacement = stage(backupDir, dataDir, workspace)
            replacement.install()
            if (replacement.result == RestoreResult.Legacy) backupDir.resolve(LEGACY_SETTINGS_FILE).delete()
            return replacement.result
        } finally {
            workspace.deleteRecursively()
        }
    }

    private fun deleteBackupXmlFiles(prefsDir: File) {
        prefsDir.listFiles()?.forEach { file ->
            if (file.isFile && file.name.endsWith(".xml.bak")) {
                check(file.delete())
            }
        }
    }

}
