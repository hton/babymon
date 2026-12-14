package app.babymon.desktop

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import ai.onnxruntime.TensorInfo
import app.babymon.tv.core.Config
import app.babymon.tv.core.Detection
import app.babymon.tv.core.GridMask
import app.babymon.tv.core.Mode
import app.babymon.tv.core.Monitor
import app.babymon.tv.core.Yolo
import app.babymon.tv.core.monoMs
import java.awt.BasicStroke
import java.awt.Color
import java.awt.Font
import java.awt.Graphics2D
import java.awt.RenderingHints
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import java.nio.FloatBuffer
import javax.imageio.IIOImage
import javax.imageio.ImageIO
import javax.imageio.ImageWriteParam

/** YOLO11n (ONNX Runtime) — та же модель и обработка, что на ТВ. */
class YoloDetector(threads: Int = 2) : AutoCloseable {
    private val env = OrtEnvironment.getEnvironment().also { runCatching { it.setTelemetry(false) } }
    private val session: OrtSession
    private val inputName: String
    private val size: Int
    private val input: FloatBuffer
    @Volatile var lastMs = 0L; private set

    init {
        val bytes = YoloDetector::class.java.getResourceAsStream("/$MODEL")!!.use { it.readBytes() }
        val opts = OrtSession.SessionOptions().apply {
            setIntraOpNumThreads(threads)
            setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT)
        }
        session = env.createSession(bytes, opts)
        inputName = session.inputNames.first()
        size = ((session.inputInfo[inputName]?.info as? TensorInfo)?.shape?.getOrNull(2)?.toInt() ?: 416)
        input = FloatBuffer.allocate(3 * size * size)
    }

    @Synchronized
    fun detect(rgba: ByteArray, w: Int, h: Int, conf: Float): List<Detection> {
        val t0 = monoMs()
        val lb = Yolo.preprocess(rgba, w, h, size, input)
        OnnxTensor.createTensor(env, input, longArrayOf(1, 3, size.toLong(), size.toLong())).use { tensor ->
            session.run(mapOf(inputName to tensor)).use { res ->
                val out = res.get(0) as OnnxTensor
                val n = out.info.shape[2].toInt()
                val fb = out.floatBuffer
                val arr = FloatArray(fb.remaining()); fb.get(arr)
                val dets = Yolo.postprocess(arr, n, lb, w, h, conf)
                lastMs = monoMs() - t0
                return dets
            }
        }
    }

    override fun close() { session.close() }

    companion object { const val MODEL = "yolo11n-416.onnx" }
}

/** Кадр с разметкой (как на ТВ): красное — движение малыша, серое — исключённое, жёлтое/красное — зоны, рамки YOLO. */
object Annotator {
    fun rgbaToImage(rgba: ByteArray, w: Int, h: Int): BufferedImage {
        val img = BufferedImage(w, h, BufferedImage.TYPE_INT_RGB)
        val px = IntArray(w * h)
        for (i in px.indices) {
            val o = i * 4
            px[i] = (rgba[o].toInt() and 0xff shl 16) or (rgba[o + 1].toInt() and 0xff shl 8) or (rgba[o + 2].toInt() and 0xff)
        }
        img.setRGB(0, 0, w, h, px, 0, w)
        return img
    }

    fun image(s: Monitor.FrameSnapshot, cfg: Config, activeSec: Double, annotate: Boolean = true): BufferedImage {
        val img = rgbaToImage(s.rgba, s.w, s.h)
        if (!annotate) return img
        val g = img.createGraphics()
        g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
        if (s.babyMask != null && s.excludedMask != null) {
            val m = BufferedImage(s.mw, s.mh, BufferedImage.TYPE_INT_ARGB)
            for (i in 0 until s.mw * s.mh) m.setRGB(i % s.mw, i / s.mw, when {
                s.babyMask[i].toInt() != 0 -> 0x99FF2020.toInt()
                s.excludedMask[i].toInt() != 0 -> 0x80A0A0A0.toInt()
                else -> 0
            })
            g.drawImage(m, 0, 0, s.w, s.h, null)
        }
        if (cfg.mode == Mode.SAFE) drawGrid(g, s.w, s.h, cfg.zones, Color(0xFF, 0x30, 0x30, 0x40), Color(0xFF, 0x30, 0x30, 0xE0))
        else drawGrid(g, s.w, s.h, cfg.zones, Color(0xFF, 0xD0, 0x00, 0x30), Color(0xFF, 0xD0, 0x00, 0xC0))
        drawGrid(g, s.w, s.h, cfg.ignore, Color(0x80, 0x80, 0x80, 0x40), Color(0xA0, 0xA0, 0xA0, 0xA0))
        g.font = Font(Font.SANS_SERIF, Font.BOLD, 13)
        g.stroke = BasicStroke(2f)
        fun box(d: Detection, c: Color, label: String) {
            g.color = c
            g.drawRect(d.x1.toInt(), d.y1.toInt(), (d.x2 - d.x1).toInt(), (d.y2 - d.y1).toInt())
            g.drawString("$label ${"%.2f".format(d.conf)}", d.x1 + 2, maxOf(14f, d.y1 - 3))
        }
        s.objects.adults.forEach { box(it, Color.GREEN, "взрослый") }
        s.objects.animals.forEach { box(it, Color.GREEN, if (it.label == "cat") "кошка" else it.label) }
        s.objects.babies.forEach { box(it, Color.RED, "малыш?") }
        g.color = Color(0xFF, 0x30, 0x30)
        g.fillRect(0, s.h - 5, (s.w * (activeSec / cfg.activeSec).coerceIn(0.0, 1.0)).toInt(), 5)
        val text = "малыш %.2f%%   активность %.1f/%.0f с".format(s.babyRatio * 100, activeSec, cfg.activeSec)
        g.color = Color.BLACK; g.drawString(text, 7, s.h - 9)
        g.color = Color.WHITE; g.drawString(text, 6, s.h - 10)
        g.dispose()
        return img
    }

    fun drawGrid(g: Graphics2D, w: Int, h: Int, m: GridMask, fill: Color, edge: Color) {
        if (!m.any()) return
        val cw = w.toFloat() / m.cols; val ch = h.toFloat() / m.rows
        val oldStroke = g.stroke
        g.stroke = BasicStroke(2f)
        for (r in 0 until m.rows) for (c in 0 until m.cols) {
            if (!m[c, r]) continue
            val x = (c * cw).toInt(); val y = (r * ch).toInt()
            val x2 = ((c + 1) * cw).toInt(); val y2 = ((r + 1) * ch).toInt()
            g.color = fill; g.fillRect(x, y, x2 - x, y2 - y)
            g.color = edge
            if (r == 0 || !m[c, r - 1]) g.drawLine(x, y, x2, y)
            if (r == m.rows - 1 || !m[c, r + 1]) g.drawLine(x, y2, x2, y2)
            if (c == 0 || !m[c - 1, r]) g.drawLine(x, y, x, y2)
            if (c == m.cols - 1 || !m[c + 1, r]) g.drawLine(x2, y, x2, y2)
        }
        g.stroke = oldStroke
    }

    fun jpeg(img: BufferedImage, quality: Float = 0.85f): ByteArray {
        val out = ByteArrayOutputStream()
        val w = ImageIO.getImageWritersByFormatName("jpg").next()
        ImageIO.createImageOutputStream(out).use { ios ->
            w.output = ios
            val p = w.defaultWriteParam.apply { compressionMode = ImageWriteParam.MODE_EXPLICIT; compressionQuality = quality }
            w.write(null, IIOImage(img, null, null), p)
        }
        w.dispose()
        return out.toByteArray()
    }
}
