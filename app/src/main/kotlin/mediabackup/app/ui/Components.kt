/*
 * Building blocks shared by the screens: top bar, white section card with
 * divided rows, value/link/toggle rows, banners and the two button styles.
 */
package mediabackup.app.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

@Composable
fun TopBar(title: String, onBack: (() -> Unit)? = null, action: (@Composable () -> Unit)? = null) {
    Row(
        Modifier.fillMaxWidth().height(64.dp).padding(horizontal = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (onBack != null) {
            IconButton(onClick = onBack) { Icon(Icons.Back, "Back") }
        } else {
            Box(Modifier.size(12.dp))
        }
        Text(title, Modifier.weight(1f).padding(start = 4.dp), fontSize = 22.sp, fontWeight = FontWeight.Medium)
        action?.invoke()
    }
}

@Composable
fun SectionLabel(text: String, trailing: (@Composable () -> Unit)? = null) {
    Row(
        Modifier.fillMaxWidth().padding(start = 4.dp, top = 20.dp, bottom = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(text.uppercase(), Modifier.weight(1f), color = Muted, fontSize = 13.sp, letterSpacing = 0.5.sp)
        trailing?.invoke()
    }
}

/** A white rounded card whose children are separated by thin lines. */
@Composable
fun Section(rows: List<@Composable () -> Unit>) {
    Column(
        Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(16.dp))
            .background(Color.White)
            .padding(horizontal = 16.dp),
    ) {
        rows.forEachIndexed { i, row ->
            if (i > 0) HorizontalDivider(color = Line)
            row()
        }
    }
}

@Composable
fun ValueRow(label: String, value: String, valueColor: Color = Color.Unspecified, onClick: (() -> Unit)? = null) {
    Row(
        Modifier.fillMaxWidth().heightIn(min = 52.dp).then(
            if (onClick !=
                null
            ) {
                Modifier.clickable(onClick = onClick)
            } else {
                Modifier
            },
        ),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(label, Modifier.weight(1f), fontSize = 16.sp)
        Text(value, color = valueColor, fontSize = 16.sp)
        if (onClick != null) Icon(Icons.Chevron, null, Modifier.padding(start = 4.dp).size(18.dp), tint = Muted)
    }
}

@Composable
fun LinkRow(title: String, subtitle: String, onClick: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().clickable(onClick = onClick).padding(vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Text(title, fontSize = 16.sp)
            Text(subtitle, color = Muted, fontSize = 13.sp)
        }
        Icon(Icons.Chevron, null, Modifier.size(18.dp), tint = Muted)
    }
}

@Composable
fun ToggleRow(title: String, subtitle: String?, checked: Boolean, onChange: (Boolean) -> Unit) {
    Row(Modifier.fillMaxWidth().padding(vertical = 10.dp), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f).padding(end = 12.dp)) {
            Text(title, fontSize = 16.sp)
            subtitle?.let { Text(it, color = Muted, fontSize = 13.sp) }
        }
        Switch(checked, onChange)
    }
}

/** A tinted box with an optional action, for "needs you" and setup results. */
@Composable
fun Banner(
    text: String,
    background: Color,
    foreground: Color,
    icon: ImageVector? = null,
    actionLabel: String? = null,
    onAction: (() -> Unit)? = null,
) {
    Column(
        Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(14.dp))
            .background(background)
            .padding(14.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Row(verticalAlignment = Alignment.Top) {
            icon?.let { Icon(it, null, Modifier.padding(end = 10.dp).size(20.dp), tint = foreground) }
            Text(text, color = foreground, fontSize = 15.sp)
        }
        if (actionLabel != null && onAction != null) {
            Button(onClick = onAction, shape = CircleShape) { Text(actionLabel) }
        }
    }
}

@Composable
fun Pill(text: String, background: Color, foreground: Color, icon: ImageVector? = null) {
    Row(
        Modifier.clip(CircleShape).background(background).padding(horizontal = 14.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        icon?.let { Icon(it, null, Modifier.padding(end = 6.dp).size(16.dp), tint = foreground) }
        Text(text, color = foreground, fontSize = 14.sp)
    }
}

@Composable
fun RowScope.Primary(text: String, enabled: Boolean = true, onClick: () -> Unit) =
    Button(onClick, Modifier.weight(1f).height(52.dp), enabled = enabled, shape = CircleShape) {
        Text(text, fontSize = 16.sp)
    }

@Composable
fun RowScope.Secondary(text: String, onClick: () -> Unit) =
    OutlinedButton(onClick, Modifier.weight(1f).height(52.dp), shape = CircleShape) {
        Text(text, fontSize = 16.sp, color = MaterialTheme.colorScheme.onSurface)
    }

@Composable
fun BottomButtons(content: @Composable RowScope.() -> Unit) =
    Row(Modifier.fillMaxWidth().padding(16.dp), horizontalArrangement = Arrangement.spacedBy(12.dp), content = content)

@Composable
fun ColumnScope.Spacer(weight: Float = 1f) = Box(Modifier.weight(weight))
