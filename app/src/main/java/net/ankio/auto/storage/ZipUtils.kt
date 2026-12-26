package net.ankio.auto.storage

import net.ankio.auto.storage.backup.BackupKey
import net.lingala.zip4j.ZipFile
import net.lingala.zip4j.model.ZipParameters
import net.lingala.zip4j.model.enums.EncryptionMethod
import java.io.File

object ZipUtils {
    class WrongPassword : java.io.IOException("Wrong recovery code")

    /**
     * 压缩目录或文件，支持可选密码
     * @param sourceFile 目标文件或文件夹
     * @param zipFile 输出的zip文件路径
     * @param password 为空表示不加密
     * @param excludeRootDir 压缩目录时是否排除根目录本身，仅压缩目录内容
     */
    fun zipAll(
        sourceFile: File,
        zipFile: String,
        password: String? = null,
        excludeRootDir: Boolean = false,
        comment: String? = null
    ) {
        require(sourceFile.exists()) { "Archive input missing" }
        val target = File(zipFile).absoluteFile
        val temp = File.createTempFile("archive-", ".zip", target.parentFile)
        try {
            check(temp.delete())
            val params = ZipParameters().apply {
                if (!password.isNullOrEmpty()) {
                    isEncryptFiles = true
                    encryptionMethod = EncryptionMethod.AES
                }
                isIncludeRootFolder = !excludeRootDir
            }
            ZipFile(temp, password.orEmpty().toCharArray()).use { zip ->
                if (sourceFile.isFile) zip.addFile(sourceFile, params) else zip.addFolder(sourceFile, params)
                if (comment != null) zip.setComment(comment)
                check(zip.isValidZipFile)
            }
            check(temp.renameTo(target))
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (_: Exception) {
            throw java.io.IOException("Archive creation failed")
        } finally {
            temp.delete()
        }
    }

    fun unzip(
        zipFilePath: String,
        desDirectory: String,
        password: String? = null,
        callback: ((String) -> Unit)? = null
    ) {
        try {
            ZipFile(zipFilePath).use { zip ->
                check(zip.isValidZipFile && zip.fileHeaders.isNotEmpty())
                val paths = mutableSetOf<String>()
                for (header in zip.fileHeaders) {
                    val path = header.fileName.removeSuffix("/")
                    require(path.isNotBlank() && '\\' !in path && paths.add(path))
                    require(path.split('/').none { it.isEmpty() || it == "." || it == ".." })
                    require((header.externalFileAttributes?.getOrNull(3)?.toInt() ?: 0) and 0xf0 != 0xa0)
                }
                if (zip.isEncrypted) {
                    val key = password ?: if (zip.comment == BackupKey.ARCHIVE_TAG) BackupKey.current() else null
                    if (key.isNullOrEmpty()) throw WrongPassword()
                    zip.setPassword(key.toCharArray())
                }
                zip.extractAll(desDirectory)
                zip.fileHeaders.forEach { callback?.invoke(it.fileName) }
            }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: WrongPassword) {
            throw e
        } catch (e: Exception) {
            if (e is net.lingala.zip4j.exception.ZipException &&
                e.type == net.lingala.zip4j.exception.ZipException.Type.WRONG_PASSWORD) throw WrongPassword()
            throw java.io.IOException("Archive extraction failed")
        }
    }
}
