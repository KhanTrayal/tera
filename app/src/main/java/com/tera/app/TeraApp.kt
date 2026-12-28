package com.tera.app

import android.app.Application
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.ProcessLifecycleOwner
import com.tera.app.data.ChatRepository
import dagger.Lazy
import dagger.hilt.android.HiltAndroidApp
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import javax.inject.Inject

/**
 * Defers heavy singleton initialization (Room DB, AndroidKeyStore, OkHttp, BLE, NSD) off the Main Thread
 * via dagger.Lazy so cold start renders the first Compose frame immediately even on low-end ARMv8 devices.
 */
@HiltAndroidApp
class TeraApp : Application(), DefaultLifecycleObserver {

    @Inject lateinit var chatRepositoryLazy: Lazy<ChatRepository>

    private val appScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    override fun onCreate() {
        super<Application>.onCreate()
        ProcessLifecycleOwner.get().lifecycle.addObserver(this)
    }

    override fun onStart(owner: LifecycleOwner) {
        appScope.launch {
            chatRepositoryLazy.get().onAppForegroundChanged(inForeground = true)
        }
    }

    override fun onStop(owner: LifecycleOwner) {
        appScope.launch {
            chatRepositoryLazy.get().onAppForegroundChanged(inForeground = false)
        }
    }
}
