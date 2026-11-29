package com.seifa.safety.ui

import android.graphics.BitmapFactory
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.net.HttpURLConnection
import java.net.URL
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.ln
import kotlin.math.pow
import kotlin.math.tan

private const val ZOOM = 17
private val tileCache = mutableMapOf<String, ImageBitmap>()

/**
 * A small street map (OpenStreetMap tiles) with a pin on the saved car
 * location and a circle showing its accuracy. Needs mobile data; without
 * it, only the pin and circle on a grey background are shown.
 */
@Composable
fun CarLocationMap(latitude: Double, longitude: Double, accuracyM: Float?, modifier: Modifier = Modifier) {
    val n = 2.0.pow(ZOOM)
    val worldX = (longitude + 180.0) / 360.0 * n
    val latRad = latitude * PI / 180.0
    val worldY = (1.0 - ln(tan(latRad) + 1.0 / cos(latRad)) / PI) / 2.0 * n
    val cx = floor(worldX).toInt()
    val cy = floor(worldY).toInt()

    val tiles by produceState<Map<Pair<Int, Int>, ImageBitmap>>(emptyMap(), cx, cy) {
        value = withContext(Dispatchers.IO) {
            buildMap {
                for (dx in -2..2) for (dy in -1..1) {
                    val key = "$ZOOM/${cx + dx}/${cy + dy}"
                    val img = tileCache[key] ?: runCatching {
                        val conn = URL("https://tile.openstreetmap.org/$key.png").openConnection() as HttpURLConnection
                        conn.setRequestProperty("User-Agent", "Seifa-pilot/0.1 (child-safety test app)")
                        conn.connectTimeout = 10_000
                        conn.readTimeout = 10_000
                        conn.inputStream.use { BitmapFactory.decodeStream(it) }?.asImageBitmap()
                    }.getOrNull()?.also { tileCache[key] = it }
                    if (img != null) put((cx + dx) to (cy + dy), img)
                }
            }
        }
    }

    Box(
        modifier.fillMaxWidth().height(220.dp).clip(RoundedCornerShape(12.dp)).background(Color(0xFFE6E8EC)),
        contentAlignment = Alignment.BottomEnd
    ) {
        Canvas(Modifier.fillMaxWidth().height(220.dp)) {
            val tilePx = 256f * (density / 1.6f).coerceAtLeast(1f)
            val centre = Offset(size.width / 2f, size.height / 2f)
            for ((xy, img) in tiles) {
                val left = centre.x + ((xy.first - worldX) * tilePx).toFloat()
                val top = centre.y + ((xy.second - worldY) * tilePx).toFloat()
                drawImage(
                    img,
                    dstOffset = IntOffset(left.toInt(), top.toInt()),
                    dstSize = IntSize(tilePx.toInt() + 1, tilePx.toInt() + 1)
                )
            }
            val metersPerPx = 156_543.03 * cos(latRad) / n * (256f / tilePx)
            accuracyM?.let {
                val r = (it / metersPerPx).toFloat().coerceAtLeast(10f)
                drawCircle(Color(0x331E4A9A), r, centre)
                drawCircle(Color(0xFF1E4A9A), r, centre, style = Stroke(2.dp.toPx()))
            }
            drawCircle(Color.White, 11.dp.toPx(), centre)
            drawCircle(Color(0xFFC62828), 8.dp.toPx(), centre)
        }
        Text("© OpenStreetMap", Modifier.background(Color(0xAAFFFFFF)), style = androidx.compose.material3.MaterialTheme.typography.labelSmall)
    }
}
