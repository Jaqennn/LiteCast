package io.github.litecast.tv

import androidx.compose.ui.graphics.Color
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.PathParser
import androidx.compose.ui.res.vectorResource
import androidx.compose.ui.unit.dp
import io.github.jqssun.airplay.R

/** Scheme 2's 24-unit toolbar, guide and source symbols, rendered as native Compose vectors. */
internal object TvSymbols {
    private fun symbol(name: String, outline: String, fill: String = ""): ImageVector {
        val ink = SolidColor(Color.Black)
        val vector = ImageVector.Builder(name, 24.dp, 24.dp, 24f, 24f)
        vector.addPath(PathParser().parsePathString(outline).toNodes(), stroke = ink,
            strokeLineWidth = 2f, strokeLineCap = StrokeCap.Round, strokeLineJoin = StrokeJoin.Round)
        if (fill.isNotEmpty()) vector.addPath(PathParser().parsePathString(fill).toNodes(), fill = ink)
        return vector.build()
    }

    val Cast: ImageVector @Composable get() = ImageVector.vectorResource(R.drawable.lc_cast_mark)
    val Edit = symbol("Edit", "m4 16-.7 4.7L8 20 20 8a2 2 0 0 0 0-2.8L18.8 4a2 2 0 0 0-2.8 0ZM14.5 5.5l4 4")
    val Feedback = symbol("Feedback", "M5 3.7h14a2 2 0 0 1 2 2v10.5a2 2 0 0 1-2 2h-8L5 21v-2.8h-.2a2 2 0 0 1-1.8-2V5.7a2 2 0 0 1 2-2ZM8 9h8m-8 4h5")
    val Settings = symbol("Settings", "M9.9 4.6l.6-1h3l.6 2 2.2 1.2 2-.4 1.5 2.6-1.2 1.6v2.6l1.2 1.6-1.5 2.6-2-.3-2.2 1.2-.6 2.1h-3l-.6-2.1-2.2-1.2-2 .3-1.5-2.6 1.2-1.6v-2.6L4.2 9l1.5-2.6 2 .4 2.2-1.2ZM8.9 12a3.1 3.1 0 1 0 6.2 0a3.1 3.1 0 1 0-6.2 0")
    val Phone = symbol("Phone", "M8.3 2.5h7.4a2.2 2.2 0 0 1 2.2 2.2v14.6a2.2 2.2 0 0 1-2.2 2.2H8.3a2.2 2.2 0 0 1-2.2-2.2V4.7a2.2 2.2 0 0 1 2.2-2.2ZM10.5 18.3h3")
    val Video = symbol("Video", "M4.3 4.5h15.4a1.8 1.8 0 0 1 1.8 1.8v9.9a1.8 1.8 0 0 1-1.8 1.8H4.3a1.8 1.8 0 0 1-1.8-1.8V6.3a1.8 1.8 0 0 1 1.8-1.8ZM9 21h6m-5-13 5 3.2-5 3.2Z")
    val AirPlayAudio = symbol("AirPlay audio", "M5.4 17a9 9 0 1 1 13.2 0M8.2 14.2a5 5 0 1 1 7.6 0", "m12 14.5 5.5 7h-11Z")
    val Back = symbol("Back", "m13 5-7 7 7 7m-7-7h15")
    val Play = symbol("Play", "m7 4.5 12 7.5-12 7.5Z")
    val Pause = symbol("Pause", "M8 5v14m8-14v14")
    val Previous = symbol("Previous", "m18 5-9 7 9 7ZM6 5v14")
    val Next = symbol("Next", "m6 5 9 7-9 7ZM18 5v14")
    val Ethernet = symbol("Ethernet", "M4 5h16v11h-4v3H8v-3H4ZM8 6v4m4-4v4m4-4v4")
}
