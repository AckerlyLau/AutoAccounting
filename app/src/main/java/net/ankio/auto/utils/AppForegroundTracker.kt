package net.ankio.auto.utils

import android.app.Activity
import android.app.Application
import android.os.Bundle
import java.util.concurrent.atomic.AtomicInteger

/** 仅统计可见的 Activity。前台服务、悬浮窗的生命周期都不授予后台拉起能力。 */
object AppForegroundTracker : Application.ActivityLifecycleCallbacks {
    private val startedActivityCount = AtomicInteger()

    private val errorActivities = AtomicInteger()

    fun showingError() = errorActivities.get() > 0

    fun isForeground(): Boolean = startedActivityCount.get() > 0

    override fun onActivityStarted(activity: Activity) {
        if (activity is net.ankio.auto.ui.activity.ErrorActivity) errorActivities.incrementAndGet()
        startedActivityCount.incrementAndGet()
    }

    override fun onActivityStopped(activity: Activity) {
        if (activity is net.ankio.auto.ui.activity.ErrorActivity) errorActivities.updateAndGet { (it - 1).coerceAtLeast(0) }
        startedActivityCount.updateAndGet { (it - 1).coerceAtLeast(0) }
    }

    override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) = Unit
    override fun onActivityResumed(activity: Activity) = Unit
    override fun onActivityPaused(activity: Activity) = Unit
    override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) = Unit
    override fun onActivityDestroyed(activity: Activity) = Unit
}
