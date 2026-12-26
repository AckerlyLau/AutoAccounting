/*
 * Copyright (C) 2026 ankio(ankio@ankio.net)
 * Licensed under the Apache License, Version 3.0 (the "License");
 */

package net.ankio.tap

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import net.ankio.tap.columbus.BaseTapRT
import net.ankio.tap.samsung.SamsungBackTapDetectionService

/**
 * 双击设备背部检测：自动按机型选择 TapTap 同款 Columbus 或三星 RegiStar 模型与运行时。
 *
 * 典型用法：`start()` 后开始监听，`stop()` 卸载传感器并可再次 `start()`（每次会话重建 TFLite 解释器）。
 *
 * @param forcedBuiltinModel 若为 null，则 [TapDeviceModelResolver] 根据厂商 / codename / 屏高自动选模
 * @param sensitivity Columbus 噪声底（与 TapTap 默认 `0.05f` 同量级）；三星路径会映射为 RegiStar 峰值乘子
 */
class TapBackDetector(
    context: Context,
    private val forcedBuiltinModel: TapBuiltinModel? = null,
    private val sensitivity: Float = 0.05f,
    private val sensorLooper: Looper? = null,
    private val callbackLooper: Looper = Looper.getMainLooper(),
    private val onDoubleBackTap: () -> Unit,
) {

    private val appContext = context.applicationContext
    private val sensorManager = appContext.getSystemService(Context.SENSOR_SERVICE) as SensorManager
    private val accelerometer: Sensor? = sensorManager.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)
    private val gyroscope: Sensor? = sensorManager.getDefaultSensor(Sensor.TYPE_GYROSCOPE)

    private var ownedSensorThread: HandlerThread? = null
    private var sensorHandler: Handler? = null
    private val callbackHandler = Handler(callbackLooper)

    private var classifier: TapTfClassifier? = null
    @Volatile private var tapRuntime: BaseTapRT? = null

    private var listener: SensorEventListener? = null

    private fun listenerFor(tap: BaseTapRT) = object : SensorEventListener {
        override fun onSensorChanged(event: SensorEvent?) {
            if (event == null || tapRuntime !== tap || !started) return
            val type = event.sensor.type
            if (type != Sensor.TYPE_ACCELEROMETER &&
                (type != Sensor.TYPE_GYROSCOPE || tap is SamsungBackTapDetectionService)) return
            val v = event.values
            if (v.size < 3 || !v[0].isFinite() || !v[1].isFinite() || !v[2].isFinite()) return
            tap.updateData(type, v[0], v[1], v[2], event.timestamp, SAMPLING_INTERVAL_NS, false)
            if (tap.checkDoubleTapTiming(event.timestamp) == 2) {
                callbackHandler.post { if (tapRuntime === tap && started) onDoubleBackTap() }
            }
        }
        override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit
    }

    @Volatile private var started = false
    fun isStarted(): Boolean = started

    @Synchronized
    fun start() {
        if (started) return
        val model = forcedBuiltinModel ?: TapDeviceModelResolver.resolve(appContext)
        val samsung = model.isSamsungRegi()
        if (accelerometer == null || !samsung && gyroscope == null) return
        try {
            val looper = sensorLooper ?: HandlerThread("tap-back-sensor").also {
                ownedSensorThread = it
                it.start()
            }.looper
            val handler = Handler(looper).also { sensorHandler = it }
            val interpreter = TapTfClassifier(appContext.assets, model).also { classifier = it }
            if (!interpreter.available) return
            val runtime = if (samsung) {
                SamsungBackTapDetectionService(false, mapColumbusNoiseToSamsungMultiplier(sensitivity),
                    interpreter).also { it.reset(false) }
            } else {
                ProjectTapRt(SIZE_WINDOW_NS, interpreter, sensitivity).also(::applyHybridColumbusInit)
            }
            tapRuntime = runtime
            val active = listenerFor(runtime).also { listener = it }
            fun register(sensor: Sensor) = sensorManager.registerListener(
                active, sensor, SensorManager.SENSOR_DELAY_FASTEST, handler
            )
            started = register(accelerometer) && (samsung || register(checkNotNull(gyroscope)))
        } catch (_: Exception) {
            TapLogger.w(SUB, "Sensor registration failed")
        } finally {
            if (!started) stop()
        }
    }

    @Synchronized
    fun stop() {
        started = false
        tapRuntime = null
        listener?.let { runCatching { sensorManager.unregisterListener(it) } }
        listener = null
        // 先断开旧回调，再在同一队列里关闭旧解释器。快速重启时不能误关下一次的实例。
        val handler = sensorHandler
        val previous = classifier
        val thread = ownedSensorThread
        sensorHandler = null
        classifier = null
        ownedSensorThread = null
        val cleanup = Runnable {
            try {
                previous?.close()
            } finally {
                thread?.quit()
            }
        }
        if (handler?.post(cleanup) != true) cleanup.run()
    }

    private fun applyHybridColumbusInit(rt: ProjectTapRt) {
        rt.getLowpassKey().setPara(0.2f)
        rt.getHighpassKey().setPara(0.2f)
        rt.getPositivePeakDetector().setMinNoiseTolerate(0.05f)
        rt.getPositivePeakDetector().setWindowSize(0x40)
        rt.reset(false)
    }

    private fun mapColumbusNoiseToSamsungMultiplier(columbusNoise: Float): Float {
        val ratio = (columbusNoise / 0.05f).coerceIn(0.25f, 4f)
        return (1f / ratio).coerceIn(0.25f, 1.5f)
    }

    private companion object {
        private const val SUB = "TapBack"
        private const val SIZE_WINDOW_NS = 160_000_000L
        private const val SAMPLING_INTERVAL_NS = 2_500_000L
    }
}
