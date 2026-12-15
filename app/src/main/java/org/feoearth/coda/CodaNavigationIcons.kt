package org.feoearth.coda

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PathFillType
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.PathParser
import androidx.compose.ui.unit.dp

/** Coda v0.1.5's stack and the filled compass tab mark. */
internal object CodaNavigationIcons {
    val Explore = icon("Compass", 24f,
        "M12 1A11 11 0 1 0 12 23A11 11 0 1 0 12 1Z " +
            "M17.4 6.6L14.1 14.1 6.6 17.4 9.9 9.9Z M11.05 11.05L12.95 12.95 10.4 13.6Z")

    val Minus = icon("Minus", 24f, "M4,10A2,2 0 0 0 4,14H20A2,2 0 0 0 20,10Z")

    val Download = icon("Download", 24f, "M11,3H13V17L18,12L19.5,13.5L12,21L4.5,13.5L6,12L11,17Z")

    val Library = icon("Library stack", 133f,
        "M43 0H90A3.8 3.8 0 0 1 90 7.6H43A3.8 3.8 0 0 1 43 0Z " +
            "M32.3 15.3H100.7A3.8 3.8 0 0 1 100.7 22.9H32.3A3.8 3.8 0 0 1 32.3 15.3Z " +
            "M41 33H92C110 33 116.5 39.5 116.5 57.5V108.5C116.5 126.5 110 133 92 133H41C23 133 16.5 126.5 16.5 108.5V57.5C16.5 39.5 23 33 41 33Z " +
            "M52.1 59.2L89.4 51.6V99C88.8 104 81.1 107.9 75.3 106.4C68.9 104.8 67.2 99.1 70.8 95.1C73.2 92.5 78.6 91.7 83.4 92.2V66.2L58.3 71.3V103C57.7 108.2 49.7 112 43.9 110.4C37.5 108.8 35.8 103.1 39.4 99.1C42.4 95.8 47.7 95.3 52.1 96.2Z")

    private fun icon(name: String, units: Float, data: String) = ImageVector.Builder(name, 26.dp, 26.dp, units, units)
        .addPath(PathParser().parsePathString(data).toNodes(), pathFillType = PathFillType.EvenOdd, fill = SolidColor(Color.Black))
        .build()
}
