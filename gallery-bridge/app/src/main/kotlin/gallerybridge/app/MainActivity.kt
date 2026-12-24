package gallerybridge.app

import android.Manifest.permission.POST_NOTIFICATIONS
import android.Manifest.permission.READ_EXTERNAL_STORAGE
import android.Manifest.permission.READ_MEDIA_IMAGES
import android.Manifest.permission.READ_MEDIA_VIDEO
import android.Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED
import android.content.Intent
import android.content.pm.PackageManager.PERMISSION_GRANTED
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.MediaStore
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.IntentSenderRequest
import androidx.activity.result.contract.ActivityResultContracts.RequestMultiplePermissions
import androidx.activity.result.contract.ActivityResultContracts.StartIntentSenderForResult
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.lifecycleScope
import gallerybridge.core.Plan
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

enum class Access { NONE, PARTIAL, FULL }

class MainActivity : ComponentActivity() {
    private val app get() = application as BridgeApp
    private var access by mutableStateOf(Access.NONE)
    private var page by mutableStateOf(Page.CONNECT)

    /** The plan waiting for Android's own "allow changes?" dialog. */
    private var asking: Asking? = null

    private data class Asking(val planId: String, val undo: Boolean)

    private val permissions = registerForActivityResult(RequestMultiplePermissions()) { checkAccess() }

    private val writeAccess = registerForActivityResult(StartIntentSenderForResult()) { result ->
        val request = asking ?: return@registerForActivityResult
        asking = null
        if (result.resultCode == RESULT_OK) run(request)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        savedInstanceState?.getString(ASKING_ID)?.let { asking = Asking(it, savedInstanceState.getBoolean(ASKING_UNDO)) }
        if (savedInstanceState == null) openPageFrom(intent)
        setContent {
            MainScreen(
                app = app,
                access = access,
                page = page,
                onPage = { page = it },
                onGrantAccess = ::requestAccess,
                onApply = { requestWrite(it, undo = false) },
                onUndo = { requestWrite(it, undo = true) },
            )
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        openPageFrom(intent)
    }

    override fun onResume() {
        super.onResume()
        checkAccess() // It can change in the system settings while we are in the background.
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        asking?.let {
            outState.putString(ASKING_ID, it.planId)
            outState.putBoolean(ASKING_UNDO, it.undo)
        }
    }

    private fun openPageFrom(intent: Intent) {
        if (intent.getBooleanExtra(EXTRA_PLANS, false)) page = Page.PLANS
    }

    private fun granted(permission: String) = checkSelfPermission(permission) == PERMISSION_GRANTED

    private fun checkAccess() {
        val now = when {
            Build.VERSION.SDK_INT < 33 -> if (granted(READ_EXTERNAL_STORAGE)) Access.FULL else Access.NONE
            granted(READ_MEDIA_IMAGES) && granted(READ_MEDIA_VIDEO) -> Access.FULL
            granted(READ_MEDIA_IMAGES) || granted(READ_MEDIA_VIDEO) -> Access.PARTIAL
            Build.VERSION.SDK_INT >= 34 && granted(READ_MEDIA_VISUAL_USER_SELECTED) -> Access.PARTIAL
            else -> Access.NONE
        }
        app.gallery.refresh()
        access = now
    }

    private fun requestAccess() {
        permissions.launch(
            when {
                Build.VERSION.SDK_INT >= 34 ->
                    arrayOf(READ_MEDIA_IMAGES, READ_MEDIA_VIDEO, READ_MEDIA_VISUAL_USER_SELECTED, POST_NOTIFICATIONS)
                Build.VERSION.SDK_INT >= 33 -> arrayOf(READ_MEDIA_IMAGES, READ_MEDIA_VIDEO, POST_NOTIFICATIONS)
                else -> arrayOf(READ_EXTERNAL_STORAGE)
            },
        )
    }

    /** Android shows its own confirmation, listing the photos, before any app may change them. */
    private fun requestWrite(plan: Plan, undo: Boolean) {
        if (asking != null || app.running.value != null) return
        val request = Asking(plan.id, undo)
        asking = request
        lifecycleScope.launch {
            val uris: List<Uri> = withContext(Dispatchers.IO) { plan.moves.mapNotNull { app.gallery.uri(it.photoId) } }
            if (uris.isEmpty()) {
                // Every photo is gone; running the plan records that.
                asking = null
                run(request)
            } else {
                val dialog = MediaStore.createWriteRequest(contentResolver, uris)
                writeAccess.launch(IntentSenderRequest.Builder(dialog.intentSender).build())
            }
        }
    }

    private fun run(request: Asking) = if (request.undo) app.undo(request.planId) else app.apply(request.planId)

    companion object {
        const val EXTRA_PLANS = "plans"
        private const val ASKING_ID = "askingId"
        private const val ASKING_UNDO = "askingUndo"
    }
}
