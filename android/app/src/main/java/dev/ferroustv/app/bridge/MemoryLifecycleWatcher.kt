package dev.ferroustv.app.bridge

import android.app.Application
import android.content.ComponentCallbacks2
import android.content.res.Configuration
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.ProcessLifecycleOwner

/**
 * Watches process foreground/background transitions via [ProcessLifecycleOwner]
 * and system memory pressure via [ComponentCallbacks2.onTrimMemory].
 */
class MemoryLifecycleWatcher(
    private val onAppBackgrounded: () -> Unit,
    private val onAppForegrounded: () -> Unit,
    private val onMemoryTrim: (level: Int) -> Unit
) : DefaultLifecycleObserver, ComponentCallbacks2 {

    @Volatile
    private var started = false

    fun start(application: Application) {
        if (started) return
        ProcessLifecycleOwner.get().lifecycle.addObserver(this)
        application.registerComponentCallbacks(this)
        started = true
    }

    fun stop(application: Application) {
        if (!started) return
        ProcessLifecycleOwner.get().lifecycle.removeObserver(this)
        application.unregisterComponentCallbacks(this)
        started = false
    }

    override fun onStart(owner: LifecycleOwner) {
        onAppForegrounded()
    }

    override fun onStop(owner: LifecycleOwner) {
        onAppBackgrounded()
    }

    override fun onTrimMemory(level: Int) {
        when (level) {
            ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN,
            ComponentCallbacks2.TRIM_MEMORY_BACKGROUND,
            ComponentCallbacks2.TRIM_MEMORY_MODERATE,
            ComponentCallbacks2.TRIM_MEMORY_COMPLETE,
            ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW,
            ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL -> {
                onMemoryTrim(level)
            }
        }
    }

    override fun onConfigurationChanged(newConfig: Configuration) = Unit

    @Deprecated("Deprecated in Java")
    override fun onLowMemory() {
        onMemoryTrim(ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL)
    }
}
