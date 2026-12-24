package io.nekohasekai.sagernet.bg.proto

import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.TrafficStats
import android.os.Process
import android.os.SystemClock
import io.nekohasekai.sagernet.aidl.SpeedDisplayData
import io.nekohasekai.sagernet.database.DataStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

import io.nekohasekai.sagernet.BuildConfig
import io.nekohasekai.sagernet.bg.BaseService
import io.nekohasekai.sagernet.bg.ServiceNotification
import io.nekohasekai.sagernet.database.ProxyEntity
import io.nekohasekai.sagernet.ktx.Logs
import io.nekohasekai.sagernet.ktx.runOnDefaultDispatcher
import kotlinx.coroutines.runBlocking
import moe.matsuri.nb4a.utils.JavaUtil

class ProxyInstance(profile: ProxyEntity, var service: BaseService.Interface? = null) :
    BoxInstance(profile) {

    var notTmp = true

    var lastSelectorGroupId = -1L
    var displayProfileName = ServiceNotification.genTitle(profile)

    // for TrafficLooper
    var looper: TrafficLooper? = null

    override fun buildConfig() {
        super.buildConfig()
        lastSelectorGroupId = super.config.selectorGroupId
        //
        if (notTmp) Logs.d(config.config)
        if (notTmp && BuildConfig.DEBUG) Logs.d(JavaUtil.gson.toJson(config.trafficMap))
    }

    // only use this in temporary instance
    fun buildConfigTmp() {
        notTmp = false
        buildConfig()
    }

    override suspend fun init() {
        super.init()
        pluginConfigs.forEach { (_, plugin) ->
            val (_, content) = plugin
            Logs.d(content)
        }
    }

    override suspend fun loadConfig() {
        super.loadConfig()
    }

    @Volatile private var engineState = "connecting"
    private var speedJob: kotlinx.coroutines.Job? = null
    private var mixed: TsubasaMixedProxy? = null

    @Synchronized
    internal fun postTsubasaNotificationSpeed(job: kotlinx.coroutines.Job, speed: SpeedDisplayData) {
        val data = service?.data ?: return
        // The same instance can reconnect while an old sample is waiting for Main.
        if (job !== speedJob || !job.isActive || engineState != "connected" ||
            data.proxy !== this || data.state != BaseService.State.Connected) {
            return
        }
        data.notification?.apply {
            if (listenPostSpeed) postNotificationSpeedUpdate(speed)
        }
    }

    fun tsubasaUrlTest(): Int {
        check(engineState == "connected") { "tsubasa: $engineState" }
        val ctx = DataStore.vpnService ?: error("tsubasa: VPN service unavailable ($engineState)")
        val cm = ctx.getSystemService(ConnectivityManager::class.java)
        val net = cm.activeNetwork ?: error("tsubasa: no active network")
        check(cm.getNetworkCapabilities(net)?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true) {
            "tsubasa: active network is not the VPN"
        }
        val url = java.net.URL(DataStore.connectionTestURL)
        require(url.protocol == "http" || url.protocol == "https") { "tsubasa: expected HTTP(S) URL" }
        // Network.openConnection pins both DNS and the socket; never retry on the underlay.
        val conn = net.openConnection(url, java.net.Proxy.NO_PROXY) as java.net.HttpURLConnection
        conn.connectTimeout = 3000
        conn.readTimeout = 3000
        conn.instanceFollowRedirects = false
        conn.useCaches = false
        conn.setRequestProperty("Connection", "close")
        val start = SystemClock.elapsedRealtime()
        val probe = java.util.concurrent.FutureTask<Int> {
            try {
                val status = conn.responseCode
                check(status in 200..299) { "tsubasa: HTTP $status" }
                check(engineState == "connected") { "tsubasa: $engineState" }
                (SystemClock.elapsedRealtime() - start).toInt()
            } finally {
                conn.disconnect()
            }
        }
        Thread(probe, "tsubasa-url-test").start()
        return try {
            probe.get((3000L - (SystemClock.elapsedRealtime() - start)).coerceAtLeast(0L),
                java.util.concurrent.TimeUnit.MILLISECONDS)
        } catch (_: java.util.concurrent.TimeoutException) {
            error("tsubasa: HTTP test timed out (3000 ms)")
        } catch (e: java.util.concurrent.ExecutionException) {
            error(e.cause?.message ?: e.toString())
        } finally {
            probe.cancel(true)
        }
    }

    @Synchronized private fun engineEvent(value: String) {
        val data = service?.data ?: return
        if (engineState == "stopped" || data.proxy !== this) return
        engineState = value
        if (value != "connected") {
            mixed?.close()
            mixed = null
            speedJob?.cancel()
            speedJob = null
            if (value == "connecting" && data.state == BaseService.State.Connected)
                data.changeState(BaseService.State.Connecting)
            return
        }
        if (mixed == null) {
            try {
                val ctx = checkNotNull(DataStore.vpnService) { "VPN service unavailable" }
                val listener = TsubasaMixedProxy(
                    ctx.getSystemService(ConnectivityManager::class.java),
                    if (DataStore.allowAccess) "0.0.0.0" else "127.0.0.1",
                    DataStore.mixedPort
                )
                mixed = listener
                listener.start()
            } catch (e: Exception) {
                Logs.w("[tsubasa] mixed unavailable: $e")
            }
        }
        if (data.state != BaseService.State.Connecting) return
        data.changeState(BaseService.State.Connected)
        val interval = DataStore.speedInterval.toLong().let { if (it <= 0L) 1000L else it }
        speedJob = CoroutineScope(Dispatchers.IO).launch {
            val uid = Process.myUid()
            var tx = TrafficStats.getUidTxBytes(uid)
            var rx = TrafficStats.getUidRxBytes(uid)
            var time = SystemClock.elapsedRealtime()
            var totalTx = 0L
            var totalRx = 0L
            while (true) {
                delay(interval)
                val nextTx = TrafficStats.getUidTxBytes(uid)
                val nextRx = TrafficStats.getUidRxBytes(uid)
                val now = SystemClock.elapsedRealtime()
                val ms = (now - time).coerceAtLeast(1L)
                val dt = if (tx >= 0) (nextTx - tx).coerceAtLeast(0L) else 0L
                val dr = if (rx >= 0) (nextRx - rx).coerceAtLeast(0L) else 0L
                totalTx += dt
                totalRx += dr
                tx = nextTx
                rx = nextRx
                time = now
                broadcastTsubasaSpeed(SpeedDisplayData(dt * 1000 / ms, dr * 1000 / ms,
                    0L, 0L, totalTx, totalRx))
            }
        }
    }


    override fun launch() {
        if (isTsubasa) {
            val bean = profile.requireBean() as io.nekohasekai.sagernet.fmt.tsubasa.TsubasaBean
            TsubasaInstance.launch(bean, ::engineEvent) { reason ->
                Logs.w("[tsubasa] engine exit, stopping service: $reason")
                service?.stopRunner(false, reason)
            }
            return
        }
        box.setAsMain()
        super.launch() // start box
        runOnDefaultDispatcher {
            looper = service?.let { TrafficLooper(it.data, this) }
            looper?.start()
        }
    }

    override fun close() {
        if (isTsubasa) synchronized(this) {
            engineState = "stopped"
            mixed?.close()
            mixed = null
            speedJob?.cancel()
            speedJob = null
        }
        super.close()
        if (isTsubasa) return
        runBlocking {
            looper?.stop()
            looper = null
        }
    }
}
