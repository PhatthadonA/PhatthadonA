package gallerybridge.app

import android.app.Application
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Intent
import gallerybridge.core.BridgeClient
import gallerybridge.core.GalleryTools
import gallerybridge.core.McpServer
import gallerybridge.core.Plan
import gallerybridge.core.PlanRunner
import gallerybridge.core.PlanStatus
import gallerybridge.core.PlanStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import java.io.File

class BridgeApp : Application() {
    lateinit var settings: Settings private set
    lateinit var gallery: MediaStoreGallery private set
    lateinit var server: McpServer private set
    private lateinit var store: PlanStore
    private lateinit var runner: PlanRunner

    /** Outlives the screen, so turning the phone does not interrupt a plan. */
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    val connection = MutableStateFlow<BridgeClient.State>(BridgeClient.State.Stopped(null))

    private val _plans = MutableStateFlow<List<Plan>>(emptyList())
    val plans = _plans.asStateFlow()

    /** The plan being applied or undone right now. Only one runs at a time. */
    private val _running = MutableStateFlow<String?>(null)
    val running = _running.asStateFlow()

    override fun onCreate() {
        super.onCreate()
        settings = Settings(this)
        gallery = MediaStoreGallery(this)
        store = PlanStore(File(filesDir, "plans.json"))
        runner = PlanRunner(store, gallery)
        server = McpServer(GalleryTools(gallery, store, { settings.privacy.value }).all, BuildConfig.VERSION_NAME)
        _plans.value = store.list()
        store.onChange = ::plansChanged

        val manager = getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(
            NotificationChannel(CHANNEL_CONNECTION, "สถานะการเชื่อมต่อ", NotificationManager.IMPORTANCE_LOW),
        )
        manager.createNotificationChannel(
            NotificationChannel(CHANNEL_PLANS, "แผนที่รออนุมัติ", NotificationManager.IMPORTANCE_HIGH),
        )
    }

    fun apply(planId: String) = run(planId) { runner.apply(planId) }

    fun undo(planId: String) = run(planId) { runner.undo(planId) }

    fun reject(plan: Plan) = store.update(plan.copy(status = PlanStatus.REJECTED))

    private fun run(planId: String, work: () -> Unit) {
        if (!_running.compareAndSet(null, planId)) return
        scope.launch {
            try {
                work()
            } finally {
                gallery.refresh()
                _running.value = null
            }
        }
    }

    @Synchronized
    private fun plansChanged() {
        val known = _plans.value.mapTo(HashSet()) { it.id }
        val now = store.list()
        _plans.value = now
        now.filter { it.status == PlanStatus.PENDING && it.id !in known }.forEach(::notifyPlan)
    }

    private fun notifyPlan(plan: Plan) {
        // Without the notification permission this does nothing; the plan still shows in the app.
        getSystemService(NotificationManager::class.java).notify(
            plan.id, NOTIFICATION_PLAN,
            Notification.Builder(this, CHANNEL_PLANS)
                .setSmallIcon(R.drawable.ic_notification)
                .setContentTitle("Claude เสนอแผน: ${plan.title}")
                .setContentText("ย้าย ${plan.moves.size} รูป แตะเพื่อตรวจและอนุมัติ")
                .setContentIntent(openApp(plansTab = true))
                .setAutoCancel(true)
                .build(),
        )
    }

    fun openApp(plansTab: Boolean): PendingIntent = PendingIntent.getActivity(
        this,
        if (plansTab) 1 else 0,
        Intent(this, MainActivity::class.java).putExtra(MainActivity.EXTRA_PLANS, plansTab),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
    )

    companion object {
        const val CHANNEL_CONNECTION = "connection"
        private const val CHANNEL_PLANS = "plans"
        private const val NOTIFICATION_PLAN = 2
    }
}
