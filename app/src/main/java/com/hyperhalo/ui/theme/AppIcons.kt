package com.hyperhalo.ui.theme

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PathFillType
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.path
import androidx.compose.ui.unit.dp

/** Optically balanced built-in vector icons without pulling material-icons-extended into DEX. */
object AppIcons {

    val Portal: ImageVector by lazy {
        ImageVector.Builder(
            name = "Portal",
            defaultWidth = 24.dp,
            defaultHeight = 24.dp,
            viewportWidth = 24f,
            viewportHeight = 24f
        ).apply {
            // Open C-shaped portal frame matching the HyperHalo launcher mark
            path(
                stroke = SolidColor(Color.Black),
                strokeLineWidth = 2f,
                strokeLineCap = StrokeCap.Round,
                strokeLineJoin = StrokeJoin.Round
            ) {
                moveTo(9f, 4.5f)
                lineTo(16.5f, 4.5f)
                arcTo(3f, 3f, 0f, false, true, 19.5f, 7.5f)
                lineTo(19.5f, 16.5f)
                arcTo(3f, 3f, 0f, false, true, 16.5f, 19.5f)
                lineTo(9f, 19.5f)
            }
            // Floating pill card entering the portal
            path(fill = SolidColor(Color.Black), pathFillType = PathFillType.EvenOdd) {
                moveTo(6f, 8.5f)
                lineTo(12.5f, 8.5f)
                arcTo(2f, 2f, 0f, false, true, 14.5f, 10.5f)
                lineTo(14.5f, 13.5f)
                arcTo(2f, 2f, 0f, false, true, 12.5f, 15.5f)
                lineTo(6f, 15.5f)
                arcTo(2f, 2f, 0f, false, true, 4f, 13.5f)
                lineTo(4f, 10.5f)
                arcTo(2f, 2f, 0f, false, true, 6f, 8.5f)
                close()
                moveTo(6.8f, 11.2f)
                lineTo(11.7f, 11.2f)
                arcTo(0.8f, 0.8f, 0f, false, true, 11.7f, 12.8f)
                lineTo(6.8f, 12.8f)
                arcTo(0.8f, 0.8f, 0f, false, true, 6.8f, 11.2f)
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
            path(
                stroke = SolidColor(Color.Black),
                strokeLineWidth = 2f,
                strokeLineCap = StrokeCap.Round,
                strokeLineJoin = StrokeJoin.Round
            ) {
                moveTo(4.5f, 6.5f)
                lineTo(19.5f, 6.5f)
                moveTo(4.5f, 12f)
                lineTo(15f, 12f)
                moveTo(4.5f, 17.5f)
                lineTo(19.5f, 17.5f)
            }
            // Small route indicator dot on middle row
            path(fill = SolidColor(Color.Black)) {
                moveTo(18.5f, 10.7f)
                arcTo(1.3f, 1.3f, 0f, true, true, 18.5f, 13.3f)
                arcTo(1.3f, 1.3f, 0f, true, true, 18.5f, 10.7f)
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
            // Balanced 6-tooth gear with proper EvenOdd center cutout
            path(fill = SolidColor(Color.Black), pathFillType = PathFillType.EvenOdd) {
                moveTo(10.3f, 3.2f)
                lineTo(13.7f, 3.2f)
                lineTo(14.3f, 5.5f)
                lineTo(16.1f, 6.5f)
                lineTo(18.4f, 5.8f)
                lineTo(20.1f, 8.7f)
                lineTo(18.4f, 10.4f)
                lineTo(18.4f, 13.6f)
                lineTo(20.1f, 15.3f)
                lineTo(18.4f, 18.2f)
                lineTo(16.1f, 17.5f)
                lineTo(14.3f, 18.5f)
                lineTo(13.7f, 20.8f)
                lineTo(10.3f, 20.8f)
                lineTo(9.7f, 18.5f)
                lineTo(7.9f, 17.5f)
                lineTo(5.6f, 18.2f)
                lineTo(3.9f, 15.3f)
                lineTo(5.6f, 13.6f)
                lineTo(5.6f, 10.4f)
                lineTo(3.9f, 8.7f)
                lineTo(5.6f, 5.8f)
                lineTo(7.9f, 6.5f)
                lineTo(9.7f, 5.5f)
                close()
                moveTo(12f, 8.5f)
                arcTo(3.5f, 3.5f, 0f, true, false, 12f, 15.5f)
                arcTo(3.5f, 3.5f, 0f, true, false, 12f, 8.5f)
                close()
            }
        }.build()
    }

    val DragHandle: ImageVector by lazy {
        ImageVector.Builder(
            name = "DragHandle",
            defaultWidth = 20.dp,
            defaultHeight = 20.dp,
            viewportWidth = 24f,
            viewportHeight = 24f
        ).apply {
            path(
                stroke = SolidColor(Color.Black),
                strokeLineWidth = 2.2f,
                strokeLineCap = StrokeCap.Round
            ) {
                moveTo(5.5f, 9f)
                lineTo(18.5f, 9f)
                moveTo(5.5f, 15f)
                lineTo(18.5f, 15f)
            }
        }.build()
    }

    val Search: ImageVector by lazy {
        ImageVector.Builder(
            name = "Search",
            defaultWidth = 18.dp,
            defaultHeight = 18.dp,
            viewportWidth = 24f,
            viewportHeight = 24f
        ).apply {
            path(
                stroke = SolidColor(Color.Black),
                strokeLineWidth = 2f,
                strokeLineCap = StrokeCap.Round,
                strokeLineJoin = StrokeJoin.Round
            ) {
                moveTo(10.8f, 4.5f)
                arcTo(6.3f, 6.3f, 0f, true, true, 10.8f, 17.1f)
                arcTo(6.3f, 6.3f, 0f, true, true, 10.8f, 4.5f)
                moveTo(15.6f, 15.6f)
                lineTo(19.8f, 19.8f)
            }
        }.build()
    }

    val Clear: ImageVector by lazy {
        ImageVector.Builder(
            name = "Clear",
            defaultWidth = 16.dp,
            defaultHeight = 16.dp,
            viewportWidth = 24f,
            viewportHeight = 24f
        ).apply {
            path(
                stroke = SolidColor(Color.Black),
                strokeLineWidth = 2.2f,
                strokeLineCap = StrokeCap.Round
            ) {
                moveTo(7.5f, 7.5f)
                lineTo(16.5f, 16.5f)
                moveTo(16.5f, 7.5f)
                lineTo(7.5f, 16.5f)
            }
        }.build()
    }
}
