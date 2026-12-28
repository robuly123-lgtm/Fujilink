package studio.fujilink.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.scale
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import java.util.Locale

internal val Green = Color(0xFF70D5A1)
internal val Ink = Color(0xFF080808)
internal val Panel = Color(0xFF131313)
internal val Raised = Color(0xFF242424)
internal val Divider = Color(0xFF303030)
internal val White = Color(0xFFF2F2F0)
internal val Muted = Color(0xFFADADAB)
internal val Dim = Color(0xFF898987)
internal val Amber = Color(0xFFFFC472)
internal val Error = Color(0xFFFF837F)
internal val CardShape = RoundedCornerShape(6.dp)
internal val ButtonShape = RoundedCornerShape(4.dp)
internal val CameraShapes = Shapes(extraSmall = ButtonShape, small = ButtonShape, medium = CardShape,
    large = CardShape, extraLarge = CardShape)
internal val Scheme = darkColorScheme(
    primary = Green, onPrimary = Ink, primaryContainer = Color(0xFF14372B), onPrimaryContainer = Green,
    secondary = Green, onSecondary = Ink, secondaryContainer = Raised, onSecondaryContainer = White,
    background = Color.Black, onBackground = White, surface = Panel, onSurface = White,
    surfaceContainer = Panel, surfaceContainerHigh = Raised, surfaceContainerLow = Panel,
    surfaceVariant = Raised, onSurfaceVariant = Muted, outline = Dim, outlineVariant = Divider, error = Error
)

internal fun bytes(size: Long): String = when {
    size <= 0 -> "—"
    size >= 1_000_000_000L -> String.format(Locale.US, "%.1f GB", size / 1e9)
    size >= 1_000_000L -> String.format(Locale.US, "%.1f MB", size / 1e6)
    size >= 1000L -> String.format(Locale.US, "%.1f KB", size / 1e3)
    else -> "$size B"
}
internal fun rate(bps: Long?) = bps?.takeIf { it > 0 }?.let {
    String.format(Locale.US, if (it < 100_000) "%.2f" else "%.1f", it / 1e6)
} ?: "—"

@Composable internal fun PanelBox(
    modifier: Modifier = Modifier, content: @Composable ColumnScope.() -> Unit
) {
    Column(modifier.fillMaxWidth().clip(CardShape).background(Panel), content = content)
}

@Composable internal fun Section(text: String) {
    Text(text, color = Muted, fontSize = 12.sp, letterSpacing = .6.sp, fontWeight = FontWeight.Medium,
        modifier = Modifier.padding(start = 2.dp, top = 14.dp, bottom = 7.dp))
}

@Composable internal fun TwoColumns(first: @Composable () -> Unit, second: @Composable () -> Unit) {
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        if (maxWidth >= 508.dp) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                Column(Modifier.weight(1f)) { first() }
                Column(Modifier.weight(1f)) { second() }
            }
        } else {
            Column { first(); second() }
        }
    }
}

@Composable internal fun Primary(
    text: String, icon: ImageVector, modifier: Modifier = Modifier, enabled: Boolean = true, click: () -> Unit
) {
    Button(click, modifier.heightIn(min = 48.dp), enabled = enabled, shape = ButtonShape,
        colors = ButtonDefaults.buttonColors(containerColor = White, contentColor = Ink),
        contentPadding = PaddingValues(horizontal = 20.dp, vertical = 12.dp)) {
        Icon(icon, null, Modifier.size(20.dp))
        Spacer(Modifier.width(8.dp))
        Text(text, fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
    }
}

@Composable internal fun SwitchRow(
    title: String, selected: Boolean, icon: ImageVector? = null, detail: String? = null,
    enabled: Boolean = true, change: (Boolean) -> Unit
) {
    Row(Modifier.fillMaxWidth().heightIn(min = 50.dp)
        .toggleable(selected, enabled = enabled, role = Role.Switch, onValueChange = change)
        .padding(start = 16.dp, end = 10.dp, top = 6.dp, bottom = 6.dp),
        verticalAlignment = Alignment.CenterVertically) {
        if (icon != null) {
            Icon(icon, null, tint = if (selected) Green else Muted, modifier = Modifier.size(21.dp))
            Spacer(Modifier.width(12.dp))
        }
        Column(Modifier.weight(1f).padding(vertical = 4.dp)) {
            Text(title, fontSize = 15.sp, color = if (enabled) White else Dim, fontWeight = FontWeight.Medium)
            if (detail != null) Text(detail, color = Muted, fontSize = 12.sp, lineHeight = 18.sp,
                modifier = Modifier.padding(top = 3.dp, end = 6.dp))
        }
        Switch(selected, null, Modifier.scale(.8f), enabled = enabled, colors = SwitchDefaults.colors(
            checkedTrackColor = Green, checkedThumbColor = Ink, uncheckedTrackColor = Raised,
            uncheckedThumbColor = Muted, uncheckedBorderColor = Dim))
    }
}

@Composable internal fun Empty(
    icon: ImageVector, title: String, hint: String, modifier: Modifier = Modifier,
    button: String? = null, action: () -> Unit = {}
) {
    BoxWithConstraints(modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
        val scroll = if (constraints.hasBoundedHeight) Modifier.verticalScroll(rememberScrollState()) else Modifier
        Column(scroll.padding(horizontal = 14.dp, vertical = 8.dp), horizontalAlignment = Alignment.CenterHorizontally) {
            Icon(icon, null, tint = Muted, modifier = Modifier.size(28.dp))
            Spacer(Modifier.height(8.dp))
            Text(title, fontSize = 18.sp, fontWeight = FontWeight.Medium)
            Spacer(Modifier.height(8.dp))
            Text(hint, color = Muted, fontSize = 14.sp, textAlign = TextAlign.Center, lineHeight = 21.sp)
            if (button != null) {
                Spacer(Modifier.height(6.dp))
                OutlinedButton(action, shape = ButtonShape) { Text(button) }
            }
        }
    }
}
