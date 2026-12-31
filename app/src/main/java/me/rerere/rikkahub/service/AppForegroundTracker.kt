package me.rerere.rikkahub.service

import android.app.Activity
import android.app.Application
import android.os.Bundle
import android.util.Log
import java.util.Collections
import java.util.IdentityHashMap
import java.util.concurrent.CopyOnWriteArraySet

/** Playback must stop being eligible at pause, without the process lifecycle grace period. */
internal object AppForegroundTracker : Application.ActivityLifecycleCallbacks {
    private const val TAG = "AppForegroundTracker"
    private val resumed = Collections.synchronizedSet(Collections.newSetFromMap(IdentityHashMap<Activity, Boolean>()))
    private val listeners = CopyOnWriteArraySet<() -> Unit>()

    @Volatile
    private var lastResumed = false

    fun install(app: Application) = app.registerActivityLifecycleCallbacks(this)

    fun isResumed(): Boolean = resumed.isNotEmpty()

    fun addListener(listener: () -> Unit) {
        listeners.add(listener)
    }

    fun removeListener(listener: () -> Unit) {
        listeners.remove(listener)
    }

    override fun onActivityResumed(activity: Activity) {
        resumed.add(activity)
        notifyIfChanged()
    }

    override fun onActivityPaused(activity: Activity) {
        resumed.remove(activity)
        notifyIfChanged()
    }

    override fun onActivityDestroyed(activity: Activity) {
        resumed.remove(activity)
        notifyIfChanged()
    }

    private fun notifyIfChanged() {
        val now = isResumed()
        if (now == lastResumed) return
        lastResumed = now
        for (listener in listeners) {
            try {
                listener()
            } catch (t: Throwable) {
                Log.w(TAG, "foreground listener failed", t)
            }
        }
    }

    override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) = Unit
    override fun onActivityStarted(activity: Activity) = Unit
    override fun onActivityStopped(activity: Activity) = Unit
    override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) = Unit
}
