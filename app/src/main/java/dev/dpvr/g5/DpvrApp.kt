package dev.dpvr.g5

import android.app.Application
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.ProcessLifecycleOwner
import dev.dpvr.g5.service.G5ConnectionService
import dev.dpvr.g5.wifi.MediaExport
import dev.dpvr.g5.wifi.MediaLibrary
import io.github.wettyserial.g5.ble.G5Pairing
import io.github.wettyserial.g5.state.GlassRepository
import io.github.wettyserial.g5.wifi.G5WifiClient

/** SDK とアプリの配線。SDK はアプリの常駐サービス・保存先・前面状態を知らないので、ここで渡す。 */
class DpvrApp : Application() {
    override fun onCreate() {
        super.onCreate()
        G5Pairing.onPaired = { ctx, why -> G5ConnectionService.start(ctx, why) }
        G5WifiClient.downloadDir = { MediaLibrary.dir(it) }
        G5WifiClient.onDownloaded = { MediaExport.copyAsync(this, it) }
        ProcessLifecycleOwner.get().lifecycle.addObserver(object : DefaultLifecycleObserver {
            override fun onStart(owner: LifecycleOwner) = GlassRepository.setAppForeground(true)
            override fun onStop(owner: LifecycleOwner) = GlassRepository.setAppForeground(false)
        })
    }
}
