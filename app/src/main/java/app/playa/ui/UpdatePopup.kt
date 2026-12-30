package app.playa.ui

import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.media3.common.util.UnstableApi

/** A newer Playa is out: its page in the browser, tomorrow, or not this one. */
@UnstableApi
@Composable
fun UpdatePopup() {
    val a = LocalActions.current
    val u = a.app.updates
    val v by u.offer.collectAsStateWithLifecycle()
    // Not over the welcome tour.
    val seen by a.app.settings.introSeen.collectAsStateWithLifecycle()
    val version = v?.takeIf { seen } ?: return
    Popup({ u.later() }) {
        Text("PLAYA $version IS OUT", style = Type.kicker)
        Text("You have ${app.playa.BuildConfig.VERSION_NAME}. Install it over this one; your music and settings stay.", style = Type.body)
        PopupButtons {
            LinkText("Skip", color = P.graphite) { u.skip() }
            LinkText("Later", color = P.graphite) { u.later() }
            LinkText("Update") { u.later(); a.openUpdate() }
        }
    }
}
