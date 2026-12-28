package app.playa.ui

import androidx.compose.ui.text.font.Font
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import app.playa.R

/** A build with your own font for everything but playlist names and typing (see README, Your own font). */
internal object Faces {
    val interfaceText = FontFamily(
        Font(R.font.interface_500, FontWeight.Normal), Font(R.font.interface_600, FontWeight.SemiBold), Font(R.font.interface_700, FontWeight.Bold),
        Font(R.font.interface_italic_500, FontWeight.Normal, FontStyle.Italic),
    )
    val names = interfaceText
}
