package app.playa.ui

import androidx.compose.foundation.layout.Row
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
        Text("You have ${app.playa.BuildConfig.VERSION_NAME}. Download it from GitHub and open it to install; everything stays as it is.", style = Type.body)
        Row {
            LinkText("Update") { u.later(); a.openUpdate() }
            LinkText("Later", color = P.graphite) { u.later() }
            LinkText("Skip", color = P.graphite) { u.skip() }
        }
    }
}
