package com.hyperportal.ui.theme

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PathFillType
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.path
import androidx.compose.ui.unit.dp

/** Minimal built-in vector icons so we never bloat DEX with material-icons-extended. */
object AppIcons {

    val Portal: ImageVector by lazy {
        ImageVector.Builder(
            name = "Portal",
            defaultWidth = 24.dp,
            defaultHeight = 24.dp,
            viewportWidth = 24f,
            viewportHeight = 24f
        ).apply {
            path(fill = SolidColor(Color.Black), pathFillType = PathFillType.NonZero) {
                moveTo(5f, 3f)
                lineTo(19f, 3f)
                arcTo(2f, 2f, 0f, false, true, 21f, 5f)
                lineTo(21f, 19f)
                arcTo(2f, 2f, 0f, false, true, 19f, 21f)
                lineTo(5f, 21f)
                arcTo(2f, 2f, 0f, false, true, 3f, 19f)
                lineTo(3f, 5f)
                arcTo(2f, 2f, 0f, false, true, 5f, 3f)
                close()
                moveTo(7f, 7f)
                lineTo(7f, 17f)
                lineTo(17f, 17f)
                lineTo(17f, 7f)
                close()
            }
        }.build()
    }

    val Routes: ImageVector by lazy {
        ImageVector.Builder(
            name = "Routes",
            defaultWidth = 24.dp,
            defaultHeight = 24.dp,
            viewportWidth = 24f,
            viewportHeight = 24f
        ).apply {
            path(fill = SolidColor(Color.Black), pathFillType = PathFillType.NonZero) {
                moveTo(4f, 6f)
                lineTo(20f, 6f)
                lineTo(20f, 8.5f)
                lineTo(4f, 8.5f)
                close()
                moveTo(4f, 11f)
                lineTo(16f, 11f)
                lineTo(16f, 13.5f)
                lineTo(4f, 13.5f)
                close()
                moveTo(4f, 16f)
                lineTo(20f, 16f)
                lineTo(20f, 18.5f)
                lineTo(4f, 18.5f)
                close()
            }
        }.build()
    }

    val Settings: ImageVector by lazy {
        ImageVector.Builder(
            name = "Settings",
            defaultWidth = 24.dp,
            defaultHeight = 24.dp,
            viewportWidth = 24f,
            viewportHeight = 24f
        ).apply {
            path(fill = SolidColor(Color.Black), pathFillType = PathFillType.NonZero) {
                moveTo(12f, 8f)
                arcTo(4f, 4f, 0f, true, false, 12f, 16f)
                arcTo(4f, 4f, 0f, true, false, 12f, 8f)
                close()
                moveTo(12f, 3f)
                arcTo(9f, 9f, 0f, true, false, 12f, 21f)
                arcTo(9f, 9f, 0f, true, false, 12f, 3f)
                close()
            }
        }.build()
    }
}
