/*
 * Look of the app ("Negatives"): warm paper page, white rounded cards, near-black
 * ink for text and buttons, one film-orange accent for progress. Green stays "done"
 * and amber stays "needs you", so warnings never look like the brand colour.
 * Orange is too light for text on white, so text in the accent uses AccentInk.
 * Icons are a few hand-drawn line vectors so the app needs no icon library.
 */
package mediabackup.app.ui

import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.PathBuilder
import androidx.compose.ui.graphics.vector.path
import androidx.compose.ui.unit.dp

val Ink = Color(0xFF1C1C1E)
val Accent = Color(0xFFFF7A1A)
val AccentInk = Color(0xFF8A3B00)
val AccentSoft = Color(0xFFFFE4CF)
val Page = Color(0xFFF4F2EE)
val Good = Color(0xFF1E6B45)
val GoodSoft = Color(0xFFE5F3EA)
val Warn = Color(0xFF9A5B00)
val WarnSoft = Color(0xFFFFF1DC)
val Bad = Color(0xFFB3261E)
val Muted = Color(0xFF5F6368)
val Line = Color(0xFFE4E0D8)

@Composable
fun BackupTheme(content: @Composable () -> Unit) =
    MaterialTheme(
        colorScheme =
            lightColorScheme(
                primary = Ink,
                onPrimary = Color.White,
                primaryContainer = AccentSoft,
                onPrimaryContainer = AccentInk,
                onBackground = Ink,
                onSurface = Ink,
                background = Page,
                surface = Page,
                surfaceContainerLow = Color.White,
                surfaceContainer = Color.White,
                surfaceContainerHigh = Color.White,
                surfaceContainerHighest = Color.White,
                onSurfaceVariant = Muted,
                outline = Line,
                error = Bad,
            ),
        shapes = Shapes(medium = RoundedCornerShape(16.dp), large = RoundedCornerShape(20.dp)),
        content = content,
    )

private fun icon(name: String, draw: PathBuilder.() -> Unit) =
    ImageVector
        .Builder(name, 24.dp, 24.dp, 24f, 24f)
        .path(
            stroke = SolidColor(Color.Black),
            strokeLineWidth = 2f,
            strokeLineCap = StrokeCap.Round,
            strokeLineJoin = StrokeJoin.Round,
            pathBuilder = draw,
        ).build()

object Icons {
    val Back =
        icon("back") {
            moveTo(15f, 5f)
            lineTo(8f, 12f)
            lineTo(15f, 19f)
        }
    val Chevron =
        icon("chevron") {
            moveTo(9f, 5f)
            lineTo(16f, 12f)
            lineTo(9f, 19f)
        }
    val Check =
        icon("check") {
            moveTo(5f, 12.5f)
            lineTo(10f, 17.5f)
            lineTo(19f, 7f)
        }
    val Menu =
        icon("menu") {
            moveTo(5f, 7f)
            lineTo(19f, 7f)
            moveTo(5f, 12f)
            lineTo(19f, 12f)
            moveTo(5f, 17f)
            lineTo(15f, 17f)
        }
    val Up =
        icon("up") {
            moveTo(12f, 19f)
            lineTo(12f, 5f)
            moveTo(6f, 11f)
            lineTo(12f, 5f)
            lineTo(18f, 11f)
        }
    val Plus =
        icon("plus") {
            moveTo(12f, 5f)
            lineTo(12f, 19f)
            moveTo(5f, 12f)
            lineTo(19f, 12f)
        }
    val Folder =
        icon("folder") {
            moveTo(3f, 7f)
            lineTo(3f, 18f)
            lineTo(21f, 18f)
            lineTo(21f, 9f)
            lineTo(11f, 9f)
            lineTo(9f, 6f)
            lineTo(4f, 6f)
            close()
        }
    val Photo =
        icon("photo") {
            moveTo(4f, 5f)
            lineTo(20f, 5f)
            lineTo(20f, 19f)
            lineTo(4f, 19f)
            close()
            moveTo(4f, 16f)
            lineTo(9f, 11f)
            lineTo(13f, 15f)
            lineTo(16f, 12f)
            lineTo(20f, 16f)
        }
    val Thermometer =
        icon("thermometer") {
            moveTo(14f, 14.8f)
            lineTo(14f, 5f)
            arcTo(2f, 2f, 0f, false, false, 10f, 5f)
            lineTo(10f, 14.8f)
            arcTo(4f, 4f, 0f, true, false, 14f, 14.8f)
            close()
        }
    val Pause =
        icon("pause") {
            moveTo(9f, 6f)
            lineTo(9f, 18f)
            moveTo(15f, 6f)
            lineTo(15f, 18f)
        }
    val Alert =
        icon("alert") {
            moveTo(12f, 7f)
            lineTo(12f, 13f)
            moveTo(12f, 17f)
            lineTo(12f, 17.01f)
        }
}
