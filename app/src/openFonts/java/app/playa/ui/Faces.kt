package app.playa.ui

import androidx.compose.ui.text.ExperimentalTextApi
import androidx.compose.ui.text.font.Font
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontVariation
import androidx.compose.ui.text.font.FontWeight
import app.playa.R

/** The fonts Playa ships with: Source Serif for the interface, Courier Prime for the names of things. */
internal object Faces {
    @OptIn(ExperimentalTextApi::class)
    private fun serif(w: Int, italic: Boolean = false) = Font(
        if (italic) R.font.source_serif_italic else R.font.source_serif, weight = FontWeight(w),
        style = if (italic) FontStyle.Italic else FontStyle.Normal,
        variationSettings = FontVariation.Settings(FontVariation.weight(w)),
    )
    val interfaceText = FontFamily(serif(400), serif(600), serif(700), serif(400, true))
    val names = Mono
}
