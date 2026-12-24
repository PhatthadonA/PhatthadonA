package gallerybridge.app

import android.content.Context
import androidx.core.content.edit
import gallerybridge.core.Pairing
import gallerybridge.core.Privacy
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** The owner's choices, kept in the app's private storage. */
class Settings(context: Context) {
    private val prefs = context.getSharedPreferences("settings", Context.MODE_PRIVATE)

    private val _relay = MutableStateFlow(prefs.getString("relay", "").orEmpty())
    val relay: StateFlow<String> = _relay.asStateFlow()

    private val _privacy = MutableStateFlow(
        Privacy(
            blockedAlbums = prefs.getStringSet("blocked", emptySet()).orEmpty().toSet(),
            allowThumbnails = prefs.getBoolean("thumbnails", false),
        ),
    )
    val privacy: StateFlow<Privacy> = _privacy.asStateFlow()

    private val _pairing = MutableStateFlow(prefs.getString("phoneKey", null)?.let(::Pairing) ?: newPairing())
    val pairing: StateFlow<Pairing> = _pairing.asStateFlow()

    fun setRelay(value: String) {
        prefs.edit { putString("relay", value) }
        _relay.value = value
    }

    fun setPrivacy(value: Privacy) {
        prefs.edit {
            putStringSet("blocked", value.blockedAlbums)
            putBoolean("thumbnails", value.allowThumbnails)
        }
        _privacy.value = value
    }

    /** Makes the key Claude has now useless. */
    fun resetPairing() {
        _pairing.value = newPairing()
    }

    private fun newPairing() = Pairing.create().also { prefs.edit { putString("phoneKey", it.phoneKey) } }
}
