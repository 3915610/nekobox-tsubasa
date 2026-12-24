package io.nekohasekai.sagernet.bg.proto

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import androidx.core.content.ContextCompat
import io.nekohasekai.sagernet.bg.TsubasaVpnService
import io.nekohasekai.sagernet.database.DataStore
import io.nekohasekai.sagernet.fmt.tsubasa.TsubasaBean
import io.nekohasekai.sagernet.ktx.Logs
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/** bg-process side of the tsubasa engine. The engine itself runs in the
 *  dedicated ":tsubasa" process (TsubasaVpnService): its gomobile Go
 *  runtime collides with sing-box libcore's runtime in one process
 *  (cgocallback fatal -> :bg death -> Android restart -> UI flap).
 *  This object only starts/stops that service and relays its
 *  state/log/error broadcasts into the app log and service lifecycle. */
object TsubasaInstance {

    private val lock = Any()
    private val generation = AtomicInteger(0)

    @Volatile private var receiver: BroadcastReceiver? = null
    // captured at launch: stopRunner nulls DataStore.vpnService before
    // killProcesses(), so close() cannot rely on it to send STOP
    @Volatile private var appContext: Context? = null
    @Volatile private var receiverContext: Context? = null
    @Volatile private var stoppedLatch: CountDownLatch? = null
    @Volatile private var intentionalStop = false

    fun launch(
        bean: TsubasaBean,
        onState: (String) -> Unit = {},
        onExit: ((String) -> Unit)? = null
    ) {
        val ctx = DataStore.vpnService
            ?: throw IllegalStateException("Tsubasa requires VPN mode")
        synchronized(lock) {
            appContext = ctx.applicationContext
            unregisterLocked()
            intentionalStop = false
            val gen = generation.incrementAndGet()
            stoppedLatch = CountDownLatch(1)
            val recv = object : BroadcastReceiver() {
                override fun onReceive(context: Context, intent: Intent) {
                    if (gen != generation.get()) return
                    val value = intent.getStringExtra(TsubasaVpnService.EXTRA_VALUE) ?: ""
                    when (intent.getStringExtra(TsubasaVpnService.EXTRA_KIND)) {
                        "state" -> {
                            Logs.i("[tsubasa] state=$value")
                            android.util.Log.i("TsubasaInstance", "state=$value")
                            if (!intentionalStop) onState(value)
                        }
                        "log" -> Logs.w(value)
                        "error" -> {
                            if (!intentionalStop) onState("error: $value")
                            Logs.w("[tsubasa] engine error: $value")
                            stoppedLatch?.countDown()
                            if (!intentionalStop) onExit?.invoke(value)
                        }
                        "stopped" -> stoppedLatch?.countDown()
                    }
                }
            }
            receiver = recv
            receiverContext = ctx
            val filter = IntentFilter(TsubasaVpnService.ACTION_EVENT)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                ctx.registerReceiver(recv, filter, Context.RECEIVER_NOT_EXPORTED)
            } else {
                ctx.registerReceiver(recv, filter)
            }
            val intent = Intent(ctx, TsubasaVpnService::class.java)
                .setAction(TsubasaVpnService.ACTION_START)
                .putExtra("name", bean.name ?: "")
                .putExtra("serverAddress", bean.serverAddress ?: "")
                .putExtra("serverPort", bean.serverPort ?: 15300)
                .putExtra("password", bean.password ?: "")
                .putExtra("fec", bean.fec ?: true)
                .putExtra("obfs", bean.obfs ?: true)
                .putExtra("paths", bean.paths ?: 4)
                .putExtra("extra", bean.extra ?: "")
                .putExtra("proxyApps", DataStore.proxyApps)
                .putExtra("bypass", DataStore.bypass)
                .putExtra("individual", DataStore.individual)
            Logs.i("[tsubasa] starting engine process server=${bean.serverAddress}:${bean.serverPort}")
            ContextCompat.startForegroundService(ctx, intent)
        }
    }

    fun close() {
        val ctx = appContext ?: DataStore.vpnService
        synchronized(lock) {
            intentionalStop = true
            generation.incrementAndGet()
            if (ctx != null) {
                runCatching {
                    ctx.startService(
                        Intent(ctx, TsubasaVpnService::class.java)
                            .setAction(TsubasaVpnService.ACTION_STOP)
                    )
                }
            }
            // wait briefly for the engine process to confirm stop, but
            // never block the main thread long enough to ANR
            val latch = stoppedLatch
            if (latch != null && android.os.Looper.myLooper() != android.os.Looper.getMainLooper()) {
                latch.await(3, TimeUnit.SECONDS)
            }
            unregisterLocked()
            stoppedLatch = null
        }
    }

    private fun unregisterLocked() {
        val ctx = receiverContext
        if (ctx != null) receiver?.let { runCatching { ctx.unregisterReceiver(it) } }
        receiver = null
        receiverContext = null
    }
}
