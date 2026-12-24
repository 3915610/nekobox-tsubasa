package io.nekohasekai.sagernet.bg

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.VpnService
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.Process
import android.util.Log
import androidx.core.app.NotificationCompat
import com.tsubasa.android.engine.Engine
import com.tsubasa.android.engine.Events
import com.tsubasa.android.engine.Protector
import io.nekohasekai.sagernet.R
import io.nekohasekai.sagernet.fmt.tsubasa.TsubasaBean
import io.nekohasekai.sagernet.fmt.tsubasa.engineConfigJson
import io.nekohasekai.sagernet.fmt.tsubasa.extraServers
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * tsubasa engine host in its own ":tsubasa" process.
 *
 * The tsubasa gomobile AAR and sing-box libcore are two separate Go
 * runtimes; in one process their cgo callbacks collide
 * ("fatal error: unknown caller pc" in runtime.cgocallback), killing the
 * :bg process, which Android then restarts -- the connect/disconnect flap
 * seen on real devices. This process loads only the tsubasa runtime and
 * kills itself on stop so no stale runtime survives into the next session.
 * It must never touch Logs/Libcore/DataStore (that would load libcore).
 * State/log/error go back to :bg via package-scoped broadcasts.
 */
class TsubasaVpnService : VpnService() {

    companion object {
        const val ACTION_START = "io.nekohasekai.sagernet.TSUBASA_START"
        const val ACTION_STOP = "io.nekohasekai.sagernet.TSUBASA_STOP"
        const val ACTION_EVENT = "io.nekohasekai.sagernet.TSUBASA_EVENT"
        const val EXTRA_KIND = "kind" // state | log | error | stopped
        const val EXTRA_VALUE = "value"
        private const val CHANNEL_ID = "service-tsubasa"
        private const val NOTIFICATION_ID = 31029
    }

    private val lock = Any()
    private val generation = AtomicInteger(0)
    @Volatile private var worker: Thread? = null
    @Volatile private var intentionalStop = false
    private val mainHandler = Handler(Looper.getMainLooper())

    override fun onCreate() {
        super.onCreate()
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL_ID, getString(R.string.app_name), NotificationManager.IMPORTANCE_LOW)
        )
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_START -> {
                startForeground(NOTIFICATION_ID, buildNotification("Tsubasa connecting"))
                startEngine(intent)
            }
            ACTION_STOP -> stopEngine(intentional = true)
            else -> stopEngine(intentional = true)
        }
        return START_NOT_STICKY
    }

    override fun onRevoke() {
        Log.w("TsubasaVpnService", "onRevoke")
        broadcast("error", "VPN revoked")
        stopEngine(intentional = false)
        super.onRevoke()
    }

    private fun startEngine(intent: Intent) {
        val bean = TsubasaBean().apply {
            name = intent.getStringExtra("name") ?: ""
            serverAddress = intent.getStringExtra("serverAddress") ?: ""
            serverPort = intent.getIntExtra("serverPort", 15300)
            password = intent.getStringExtra("password") ?: ""
            fec = intent.getBooleanExtra("fec", true)
            obfs = intent.getBooleanExtra("obfs", true)
            paths = intent.getIntExtra("paths", 4)
            extra = intent.getStringExtra("extra") ?: ""
            initializeDefaultValues()
        }
        val proxyApps = intent.getBooleanExtra("proxyApps", false)
        val bypass = intent.getBooleanExtra("bypass", false)
        val individual = intent.getStringExtra("individual") ?: ""
        synchronized(lock) {
            stopLocked()
            intentionalStop = false
            val gen = generation.incrementAndGet()
            val protectFailed = AtomicBoolean(false)
            val t = Thread({
                var failure: String? = null
                try {
                    val endpoints = resolve(bean)
                    val fd = establishTsubasaVpn(proxyApps, bypass, individual)
                    val protector = object : Protector {
                        override fun protect(fd: Long): Boolean {
                            val ok = this@TsubasaVpnService.protect(fd.toInt())
                            if (!ok && protectFailed.compareAndSet(false, true)) {
                                broadcast("log", "[tsubasa] protect(fd=$fd) returned false")
                            }
                            return ok
                        }
                    }
                    val events = object : Events {
                        override fun onLog(line: String) {
                            Log.i("TsubasaVpnService", line)
                            if (line.contains("error", true) || line.contains("fail", true) ||
                                line.contains("timeout", true) || line.contains("unreachable", true)
                            ) broadcast("log", "[tsubasa] $line")
                        }

                        override fun onState(state: String) {
                            Log.i("TsubasaVpnService", "state=$state gen=$gen")
                            broadcast("state", state)
                            if (state == "connected") {
                                mainHandler.post {
                                    getSystemService(NotificationManager::class.java)
                                        .notify(NOTIFICATION_ID, buildNotification("Tsubasa connected"))
                                }
                            }
                        }
                    }
                    broadcast("log", "[tsubasa] starting engine endpoints=$endpoints")
                    Engine.start(bean.engineConfigJson(endpoints), fd.toLong(), protector, events)
                    broadcast("log", "[tsubasa] engine exited")
                } catch (t: Throwable) {
                    failure = t.message ?: t.javaClass.simpleName
                    Log.e("TsubasaVpnService", "engine failed gen=$gen", t)
                } finally {
                    val notify = synchronized(lock) {
                        if (worker === Thread.currentThread()) worker = null
                        gen == generation.get() && !intentionalStop
                    }
                    if (notify) {
                        broadcast("error", failure ?: "tsubasa engine stopped")
                        finishAndKill()
                    }
                }
            }, "tsubasa-engine-$gen")
            worker = t
            t.start()
        }
    }

    private fun stopEngine(intentional: Boolean) {
        synchronized(lock) {
            intentionalStop = intentional
            generation.incrementAndGet()
            stopLocked()
        }
        if (intentional) broadcast("stopped", "")
        finishAndKill()
    }

    private fun stopLocked() {
        val t = worker ?: return
        runCatching { Engine.stop() }
        if (t !== Thread.currentThread()) t.join(10_000)
        if (worker === t) worker = null
    }

    private fun finishAndKill() {
        mainHandler.post {
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
            // unload the Go runtime with the process; next start is clean
            mainHandler.postDelayed({ Process.killProcess(Process.myPid()) }, 300)
        }
    }

    private fun establishTsubasaVpn(proxyApps: Boolean, bypass: Boolean, individual: String): Int {
        val configureIntent = packageManager.getLaunchIntentForPackage(packageName)?.let {
            PendingIntent.getActivity(this, 0, it, PendingIntent.FLAG_IMMUTABLE)
        }
        val builder = Builder()
            .setSession(getString(R.string.app_name))
            .setMtu(1380)
            .setBlocking(false)
        if (configureIntent != null) builder.setConfigureIntent(configureIntent)
        builder.addAddress("10.9.0.2", 24)
        builder.addAddress("fd09::2", 64)
        builder.addRoute("0.0.0.0", 0)
        builder.addRoute("::", 0)
        builder.addDnsServer("1.1.1.1")
        // never pin underlying networks (official app parity)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) builder.setMetered(false)
        if (proxyApps) {
            if (!bypass) builder.addAllowedApplication(packageName)
            for (pkg in individual.split('\n').filter { it.isNotBlank() }) {
                if (pkg == packageName) continue
                try {
                    if (bypass) builder.addDisallowedApplication(pkg)
                    else builder.addAllowedApplication(pkg)
                } catch (_: PackageManager.NameNotFoundException) {
                }
            }
        }
        val conn = builder.establish() ?: throw IllegalStateException("VPN establish failed")
        return conn.detachFd()
    }

    private fun resolve(bean: TsubasaBean): List<String> {
        val hosts = mutableListOf("${bean.serverAddress}:${bean.serverPort}")
        hosts.addAll(bean.extraServers())
        val result = LinkedHashSet<String>()
        for (server in hosts) {
            val colon = server.lastIndexOf(':')
            require(colon > 0) { "bad tsubasa server: $server" }
            val host = server.substring(0, colon).trim('[', ']')
            val port = server.substring(colon + 1).toInt()
            val all = InetAddress.getAllByName(host)
            val selected = all.filterIsInstance<Inet4Address>().ifEmpty { all.toList() }
            for (address in selected) {
                val literal = address.hostAddress ?: continue
                result.add(if (address is Inet6Address) "[$literal]:$port" else "$literal:$port")
            }
        }
        require(result.isNotEmpty()) { "no tsubasa server resolved" }
        return result.toList()
    }

    private fun broadcast(kind: String, value: String) {
        sendBroadcast(Intent(ACTION_EVENT).setPackage(packageName)
            .putExtra(EXTRA_KIND, kind).putExtra(EXTRA_VALUE, value))
    }

    private fun buildNotification(text: String): Notification {
        val openIntent = packageManager.getLaunchIntentForPackage(packageName)
        val pending = openIntent?.let {
            PendingIntent.getActivity(this, 1, it, PendingIntent.FLAG_IMMUTABLE)
        }
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_service_active)
            .setContentTitle(getString(R.string.app_name))
            .setContentText(text)
            .setContentIntent(pending)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .build()
    }
}
