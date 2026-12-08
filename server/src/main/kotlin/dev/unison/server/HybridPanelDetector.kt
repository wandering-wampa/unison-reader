package dev.unison.server

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtException
import ai.onnxruntime.OrtSession
import java.awt.Color
import java.awt.RenderingHints
import java.awt.image.BufferedImage
import java.io.File
import java.nio.FloatBuffer
import java.security.MessageDigest
import kotlin.math.roundToInt
import org.slf4j.LoggerFactory

/** The gutter pass is authoritative on clear layouts. The second pass only proposes stops for difficult pages. */
internal class HybridPanelDetector private constructor(private val session: OrtSession) : AutoCloseable {
    fun detect(bytes: ByteArray): PanelPage {
        val decoded = PanelDetector.decode(bytes)
        val first = PanelDetector.analyse(decoded)
        if (decoded.rgb == null || decoded.w < 120 || decoded.h < 120 || !needsSecondPass(first.panels)) return first
        return try { secondPass(decoded, first) } catch (e: OrtException) {
            log.warn("Panel inference failed; using gutter result", e)
            first
        }
    }

    // Downloads may analyse pages alongside the background worker. Bound native inference and its temporary buffers.
    @Synchronized private fun secondPass(page: PanelDetector.Decoded, first: PanelPage): PanelPage {
        val scale = SIZE.toDouble() / maxOf(page.w, page.h)
        val w = (page.w * scale).roundToInt().coerceAtLeast(1)
        val h = (page.h * scale).roundToInt().coerceAtLeast(1)
        val left = (SIZE - w) / 2
        val top = (SIZE - h) / 2
        val source = BufferedImage(page.w, page.h, BufferedImage.TYPE_INT_RGB)
        source.setRGB(0, 0, page.w, page.h, page.rgb, 0, page.w)
        val square = BufferedImage(SIZE, SIZE, BufferedImage.TYPE_INT_RGB)
        val g = square.createGraphics()
        try {
            g.color = Color(114, 114, 114)
            g.fillRect(0, 0, SIZE, SIZE)
            g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR)
            g.drawImage(source, left, top, w, h, null)
        } finally { g.dispose() }
        val rgb = square.getRGB(0, 0, SIZE, SIZE, null, 0, SIZE)
        val input = FloatArray(3 * rgb.size)
        for ((i, pixel) in rgb.withIndex()) {
            input[i] = ((pixel ushr 16) and 255) / 255f
            input[i + rgb.size] = ((pixel ushr 8) and 255) / 255f
            input[i + 2 * rgb.size] = (pixel and 255) / 255f
        }
        val selected = OnnxTensor.createTensor(OrtEnvironment.getEnvironment(), FloatBuffer.wrap(input), longArrayOf(1, 3, SIZE.toLong(), SIZE.toLong())).use { tensor ->
            session.run(mapOf(session.inputNames.single() to tensor)).use { result ->
                @Suppress("UNCHECKED_CAST")
                val output = (result[0].value as Array<Array<FloatArray>>).single()
                select(output, w, h, left, top)
            }
        }
        if (selected.size !in 2..16) return first
        val ordered = PanelOrder.order(selected.map { it.first }, rtl = false, wide = page.width > page.height)
        return PanelPage(page.width, page.height, ordered, selected.minOf { it.second }.toDouble(), "")
    }

    override fun close() = session.close()

    companion object {
        const val VERSION = 2
        const val FILE = "inkwell-panels-v1.onnx"
        private const val SIZE = 640
        private const val SHA256 = "f240e1296efd048126b26ea4ffeddc97d7c3aa667a37e3127c2aFC6d5e9b9578"
        private val log = LoggerFactory.getLogger("Comics")

        fun open(file: File): HybridPanelDetector? {
            if (!file.isFile) return null
            return try {
                require(file.length() == 12256396L)
                val bytes = file.readBytes()
                require(java.util.HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes)).equals(SHA256, ignoreCase = true))
                val session = OrtSession.SessionOptions().use { options ->
                    options.setIntraOpNumThreads(2)
                    OrtEnvironment.getEnvironment().createSession(bytes, options)
                }
                log.info("Automatic comic panel fallback ready (version {})", VERSION)
                HybridPanelDetector(session)
            } catch (e: Exception) {
                log.warn("Comic panel model could not be loaded; using gutter detector", e)
                null
            }
        }

        internal fun needsSecondPass(rectangles: List<PanelRect>) = rectangles.isEmpty() ||
            rectangles.any { it.w < .10 || it.h < .06 || it.w * it.h < .025 }

        internal fun select(output: Array<FloatArray>, w: Int, h: Int, left: Int, top: Int): List<Pair<PanelRect, Float>> {
            val hits = ArrayList<Pair<PanelRect, Float>>()
            for (i in output[4].indices.filter { output[4][it] >= .50f }.sortedByDescending { output[4][it] }) {
                val bw = output[2][i].toDouble()
                val bh = output[3][i].toDouble()
                if (bw <= 0 || bh <= 0) continue
                val cx = output[0][i] - left
                val cy = output[1][i] - top
                val x = ((cx - bw / 2) / w).coerceIn(0.0, 1.0)
                val y = ((cy - bh / 2) / h).coerceIn(0.0, 1.0)
                val width = ((cx + bw / 2) / w).coerceIn(0.0, 1.0) - x
                val height = ((cy + bh / 2) / h).coerceIn(0.0, 1.0) - y
                if (minOf(width, height) < .045 || width * height * w * h < .65 * bw * bh) continue
                val rect = PanelRect(x, y, width, height)
                if (hits.none { overlap(it.first, rect) > .45 }) hits.add(rect to output[4][i])
            }
            return hits
        }

        private fun overlap(a: PanelRect, b: PanelRect): Double {
            val w = (minOf(a.x + a.w, b.x + b.w) - maxOf(a.x, b.x)).coerceAtLeast(0.0)
            val h = (minOf(a.y + a.h, b.y + b.h) - maxOf(a.y, b.y)).coerceAtLeast(0.0)
            val intersection = w * h
            return intersection / (a.w * a.h + b.w * b.h - intersection)
        }
    }
}
