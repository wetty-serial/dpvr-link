package dev.dpvr.g5.wifi

import android.annotation.SuppressLint
import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.wifi.WifiNetworkSpecifier
import android.os.Handler
import android.os.Looper
import dev.dpvr.g5.R
import dev.dpvr.g5.ble.G5BleTransport
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.atomic.AtomicBoolean

/**
 * T 系の AP モード。BLE 0x25 で受けた SSID へ `WifiNetworkSpecifier` でつなぐ。
 * HTTP は必ず [connection]（接続した Network の socketFactory 経由）で開き、
 * bindProcessToNetwork は使わない（プロセス全体の通信経路を変えない）。
 * Wi-Fi が使えない端末では onFailed で終わる。実機未検証（T 系の実機が無い）。
 */
class G5ApConnector(private val context: Context) : AutoCloseable {
    private val cm = context.getSystemService(ConnectivityManager::class.java)
    private val h = Handler(Looper.getMainLooper())

    @Volatile
    private var network: Network? = null
    private var callback: ConnectivityManager.NetworkCallback? = null
    /** 成功・失敗の通知はどちらか 1 回だけ（ConnectivityThread と Main の二重コールバック対策）。 */
    private val notified = AtomicBoolean(false)

    private val timeout = Runnable {
        log("ap timeout")
        failOnce(context.getString(R.string.wifi_error_ap))
        close()
    }

    private var onFailed: ((String) -> Unit)? = null
    /** 接続後にネットワークが失われたとき（呼び出し側は connected=false へ落とす）。 */
    var onLost: (() -> Unit)? = null

    @SuppressLint("MissingPermission") // 呼び出し側（G5WifiClient）が権限を確認してから connect する
    fun connect(ssid: String, passphrase: String, onAvailable: () -> Unit, onFailed: (String) -> Unit) {
        this.onFailed = onFailed
        val specifier = WifiNetworkSpecifier.Builder().setSsid(ssid).setWpa2Passphrase(passphrase).build()
        val request = NetworkRequest.Builder()
            .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
            // インターネットに出られない AP でも選ばせる（既定の INTERNET 要求を外す）
            .removeCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .setNetworkSpecifier(specifier)
            .build()
        val cb = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(n: Network) {
                h.removeCallbacks(timeout)
                network = n
                log("ap available")
                if (notified.compareAndSet(false, true)) onAvailable()
            }

            override fun onUnavailable() {
                h.removeCallbacks(timeout)
                log("ap unavailable")
                failOnce(context.getString(R.string.wifi_error_ap))
                close()
            }

            override fun onLost(n: Network) {
                if (network == n) {
                    network = null
                    log("ap lost")
                    onLost?.invoke()
                }
            }
        }
        callback = cb
        h.postDelayed(timeout, 30_000)
        try {
            cm.requestNetwork(request, cb)
        } catch (e: Exception) {
            log("ap request ERR ${e.javaClass.simpleName}: ${e.message}")
            h.removeCallbacks(timeout)
            failOnce(context.getString(R.string.wifi_error_ap))
            close()
        }
    }

    /** 失敗を 1 回だけ通知する。 */
    private fun failOnce(reason: String) {
        if (notified.compareAndSet(false, true)) onFailed?.invoke(reason)
    }

    /** この Network だけで HTTP を開く。未接続なら IOException（モバイル回線へ漏らさない）。 */
    fun connection(url: String): HttpURLConnection {
        val n = network ?: throw IOException("AP 未接続")
        return n.openConnection(URL(url)) as HttpURLConnection
    }

    override fun close() {
        h.removeCallbacks(timeout)
        callback?.let { runCatching { cm.unregisterNetworkCallback(it) } }
        callback = null
        network = null
    }

    private fun log(s: String) = G5BleTransport.log("WIFI $s")
}
