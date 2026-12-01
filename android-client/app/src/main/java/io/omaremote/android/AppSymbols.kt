package io.omaremote.android

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.PathParser
import androidx.compose.ui.unit.dp

/** Small shared outline set; no extra icon dependency or text glyph stand-ins. */
internal enum class AppSymbol(private val drawing: String, private val solid: Boolean = false) {
    Cursor("M5,3 L5,19 L9.5,14.5 L13,22 L16,20.5 L12.5,13 L19,13 Z"),
    Touch("M8,13 V5 A2,2 0,0 1,12,5 V11 M12,10 A2,2 0,0 1,16,10 V12 M16,11 A2,2 0,0 1,20,11 V16 Q20,21 16,22 H12 Q10,22 8,20 L3,15 Q2,13 4,12 Q5,11 8,15"),
    Menu("M4,6 H20 M4,12 H20 M4,18 H20"),
    Terminal("M3,4 H21 V20 H3 Z M7,9 L10,12 L7,15 M13,15 H17"),
    Browser("M22,12 A10,10 0,1 1,2,12 A10,10 0,1 1,22,12 M2,12 H22 M12,2 C6,7 6,17 12,22 C18,17 18,7 12,2"),
    Layout("M3,4 H21 V20 H3 Z M12,4 V20 M12,12 H21"),
    Palette("M12,3 C6,3 2,7 2,12 C2,18 6,21 11,21 C14,21 15,19 13,17 C12,15 14,14 16,14 H18 C24,14 22,3 12,3 Z M7,9 L7,9.1 M11,6 L11,6.1 M16,7 L16,7.1 M18,11 L18,11.1"),
    Desktop("M4,4 H20 Q22,4 22,6 V15 Q22,17 20,17 H4 Q2,17 2,15 V6 Q2,4 4,4 M12,17 V21 M8,21 H16"),
    Key("M9,14 A5,5 0,1 1,14,9 L22,9 L22,13 L19,13 L19,16 L15,16 L12,13 M6,7 L6,7.1"),
    Settings("M9,3 H15 L16,6 L19,7 L22,6 L23,11 L20,13 L19,16 L20,19 L16,22 L13,20 L10,20 L7,22 L3,19 L4,16 L3,13 L0,11 L1,6 L4,7 L8,6 Z M16,12 A4,4 0,1 1,8,12 A4,4 0,1 1,16,12"),
    Search("M16,10 A6,6 0,1 1,4,10 A6,6 0,1 1,16,10 M14.5,14.5 L21,21"),
    Keyboard("M4,5 H20 Q22,5 22,7 V17 Q22,19 20,19 H4 Q2,19 2,17 V7 Q2,5 4,5 M6,9 H7 M11.5,9 H12.5 M17,9 H18 M6,12 H7 M11.5,12 H12.5 M17,12 H18 M8,15 H16"),
    Star("M12,3 L14.8,8.7 L21,9.6 L16.5,14 L17.6,20.3 L12,17.3 L6.4,20.3 L7.5,14 L3,9.6 L9.2,8.7 Z"),
    StarFilled("M12,3 L14.8,8.7 L21,9.6 L16.5,14 L17.6,20.3 L12,17.3 L6.4,20.3 L7.5,14 L3,9.6 L9.2,8.7 Z", true),
    ChevronDown("M6,9 L12,15 L18,9"),
    More("M12,4 L12,5 M12,11.5 L12,12.5 M12,19 L12,20"),
    Add("M12,5 V19 M5,12 H19"),
    MoveWindow("M3,4 H18 V19 H3 Z M3,8 H18 M11,13 H23 M19,9 L23,13 L19,17"),
    ArrowLeft("M20,12 H4 M10,6 L4,12 L10,18"),
    ArrowUp("M12,20 V4 M6,10 L12,4 L18,10"),
    ArrowDown("M12,4 V20 M6,14 L12,20 L18,14"),
    Return("M20,5 V13 H4 M9,8 L4,13 L9,18"),
    ArrowKeys("M9,5 L12,2 L15,5 M12,2 V9 M9,19 L12,22 L15,19 M12,15 V22 M5,9 L2,12 L5,15 M2,12 H9 M19,9 L22,12 L19,15 M15,12 H22"),
    Arrow("M4,12 H20 M14,6 L20,12 L14,18"),
    Shield("M12,3 L20,6 V12 Q20,18 12,22 Q4,18 4,12 V6 Z M8,12 L11,15 L16,10"),
    Close("M6,6 L18,18 M18,6 L6,18"),
    Edit("M4,16 L15,5 L19,9 L8,20 L3,21 Z M14,6 L18,10 M16,4 L18,2 L22,6 L20,8"),
    Delete("M3,6 H21 M9,6 V3 H15 V6 M5,6 L6,21 H18 L19,6 M10,10 V17 M14,10 V17"),
    Refresh("M20,7 A9,9 0,1 0,21,14 M20,2 V8 H14"),
    Chart("M4,3 V21 H22 M8,16 V12 M13,16 V7 M18,16 V10"),
    Info("M22,12 A10,10 0,1 1,2,12 A10,10 0,1 1,22,12 M12,11 V17 M12,7 V7.1"),
    Clipboard("M9,4 H6 Q4,4 4,6 V20 H20 V6 Q20,4 18,4 H15 M9,2 H15 V7 H9 Z M8,12 H16 M8,16 H14");

    val vector: ImageVector by lazy {
        ImageVector.Builder(name = name, defaultWidth = 24.dp, defaultHeight = 24.dp,
            viewportWidth = 24f, viewportHeight = 24f).addPath(
            pathData = PathParser().parsePathString(drawing).toNodes(), fill = if (solid) SolidColor(Color.Black) else null,
            stroke = SolidColor(Color.Black), strokeLineWidth = 1.8f,
            strokeLineCap = StrokeCap.Round, strokeLineJoin = StrokeJoin.Round,
        ).build()
    }
}
