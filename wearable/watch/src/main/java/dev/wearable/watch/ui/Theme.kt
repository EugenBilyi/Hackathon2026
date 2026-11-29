package dev.wearable.watch.ui

import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.wear.compose.material.Colors
import androidx.wear.compose.material.MaterialTheme

/** Shared with the phone app: teal brand, red only for recording and destructive actions. */
val BrandTeal = Color(0xFF4FD1B5)
val RecordRed = Color(0xFFE5484D)
val ConnectedGreen = Color(0xFF6EE7A8)
val WarningAmber = Color(0xFFF5B74F)

private val WatchColors = Colors(
    primary = BrandTeal,
    primaryVariant = Color(0xFF0E7C66),
    secondary = Color(0xFF9FB8B2),
    error = RecordRed,
    onPrimary = Color(0xFF00201A),
    onSecondary = Color.Black,
)

@Composable
fun WearableWatchTheme(content: @Composable () -> Unit) {
    MaterialTheme(colors = WatchColors, content = content)
}
