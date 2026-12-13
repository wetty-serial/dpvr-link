package dev.dpvr.g5

import android.app.Application
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.ProcessLifecycleOwner
import dev.dpvr.g5.core.LocationLog
import dev.dpvr.g5.core.SettingsRepository
import dev.dpvr.g5.service.G5ConnectionService
import dev.dpvr.g5.wifi.MediaExport
import dev.dpvr.g5.wifi.MediaLibrary
import io.github.wettyserial.g5.G5
import io.github.wettyserial.g5.G5Client
import io.github.wettyserial.g5.G5Log
import io.github.wettyserial.g5.wifi.G5WifiClient
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

/** アプリ全体で使う SDK の入口（[DpvrApp.onCreate] で作る）。 */
lateinit var g5: G5Client
    private set

/** SDK とアプリの配線。SDK はアプリの常駐サービス・保存先・前面状態を知らないので、ここで渡す。 */
class DpvrApp : Application() {
    private val appScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    override fun onCreate() {
        super.onCreate()
        G5Log.tag = "G5App"
        LocationLog.init(this)
        g5 = G5.get(this)
        appScope.launch { SettingsRepository.get(this@DpvrApp).migrateAdvancedOnce() }
        g5.pairing.onPaired = { why -> G5ConnectionService.start(this, why) }
        G5WifiClient.downloadDir = { MediaLibrary.dir(it) }
        G5WifiClient.onDownloaded = { MediaExport.copyAsync(this, it) }
        MediaExport.uprightLibraryAsync(this)
        ProcessLifecycleOwner.get().lifecycle.addObserver(object : DefaultLifecycleObserver {
            override fun onStart(owner: LifecycleOwner) = g5.setAppForeground(true)
            override fun onStop(owner: LifecycleOwner) = g5.setAppForeground(false)
        })
    }
}
