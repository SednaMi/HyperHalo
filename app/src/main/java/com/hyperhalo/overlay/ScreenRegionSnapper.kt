package com.hyperhalo.overlay

import android.graphics.Bitmap
import android.graphics.RectF
import java.util.ArrayDeque
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Super-XiaoAi style single-stroke element snapper: given a frozen screenshot and a user's
 * slash / underline / flick / circle stroke, locates the tight bounding rectangle of the
 * underlying icon, bordered card, photo, or text block in < 15ms (pure Kotlin, zero network).
 */
object ScreenRegionSnapper {

    internal data class SnapRect(
        val left: Float,
        val top: Float,
        val right: Float,
        val bottom: Float
    )

    private const val MAX_GRID_WIDTH = 280
    private const val MIN_TRAVEL_DP = 14f
    private const val CIRCLE_MIN_SIDE_DP = 88f
    private const val CIRCLE_BROAD_MIN_W_DP = 110f
    private const val CIRCLE_REFINE_RADIUS_DP = 14f
    private const val MIN_RESULT_SIDE_DP = 44f
    private const val FALLBACK_MIN_SIDE_DP = 64f
    private const val CONTENT_PADDING_DP = 6f
    private const val BORDER_PADDING_DP = 1.5f

    fun snapRegion(
        bitmap: Bitmap,
        strokePoints: List<Pair<Float, Float>>,
        viewW: Int,
        viewH: Int,
        density: Float
    ): RectF? {
        if (bitmap.isRecycled || bitmap.width <= 0 || bitmap.height <= 0) return null
        if (viewW <= 0 || viewH <= 0 || strokePoints.isEmpty()) return null

        val srcW = bitmap.width
        val srcH = bitmap.height
        val targetW = min(srcW, MAX_GRID_WIDTH).coerceAtLeast(1)
        val scale = targetW.toFloat() / srcW.toFloat()
        val targetH = (srcH * scale).roundToInt().coerceAtLeast(1)

        var tempBmp: Bitmap? = null
        val workBmp = if (srcW == targetW && srcH == targetH) {
            if (bitmap.config == Bitmap.Config.HARDWARE) {
                bitmap.copy(Bitmap.Config.ARGB_8888, false)?.also { tempBmp = it } ?: return null
            } else {
                bitmap
            }
        } else {
            val base = if (bitmap.config == Bitmap.Config.HARDWARE) {
                bitmap.copy(Bitmap.Config.ARGB_8888, false)?.also { tempBmp = it } ?: return null
            } else {
                bitmap
            }
            val scaled = Bitmap.createScaledBitmap(base, targetW, targetH, true)
            if (base !== bitmap && scaled !== base && !base.isRecycled) {
                base.recycle()
            }
            tempBmp = scaled
            scaled
        }

        val rect = try {
            val pixels = IntArray(targetW * targetH)
            workBmp.getPixels(pixels, 0, targetW, 0, 0, targetW, targetH)
            snapRegionFromPixels(
                pixels = pixels,
                imgW = targetW,
                imgH = targetH,
                strokePoints = strokePoints,
                viewW = viewW,
                viewH = viewH,
                density = density
            )
        } finally {
            val toRecycle = tempBmp
            if (toRecycle != null && toRecycle !== bitmap && !toRecycle.isRecycled) {
                toRecycle.recycle()
            }
        } ?: return null

        return RectF(rect.left, rect.top, rect.right, rect.bottom)
    }

    internal fun snapRegionFromPixels(
        pixels: IntArray,
        imgW: Int,
        imgH: Int,
        strokePoints: List<Pair<Float, Float>>,
        viewW: Int,
        viewH: Int,
        density: Float
    ): SnapRect? {
        if (viewW <= 0 || viewH <= 0 || imgW <= 2 || imgH <= 2) return null
        if (pixels.size < imgW * imgH || strokePoints.isEmpty()) return null
        val safeDensity = if (density > 0f) density else 1f

        // Compute stroke travel distance and raw bounding box in view coordinates
        var travel = 0f
        var sLeft = Float.POSITIVE_INFINITY
        var sTop = Float.POSITIVE_INFINITY
        var sRight = Float.NEGATIVE_INFINITY
        var sBottom = Float.NEGATIVE_INFINITY
        var prevX = strokePoints[0].first.coerceIn(0f, viewW.toFloat())
        var prevY = strokePoints[0].second.coerceIn(0f, viewH.toFloat())
        sLeft = min(sLeft, prevX)
        sTop = min(sTop, prevY)
        sRight = max(sRight, prevX)
        sBottom = max(sBottom, prevY)
        for (i in 1 until strokePoints.size) {
            val x = strokePoints[i].first.coerceIn(0f, viewW.toFloat())
            val y = strokePoints[i].second.coerceIn(0f, viewH.toFloat())
            travel += hypot(x - prevX, y - prevY)
            sLeft = min(sLeft, x)
            sTop = min(sTop, y)
            sRight = max(sRight, x)
            sBottom = max(sBottom, y)
            prevX = x
            prevY = y
        }
        if (travel < MIN_TRAVEL_DP * safeDensity) {
            return null
        }

        val sW = (sRight - sLeft).coerceAtLeast(1f)
        val sH = (sBottom - sTop).coerceAtLeast(1f)
        val toGridX = imgW.toFloat() / viewW.toFloat()
        val toGridY = imgH.toFloat() / viewH.toFloat()
        val toViewX = viewW.toFloat() / imgW.toFloat()
        val toViewY = viewH.toFloat() / imgH.toFloat()
        val gDensity = (safeDensity * toGridX).coerceAtLeast(0.25f)

        val totalPixels = imgW * imgH
        val lum = IntArray(totalPixels)
        for (i in 0 until totalPixels) {
            val c = pixels[i]
            val r = (c ushr 16) and 0xFF
            val g = (c ushr 8) and 0xFF
            val b = c and 0xFF
            lum[i] = (r * 77 + g * 150 + b * 29) ushr 8
        }

        val gx = IntArray(totalPixels)
        val gy = IntArray(totalPixels)
        val mag = IntArray(totalPixels)
        for (y in 1 until imgH - 1) {
            val row = y * imgW
            val rowUp = row - imgW
            val rowDn = row + imgW
            for (x in 1 until imgW - 1) {
                val tl = lum[rowUp + x - 1]
                val tc = lum[rowUp + x]
                val tr = lum[rowUp + x + 1]
                val ml = lum[row + x - 1]
                val mr = lum[row + x + 1]
                val bl = lum[rowDn + x - 1]
                val bc = lum[rowDn + x]
                val br = lum[rowDn + x + 1]

                val dx = abs((tr + 2 * mr + br) - (tl + 2 * ml + bl)) ushr 2
                val dy = abs((bl + 2 * bc + br) - (tl + 2 * tc + tr)) ushr 2
                val idx = row + x
                gx[idx] = dx
                gy[idx] = dy
                mag[idx] = dx + dy
            }
        }

        val gsL = (sLeft * toGridX).roundToInt().coerceIn(0, imgW - 1)
        val gsT = (sTop * toGridY).roundToInt().coerceIn(0, imgH - 1)
        val gsR = (sRight * toGridX).roundToInt().coerceIn(0, imgW - 1)
        val gsB = (sBottom * toGridY).roundToInt().coerceIn(0, imgH - 1)

        // Case 1: Deliberate large circle / enclosing box
        val first = strokePoints.first()
        val last = strokePoints.last()
        val startEndDist = hypot(last.first - first.first, last.second - first.second)
        val maxStrokeDim = max(sW, sH)
        val minStrokeDim = min(sW, sH)
        val isClosedLoop = startEndDist <= 0.42f * maxStrokeDim
        val hasBroad2DSpread = (minStrokeDim / maxStrokeDim) >= 0.45f && sW >= CIRCLE_BROAD_MIN_W_DP * safeDensity
        if (sW >= CIRCLE_MIN_SIDE_DP * safeDensity &&
            sH >= CIRCLE_MIN_SIDE_DP * safeDensity &&
            (isClosedLoop || hasBroad2DSpread)
        ) {
            val refined = refineCircleBox(gx, gy, imgW, imgH, gsL, gsT, gsR, gsB, gDensity)
            return finalizeRect(
                left = refined.left * toViewX,
                top = refined.top * toViewY,
                right = refined.right * toViewX,
                bottom = refined.bottom * toViewY,
                viewW = viewW,
                viewH = viewH,
                paddingPx = 0f,
                minSidePx = MIN_RESULT_SIDE_DP * safeDensity
            )
        }

        // Case 2: Single line / slash / flick / underline / short scribble
        val bgRgb = estimateRingBackgroundRgb(pixels, imgW, imgH, gsL, gsT, gsR, gsB, gDensity)
        val strokeAlreadyLarge = sW > 0.88f * viewW && sH > 0.72f * viewH

        val candA = findForegroundIslandCandidate(
            pixels = pixels,
            mag = mag,
            imgW = imgW,
            imgH = imgH,
            bgRgb = bgRgb,
            strokePoints = strokePoints,
            toGridX = toGridX,
            toGridY = toGridY,
            gsL = gsL,
            gsT = gsT,
            gsR = gsR,
            gsB = gsB,
            gDensity = gDensity
        )?.takeIf { isSaneCandidate(it, imgW, imgH, strokeAlreadyLarge) }

        val candB = findBorderedCardCandidate(
            gx = gx,
            gy = gy,
            imgW = imgW,
            imgH = imgH,
            gsL = gsL,
            gsT = gsT,
            gsR = gsR,
            gsB = gsB,
            gDensity = gDensity
        )?.takeIf { isSaneCandidate(it.rect, imgW, imgH, strokeAlreadyLarge) }

        val useBorderCard = candB != null && candB.sides >= 3 && (
            candA == null ||
                (candB.rect.left <= candA.left + 2f &&
                    candB.rect.right >= candA.right - 2f &&
                    candB.rect.top <= candA.top + 2f &&
                    candB.rect.bottom >= candA.bottom - 2f) ||
                (candB.sides == 4 &&
                    ((candB.rect.right - candB.rect.left) * (candB.rect.bottom - candB.rect.top)) >=
                    ((candA.right - candA.left) * (candA.bottom - candA.top)) * 0.9f)
            )
        val chosen: SnapRect
        val paddingPx: Float
        when {
            useBorderCard && candB != null -> {
                chosen = candB.rect
                paddingPx = BORDER_PADDING_DP * safeDensity
            }
            candA != null -> {
                chosen = candA
                paddingPx = CONTENT_PADDING_DP * safeDensity
            }
            else -> {
                val minFallback = FALLBACK_MIN_SIDE_DP * safeDensity
                val cx = (sLeft + sRight) * 0.5f
                val cy = (sTop + sBottom) * 0.5f
                val halfW = max(sW * 0.5f + CONTENT_PADDING_DP * safeDensity, minFallback * 0.5f)
                val halfH = max(sH * 0.5f + CONTENT_PADDING_DP * safeDensity, minFallback * 0.5f)
                return finalizeRect(
                    left = cx - halfW,
                    top = cy - halfH,
                    right = cx + halfW,
                    bottom = cy + halfH,
                    viewW = viewW,
                    viewH = viewH,
                    paddingPx = 0f,
                    minSidePx = MIN_RESULT_SIDE_DP * safeDensity
                )
            }
        }

        return finalizeRect(
            left = chosen.left * toViewX,
            top = chosen.top * toViewY,
            right = chosen.right * toViewX,
            bottom = chosen.bottom * toViewY,
            viewW = viewW,
            viewH = viewH,
            paddingPx = paddingPx,
            minSidePx = MIN_RESULT_SIDE_DP * safeDensity
        )
    }

    private data class BorderCandidate(val rect: SnapRect, val sides: Int)

    private fun isSaneCandidate(r: SnapRect, imgW: Int, imgH: Int, strokeAlreadyLarge: Boolean): Boolean {
        val w = r.right - r.left
        val h = r.bottom - r.top
        if (w < 4f || h < 4f) return false
        if (!strokeAlreadyLarge && w > 0.88f * imgW && h > 0.72f * imgH) {
            return false
        }
        return true
    }

    private fun estimateRingBackgroundRgb(
        pixels: IntArray,
        imgW: Int,
        imgH: Int,
        gsL: Int,
        gsT: Int,
        gsR: Int,
        gsB: Int,
        gDensity: Float
    ): IntArray {
        val innerPad = max(4, (24f * gDensity).roundToInt())
        val outerPad = max(innerPad + 6, (48f * gDensity).roundToInt())
        val buckets = HashMap<Int, IntArray>(64)

        fun sample(x: Int, y: Int) {
            if (x !in 0 until imgW || y !in 0 until imgH) return
            val c = pixels[y * imgW + x]
            val r = (c ushr 16) and 0xFF
            val g = (c ushr 8) and 0xFF
            val b = c and 0xFF
            val key = ((r ushr 4) shl 8) or ((g ushr 4) shl 4) or (b ushr 4)
            val acc = buckets[key]
            if (acc == null) {
                buckets[key] = intArrayOf(1, r, g, b)
            } else {
                acc[0]++
                acc[1] += r
                acc[2] += g
                acc[3] += b
            }
        }

        val y0 = (gsT - outerPad).coerceAtLeast(0)
        val y1 = (gsB + outerPad).coerceAtMost(imgH - 1)
        val x0 = (gsL - outerPad).coerceAtLeast(0)
        val x1 = (gsR + outerPad).coerceAtMost(imgW - 1)
        val step = max(2, (3f * gDensity).roundToInt())

        for (y in y0..y1 step step) {
            val inY = y in (gsT - innerPad)..(gsB + innerPad)
            for (x in x0..x1 step step) {
                val inX = x in (gsL - innerPad)..(gsR + innerPad)
                if (inX && inY) continue
                sample(x, y)
            }
        }

        if (buckets.isEmpty()) {
            // Fallback to screen perimeter samples
            for (x in 0 until imgW step max(1, imgW / 24)) {
                sample(x, 1)
                sample(x, imgH - 2)
            }
            for (y in 0 until imgH step max(1, imgH / 24)) {
                sample(1, y)
                sample(imgW - 2, y)
            }
        }

        val best = buckets.values.maxByOrNull { it[0] } ?: return intArrayOf(255, 255, 255)
        val cnt = best[0].coerceAtLeast(1)
        return intArrayOf(best[1] / cnt, best[2] / cnt, best[3] / cnt)
    }

    private fun colorDist(pixel: Int, bgRgb: IntArray): Int {
        val r = (pixel ushr 16) and 0xFF
        val g = (pixel ushr 8) and 0xFF
        val b = pixel and 0xFF
        return abs(r - bgRgb[0]) + abs(g - bgRgb[1]) + abs(b - bgRgb[2])
    }

    private fun findForegroundIslandCandidate(
        pixels: IntArray,
        mag: IntArray,
        imgW: Int,
        imgH: Int,
        bgRgb: IntArray,
        strokePoints: List<Pair<Float, Float>>,
        toGridX: Float,
        toGridY: Float,
        gsL: Int,
        gsT: Int,
        gsR: Int,
        gsB: Int,
        gDensity: Float
    ): SnapRect? {
        val roiPadX = max(24, (imgW * 0.44f).roundToInt())
        val roiPadY = max(24, (imgH * 0.34f).roundToInt())
        val roiL = (gsL - roiPadX).coerceAtLeast(0)
        val roiT = (gsT - roiPadY).coerceAtLeast(0)
        val roiR = (gsR + roiPadX).coerceAtMost(imgW - 1)
        val roiB = (gsB + roiPadY).coerceAtMost(imgH - 1)
        val roiW = roiR - roiL + 1
        val roiH = roiB - roiT + 1
        if (roiW <= 2 || roiH <= 2) return null

        val roiSize = roiW * roiH
        val fg = BooleanArray(roiSize)
        var fgCount = 0
        for (ry in 0 until roiH) {
            val gy = roiT + ry
            val gRow = gy * imgW
            val rRow = ry * roiW
            for (rx in 0 until roiW) {
                val gx = roiL + rx
                val gi = gRow + gx
                if (colorDist(pixels[gi], bgRgb) >= 42 || mag[gi] >= 55) {
                    fg[rRow + rx] = true
                    fgCount++
                }
            }
        }
        if (fgCount < 6) return null

        // Bridge tiny inter-letter / inter-stroke gaps (<= ~6dp) without jumping >= 8dp gutters
        val bridgeR = max(1, (3f * gDensity).roundToInt()).coerceAtMost(4)
        val dilated = BooleanArray(roiSize)
        for (ry in 0 until roiH) {
            val rRow = ry * roiW
            for (rx in 0 until roiW) {
                if (!fg[rRow + rx]) continue
                val y0 = (ry - bridgeR).coerceAtLeast(0)
                val y1 = (ry + bridgeR).coerceAtMost(roiH - 1)
                val x0 = (rx - bridgeR).coerceAtLeast(0)
                val x1 = (rx + bridgeR).coerceAtMost(roiW - 1)
                for (yy in y0..y1) {
                    val dRow = yy * roiW
                    for (xx in x0..x1) {
                        dilated[dRow + xx] = true
                    }
                }
            }
        }

        // Seed from pixels along stroke path
        val visited = BooleanArray(roiSize)
        val queue = ArrayDeque<Int>(256)
        fun seedAtRadius(seedR: Int) {
            for (i in strokePoints.indices) {
                val p0 = strokePoints[i]
                val p1 = if (i + 1 < strokePoints.size) strokePoints[i + 1] else p0
                val x0 = p0.first * toGridX
                val y0 = p0.second * toGridY
                val x1 = p1.first * toGridX
                val y1 = p1.second * toGridY
                val segLen = hypot(x1 - x0, y1 - y0)
                val steps = max(1, (segLen / 2f).roundToInt())
                for (s in 0..steps) {
                    val t = s.toFloat() / steps.toFloat()
                    val sx = (x0 + (x1 - x0) * t).roundToInt() - roiL
                    val sy = (y0 + (y1 - y0) * t).roundToInt() - roiT
                    val yy0 = (sy - seedR).coerceAtLeast(0)
                    val yy1 = (sy + seedR).coerceAtMost(roiH - 1)
                    val xx0 = (sx - seedR).coerceAtLeast(0)
                    val xx1 = (sx + seedR).coerceAtMost(roiW - 1)
                    for (yy in yy0..yy1) {
                        val row = yy * roiW
                        for (xx in xx0..xx1) {
                            val idx = row + xx
                            if (dilated[idx] && !visited[idx]) {
                                visited[idx] = true
                                queue.addLast(idx)
                            }
                        }
                    }
                }
            }
        }

        seedAtRadius(max(2, (6f * gDensity).roundToInt()).coerceAtMost(10))
        if (queue.isEmpty()) {
            seedAtRadius(max(4, (10f * gDensity).roundToInt()).coerceAtMost(16))
        }
        if (queue.isEmpty()) return null

        var minX = roiW
        var minY = roiH
        var maxX = -1
        var maxY = -1
        var popped = 0
        val maxVisit = min(roiSize, 28_000)

        while (queue.isNotEmpty() && popped < maxVisit) {
            val idx = queue.removeFirst()
            popped++
            val rx = idx % roiW
            val ry = idx / roiW
            if (fg[idx]) {
                if (rx < minX) minX = rx
                if (rx > maxX) maxX = rx
                if (ry < minY) minY = ry
                if (ry > maxY) maxY = ry
            }
            if (rx > 0) {
                val n = idx - 1
                if (dilated[n] && !visited[n]) {
                    visited[n] = true
                    queue.addLast(n)
                }
            }
            if (rx < roiW - 1) {
                val n = idx + 1
                if (dilated[n] && !visited[n]) {
                    visited[n] = true
                    queue.addLast(n)
                }
            }
            if (ry > 0) {
                val n = idx - roiW
                if (dilated[n] && !visited[n]) {
                    visited[n] = true
                    queue.addLast(n)
                }
            }
            if (ry < roiH - 1) {
                val n = idx + roiW
                if (dilated[n] && !visited[n]) {
                    visited[n] = true
                    queue.addLast(n)
                }
            }
        }

        if (maxX < minX || maxY < minY) return null
        return SnapRect(
            left = (roiL + minX).toFloat(),
            top = (roiT + minY).toFloat(),
            right = (roiL + maxX + 1).toFloat(),
            bottom = (roiT + maxY + 1).toFloat()
        )
    }

    private fun findBorderedCardCandidate(
        gx: IntArray,
        gy: IntArray,
        imgW: Int,
        imgH: Int,
        gsL: Int,
        gsT: Int,
        gsR: Int,
        gsB: Int,
        gDensity: Float
    ): BorderCandidate? {
        val maxDX = (imgW * 0.45f).roundToInt().coerceAtLeast(8)
        val maxDY = (imgH * 0.35f).roundToInt().coerceAtLeast(8)
        val minBand = max(8, (14f * gDensity).roundToInt())
        val edgeThresh = 32

        fun verticalSupport(x: Int, y0: Int, y1: Int): Float {
            val lo = y0.coerceIn(1, imgH - 2)
            val hi = y1.coerceIn(lo, imgH - 2)
            var hits = 0
            val total = hi - lo + 1
            for (y in lo..hi) {
                if (gx[y * imgW + x] >= edgeThresh) hits++
            }
            return hits.toFloat() / total.toFloat()
        }

        fun horizontalSupport(y: Int, x0: Int, x1: Int): Float {
            val lo = x0.coerceIn(1, imgW - 2)
            val hi = x1.coerceIn(lo, imgW - 2)
            var hits = 0
            val total = hi - lo + 1
            val row = y * imgW
            for (x in lo..hi) {
                if (gy[row + x] >= edgeThresh) hits++
            }
            return hits.toFloat() / total.toFloat()
        }

        val cx = (gsL + gsR) / 2
        val cy = (gsT + gsB) / 2
        val bandY0 = min(gsT, cy - minBand / 2).coerceIn(1, imgH - 2)
        val bandY1 = max(gsB, cy + minBand / 2).coerceIn(bandY0, imgH - 2)
        val bandX0 = min(gsL, cx - minBand / 2).coerceIn(1, imgW - 2)
        val bandX1 = max(gsR, cx + minBand / 2).coerceIn(bandX0, imgW - 2)

        fun scanLeft(startX: Int, y0: Int, y1: Int): Pair<Int, Float> {
            val endX = (startX - maxDX).coerceAtLeast(1)
            var bestX = startX
            var bestScore = 0f
            for (x in startX downTo endX) {
                val s = verticalSupport(x, y0, y1)
                if (s >= 0.55f) {
                    return x to s
                }
                if (s > bestScore) {
                    bestScore = s
                    bestX = x
                }
            }
            return bestX to bestScore
        }

        fun scanRight(startX: Int, y0: Int, y1: Int): Pair<Int, Float> {
            val endX = (startX + maxDX).coerceAtMost(imgW - 2)
            var bestX = startX
            var bestScore = 0f
            for (x in startX..endX) {
                val s = verticalSupport(x, y0, y1)
                if (s >= 0.55f) {
                    return x to s
                }
                if (s > bestScore) {
                    bestScore = s
                    bestX = x
                }
            }
            return bestX to bestScore
        }

        fun scanTop(startY: Int, x0: Int, x1: Int): Pair<Int, Float> {
            val endY = (startY - maxDY).coerceAtLeast(1)
            var bestY = startY
            var bestScore = 0f
            for (y in startY downTo endY) {
                val s = horizontalSupport(y, x0, x1)
                if (s >= 0.55f) {
                    return y to s
                }
                if (s > bestScore) {
                    bestScore = s
                    bestY = y
                }
            }
            return bestY to bestScore
        }

        fun scanBottom(startY: Int, x0: Int, x1: Int): Pair<Int, Float> {
            val endY = (startY + maxDY).coerceAtMost(imgH - 2)
            var bestY = startY
            var bestScore = 0f
            for (y in startY..endY) {
                val s = horizontalSupport(y, x0, x1)
                if (s >= 0.55f) {
                    return y to s
                }
                if (s > bestScore) {
                    bestScore = s
                    bestY = y
                }
            }
            return bestY to bestScore
        }

        // Pass 1: locate outer border from initial probe band
        val (l1, sl1) = scanLeft((gsL - 2).coerceAtLeast(1), bandY0, bandY1)
        val (r1, sr1) = scanRight((gsR + 2).coerceAtMost(imgW - 2), bandY0, bandY1)
        val (t1, st1) = scanTop((gsT - 2).coerceAtLeast(1), bandX0, bandX1)
        val (b1, sb1) = scanBottom((gsB + 2).coerceAtMost(imgH - 2), bandX0, bandX1)

        // Pass 2: verify full-edge coherence along the candidate rectangle
        val hInset = max(2, ((r1 - l1) * 0.1f).roundToInt())
        val vInset = max(2, ((b1 - t1) * 0.1f).roundToInt())
        val fsl = if (sl1 >= 0.45f) verticalSupport(l1, t1 + vInset, b1 - vInset) else sl1
        val fsr = if (sr1 >= 0.45f) verticalSupport(r1, t1 + vInset, b1 - vInset) else sr1
        val fst = if (st1 >= 0.45f) horizontalSupport(t1, l1 + hInset, r1 - hInset) else st1
        val fsb = if (sb1 >= 0.45f) horizontalSupport(b1, l1 + hInset, r1 - hInset) else sb1

        var strongSides = 0
        if (fsl >= 0.55f) strongSides++
        if (fsr >= 0.55f) strongSides++
        if (fst >= 0.55f) strongSides++
        if (fsb >= 0.55f) strongSides++

        if (strongSides < 3) return null
        if (r1 - l1 < 10 || b1 - t1 < 10) return null

        return BorderCandidate(
            rect = SnapRect(l1.toFloat(), t1.toFloat(), (r1 + 1).toFloat(), (b1 + 1).toFloat()),
            sides = strongSides
        )
    }

    private fun refineCircleBox(
        gx: IntArray,
        gy: IntArray,
        imgW: Int,
        imgH: Int,
        gsL: Int,
        gsT: Int,
        gsR: Int,
        gsB: Int,
        gDensity: Float
    ): SnapRect {
        val rad = max(3, (CIRCLE_REFINE_RADIUS_DP * gDensity).roundToInt())
        val hSpan = max(1, gsR - gsL)
        val vSpan = max(1, gsB - gsT)
        val y0 = (gsT + vSpan / 5).coerceIn(1, imgH - 2)
        val y1 = (gsB - vSpan / 5).coerceIn(y0, imgH - 2)
        val x0 = (gsL + hSpan / 5).coerceIn(1, imgW - 2)
        val x1 = (gsR - hSpan / 5).coerceIn(x0, imgW - 2)

        fun bestVert(center: Int): Int {
            var bestX = center
            var bestMean = 60f
            val lo = (center - rad).coerceAtLeast(1)
            val hi = (center + rad).coerceAtMost(imgW - 2)
            for (x in lo..hi) {
                var sum = 0
                for (y in y0..y1) sum += gx[y * imgW + x]
                val mean = sum.toFloat() / (y1 - y0 + 1).toFloat()
                if (mean > bestMean) {
                    bestMean = mean
                    bestX = x
                }
            }
            return bestX
        }

        fun bestHoriz(center: Int): Int {
            var bestY = center
            var bestMean = 60f
            val lo = (center - rad).coerceAtLeast(1)
            val hi = (center + rad).coerceAtMost(imgH - 2)
            for (y in lo..hi) {
                var sum = 0
                val row = y * imgW
                for (x in x0..x1) sum += gy[row + x]
                val mean = sum.toFloat() / (x1 - x0 + 1).toFloat()
                if (mean > bestMean) {
                    bestMean = mean
                    bestY = y
                }
            }
            return bestY
        }

        val rl = bestVert(gsL)
        val rr = bestVert(gsR)
        val rt = bestHoriz(gsT)
        val rb = bestHoriz(gsB)
        return SnapRect(
            left = min(rl, rr).toFloat(),
            top = min(rt, rb).toFloat(),
            right = max(rl, rr).toFloat(),
            bottom = max(rt, rb).toFloat()
        )
    }

    private fun finalizeRect(
        left: Float,
        top: Float,
        right: Float,
        bottom: Float,
        viewW: Int,
        viewH: Int,
        paddingPx: Float,
        minSidePx: Float
    ): SnapRect {
        var l = min(left, right) - paddingPx
        var t = min(top, bottom) - paddingPx
        var r = max(left, right) + paddingPx
        var b = max(top, bottom) + paddingPx

        val vw = viewW.toFloat()
        val vh = viewH.toFloat()

        if (r - l < minSidePx) {
            val cx = (l + r) * 0.5f
            l = cx - minSidePx * 0.5f
            r = cx + minSidePx * 0.5f
        }
        if (b - t < minSidePx) {
            val cy = (t + b) * 0.5f
            t = cy - minSidePx * 0.5f
            b = cy + minSidePx * 0.5f
        }

        if (l < 0f) {
            r = (r - l).coerceAtMost(vw)
            l = 0f
        }
        if (r > vw) {
            l = (l - (r - vw)).coerceAtLeast(0f)
            r = vw
        }
        if (t < 0f) {
            b = (b - t).coerceAtMost(vh)
            t = 0f
        }
        if (b > vh) {
            t = (t - (b - vh)).coerceAtLeast(0f)
            b = vh
        }

        return SnapRect(
            left = l.coerceIn(0f, vw),
            top = t.coerceIn(0f, vh),
            right = r.coerceIn(0f, vw),
            bottom = b.coerceIn(0f, vh)
        )
    }
}
