package gallerybridge.app

import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.drawable.Icon
import android.os.Build
import android.os.IBinder
import gallerybridge.core.BridgeClient
import gallerybridge.core.BridgeClient.State
import gallerybridge.core.RelayUrl

/** Keeps the connection to the relay open while the owner has it switched on. */
class BridgeService : Service() {
    private val app get() = application as BridgeApp
    private var client: BridgeClient? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val relay = RelayUrl.parse(app.settings.relay.value)
        if (intent?.action == ACTION_STOP || relay == null) {
            stopSelf()
            return START_NOT_STICKY
        }
        val notification = notification(State.Connecting)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(NOTIFICATION, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        } else {
            startForeground(NOTIFICATION, notification)
        }
        if (client == null) {
            client = BridgeClient(relay, app.settings.pairing.value, app.server, ::stateChanged).also { it.start() }
        }
        // Not restarted by Android after a kill: the connection is only ever on because the owner turned it on.
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        client?.stop()
        client = null
        super.onDestroy()
    }

    private fun stateChanged(state: State) {
        app.connection.value = state
        if (state is State.Stopped) {
            stopSelf()
        } else {
            getSystemService(NotificationManager::class.java).notify(NOTIFICATION, notification(state))
        }
    }

    private fun notification(state: State): Notification {
        val stop = PendingIntent.getService(
            this, 0, Intent(this, BridgeService::class.java).setAction(ACTION_STOP), PendingIntent.FLAG_IMMUTABLE,
        )
        return Notification.Builder(this, BridgeApp.CHANNEL_CONNECTION)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(if (state == State.Connected) "Claude เข้าถึงแกลเลอรีได้" else "กำลังเชื่อมต่อ…")
            .setContentIntent(app.openApp(plansTab = false))
            .addAction(Notification.Action.Builder(null as Icon?, "ปิดการเชื่อมต่อ", stop).build())
            .setOngoing(true)
            .build()
    }

    companion object {
        private const val ACTION_STOP = "stop"
        private const val NOTIFICATION = 1

        fun start(context: Context) {
            context.startForegroundService(Intent(context, BridgeService::class.java))
        }

        fun stop(context: Context) {
            context.stopService(Intent(context, BridgeService::class.java))
        }
    }
}
