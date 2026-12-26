/*
 * Copyright (C) 2026 ankio(ankio@ankio.net)
 * Licensed under the Apache License, Version 3.0 (the "License");
 */

package net.ankio.tap

import android.content.res.AssetManager
import net.ankio.tap.columbus.sensors.TfClassifier
import org.tensorflow.lite.Interpreter
import java.io.FileInputStream
import java.nio.channels.FileChannel

/**
 * 从 assets 加载 TapTap 同款 Columbus（v11/v12）或三星 RegiStar `.tflite`。
 *
 * - Columbus：仅 [predict]
 * - 三星：[predictArray] 仅由 [net.ankio.tap.samsung.SamsungBackTapDetectionService] 调用
 */
class TapTfClassifier(
    assetManager: AssetManager,
    private val builtinModel: TapBuiltinModel,
) : TfClassifier() {

    private var interpreter: Interpreter? = try {
        val mapped = assetManager.openFd(builtinModel.assetPath).use { fd ->
            FileInputStream(fd.fileDescriptor).use { stream ->
                stream.channel.use { channel ->
                    channel.map(FileChannel.MapMode.READ_ONLY, fd.startOffset, fd.declaredLength)
                }
            }
        }
        Interpreter(mapped, Interpreter.Options()).also {
            TapLogger.d(
                SUB,
                "model ok: ${builtinModel.id} ${builtinModel.assetPath} v11=${builtinModel.usesColumbusPredict11()}",
            )
        }
    } catch (_: LinkageError) {
        null
    } catch (e: Exception) {
        TapLogger.e(SUB, "model failed: ${builtinModel.assetPath}", e)
        null
    }

    val available get() = interpreter != null

    @Synchronized
    override fun predict(input: ArrayList<Float>, size: Int): ArrayList<ArrayList<Float>> {
        val interp = interpreter ?: return ArrayList()
        if (builtinModel.isSamsungRegi()) return ArrayList()
        return if (builtinModel.usesColumbusPredict11()) {
            predict11(interp, input, size)
        } else {
            predict12(interp, input, size)
        }
    }

    /** 三星 RegiStar：`Interpreter.run` 多数组 I/O。 */
    @Synchronized
    fun predictArray(input: Array<FloatArray>, output: Array<FloatArray>) {
        val interp = interpreter ?: return
        if (!builtinModel.isSamsungRegi()) return
        runCatching { interp.run(input, output) }
            .onFailure { TapLogger.e(SUB, "Samsung predictArray failed", it) }
    }

    /** 释放 native 资源；与 [TapBackDetector.stop] 配对。 */
    @Synchronized
    fun close() {
        val old = interpreter
        interpreter = null
        old?.close()
    }

    private companion object {
        private const val SUB = "TapBack"
    }
}
