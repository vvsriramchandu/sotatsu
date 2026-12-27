// Ported from Marelle (https://github.com/druidikstorm/Marelle), Apache License 2.0.
// Rewritten in Kotlin for Mihon. Model: forkger/manga-panel-rfdetr (see assets/panels/NOTICE).
package eu.kanade.tachiyomi.ui.reader.viewer.panel

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.RectF
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withContext
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.exp

/** Finds the comic panels of a page image. Panels are returned in 0..1 page coordinates. */
object PanelDetector {

    private const val SIZE = 576
    private const val THRESHOLD = 0.4f
    private const val MODEL = "panels-rfdetr-medium-576.onnx"

    // One page at a time, so the model's memory use stays bounded
    private val lock = Mutex()
    private val waiting = ConcurrentHashMap.newKeySet<() -> Boolean>()

    private val environment by lazy { OrtEnvironment.getEnvironment() }
    private var session: OrtSession? = null

    suspend fun detect(context: Context, image: ByteArray, rtl: Boolean, isOnScreen: () -> Boolean): List<RectF> {
        waiting.add(isOnScreen)
        try {
            while (true) {
                lock.lock()
                if (isOnScreen() || waiting.none { it() }) break
                lock.unlock()
                delay(50)
            }
            try {
                return analyse(context, image, rtl)
            } finally {
                lock.unlock()
            }
        } finally {
            waiting.remove(isOnScreen)
        }
    }

    private suspend fun analyse(context: Context, image: ByteArray, rtl: Boolean): List<RectF> = withContext(Dispatchers.Default) {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(image, 0, image.size, bounds)
        val width = bounds.outWidth
        val height = bounds.outHeight
        if (width <= 0 || height <= 0) return@withContext emptyList()

        var sample = 1
        while (minOf(width, height) / (sample * 2) >= SIZE) sample *= 2
        val options = BitmapFactory.Options().apply {
            inSampleSize = sample
            inPreferredConfig = Bitmap.Config.ARGB_8888
        }
        val bitmap = BitmapFactory.decodeByteArray(image, 0, image.size, options)
            ?: return@withContext emptyList()

        val spread = width.toFloat() / height > 1.15f
        val text = textBlock(bitmap)
        val found = mutableListOf<RectF>()
        try {
            // The model learned single pages, so a double page is analysed half by half
            val halves = if (spread) 2 else 1
            for (i in 0 until halves) {
                ensureActive()
                val partWidth = bitmap.width / halves
                val part = Bitmap.createBitmap(bitmap, i * partWidth, 0, partWidth, bitmap.height)
                run(context, part).forEach {
                    found += RectF((i + it.left) / halves, it.top, (i + it.right) / halves, it.bottom)
                }
                if (part !== bitmap) part.recycle()
            }
        } finally {
            bitmap.recycle()
        }

        val panels = if (spread) PanelOrder.mergeAcrossFold(found) else found
        // Art without boxes is read too: the whole page, or the large areas between panels
        if (text != null && panels.none { it.width() * it.height() >= 0.08f }) {
            listOf(text)
        } else if (panels.isEmpty()) {
            listOf(RectF(0f, 0f, 1f, 1f))
        } else {
            PanelOrder.sort(panels + gaps(panels), spread, rtl)
        }
    }

    /** The text of a plain white or black page, or null if the page has art. */
    private fun textBlock(bitmap: Bitmap): TextBlock? {
        val width = 240
        val height = (width.toLong() * bitmap.height / bitmap.width).toInt().coerceIn(1, 1200)
        val small = Bitmap.createScaledBitmap(bitmap, width, height, true)
        val pixels = IntArray(width * height)
        small.getPixels(pixels, 0, width, 0, 0, width, height)
        if (small !== bitmap) small.recycle()

        val light = IntArray(pixels.size) {
            val p = pixels[it]
            (((p shr 16) and 0xFF) * 3 + ((p shr 8) and 0xFF) * 6 + (p and 0xFF)) / 10
        }
        val border = IntArray(width) { light[it] } + IntArray(width) { light[light.size - 1 - it] }
        border.sort()
        val background = border[border.size / 2]
        if (background in 31..224) return null

        var left = width
        var top = height
        var right = -1
        var bottom = -1
        var marks = 0
        for (i in light.indices) {
            if (kotlin.math.abs(light[i] - background) <= 30) continue
            marks++
            val x = i % width
            val y = i / width
            // Specks and scan edges at the very border are not text
            if (x < 5 || x >= width - 5 || y < 5 || y >= height - 5) continue
            left = minOf(left, x)
            top = minOf(top, y)
            right = maxOf(right, x)
            bottom = maxOf(bottom, y)
        }
        if (right < 0 || marks > light.size * 0.12f) return null

        // A margin around the text, and a limit on how far a few words are enlarged
        val blockWidth = ((right - left + 1f) / width + 0.08f).coerceIn(0.5f, 1f)
        val blockHeight = ((bottom - top + 1f) / height + 0.06f).coerceIn(0.2f, 1f)
        val x = (left + right + 1f) / 2 / width
        val y = (top + bottom + 1f) / 2 / height
        return TextBlock(x - blockWidth / 2, y - blockHeight / 2, x + blockWidth / 2, y + blockHeight / 2)
    }

    private fun gaps(panels: List<RectF>): List<RectF> {
        val found = mutableListOf<RectF>()
        var covered = 0f
        for (panel in panels.sortedBy { it.top }) {
            if (panel.top - covered >= if (covered == 0f) 0.35f else 0.6f) found += RectF(0f, covered, 1f, panel.top)
            covered = maxOf(covered, panel.bottom)
        }
        if (1f - covered >= 0.35f) found += RectF(0f, covered, 1f, 1f)
        return found
    }

    private fun run(context: Context, bitmap: Bitmap): List<RectF> {
        val scaled = Bitmap.createScaledBitmap(bitmap, SIZE, SIZE, true)
        val pixels = IntArray(SIZE * SIZE)
        scaled.getPixels(pixels, 0, SIZE, 0, 0, SIZE, SIZE)
        if (scaled !== bitmap) scaled.recycle()

        val input = ByteBuffer.allocateDirect(12 * pixels.size).order(ByteOrder.nativeOrder()).asFloatBuffer()
        for (shift in intArrayOf(16, 8, 0)) {
            for (pixel in pixels) input.put(((pixel shr shift) and 0xFF).toFloat())
        }
        input.rewind()

        val shape = longArrayOf(1, 3, SIZE.toLong(), SIZE.toLong())
        OnnxTensor.createTensor(environment, input, shape).use { tensor ->
            open(context).run(mapOf("image" to tensor)).use { result ->
                @Suppress("UNCHECKED_CAST")
                val first = (result.get(0).value as Array<Array<FloatArray>>)[0]

                @Suppress("UNCHECKED_CAST")
                val second = (result.get(1).value as Array<Array<FloatArray>>)[0]
                val boxes = if (first[0].size == 4) first else second
                val logits = if (first[0].size == 4) second else first

                return boxes.indices.mapNotNull { i ->
                    val confidence = 1f / (1f + exp(-logits[i][1]))
                    if (confidence < THRESHOLD) return@mapNotNull null
                    val (cx, cy, w, h) = boxes[i]
                    RectF(
                        (cx - w / 2).coerceIn(0f, 1f),
                        (cy - h / 2).coerceIn(0f, 1f),
                        (cx + w / 2).coerceIn(0f, 1f),
                        (cy + h / 2).coerceIn(0f, 1f),
                    )
                }
            }
        }
    }

    private fun open(context: Context): OrtSession {
        session?.let { return it }
        // Loading from a file avoids holding the 60 MB model on the Java heap
        val model = File(context.noBackupFilesDir, MODEL)
        if (!model.exists()) {
            val partial = File(model.path + ".tmp")
            context.assets.open("panels/$MODEL").use { input ->
                partial.outputStream().use { input.copyTo(it) }
            }
            check(partial.renameTo(model)) { "Could not copy the panel model" }
        }
        val options = OrtSession.SessionOptions().apply {
            setIntraOpNumThreads(minOf(4, Runtime.getRuntime().availableProcessors()))
            addConfigEntry("session.intra_op.allow_spinning", "0")
        }
        return environment.createSession(model.path, options).also { session = it }
    }
}

/** Text to be shown whole, never split. */
class TextBlock(left: Float, top: Float, right: Float, bottom: Float) : RectF(left, top, right, bottom)
