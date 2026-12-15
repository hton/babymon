package app.babymon.tv.android

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import android.content.Context
import app.babymon.tv.core.Detection
import app.babymon.tv.core.Yolo
import java.nio.FloatBuffer

/** YOLO26n через ONNX Runtime (CPU, XNNPACK недоступен на всех ARMv7 — используем стандартный провайдер). */
// 2 потока из 4 ядер Mi Box: ответ ~0,7 с вместо ~1,2 с (замер 16.12), два ядра остаются видео и системе
class YoloDetector(ctx: Context, threads: Int = 2) : AutoCloseable {
    private val env = OrtEnvironment.getEnvironment().also { runCatching { it.setTelemetry(false) } }
    private val session: OrtSession
    private val inputName: String
    private val size: Int
    private val input: FloatBuffer
    @Volatile var lastMs = 0L; private set

    init {
        // YOLO26n, вход 416: на Mi Box ~1,34 с против 1,54 с у YOLO11n-416; int8 там медленнее — не используем
        val bytes = ctx.assets.open(MODEL).use { it.readBytes() }
        val opts = OrtSession.SessionOptions().apply {
            setIntraOpNumThreads(threads)
            setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT)
        }
        session = env.createSession(bytes, opts)
        inputName = session.inputNames.first()
        size = ((session.inputInfo[inputName]?.info as? ai.onnxruntime.TensorInfo)?.shape?.getOrNull(2)?.toInt() ?: 416)
        input = FloatBuffer.allocate(3 * size * size)
    }

    @Synchronized
    fun detect(rgba: ByteArray, w: Int, h: Int, conf: Float): List<Detection> {
        val t0 = android.os.SystemClock.elapsedRealtime()
        val lb = Yolo.preprocess(rgba, w, h, size, input)
        OnnxTensor.createTensor(env, input, longArrayOf(1, 3, size.toLong(), size.toLong())).use { tensor ->
            session.run(mapOf(inputName to tensor)).use { res ->
                val out = (res.get(0) as OnnxTensor)
                val shape = out.info.shape            // [1, 84, N]
                val n = shape[2].toInt()
                val fb = out.floatBuffer
                val arr = FloatArray(fb.remaining()); fb.get(arr)
                val dets = Yolo.postprocess(arr, n, lb, w, h, conf)
                lastMs = android.os.SystemClock.elapsedRealtime() - t0
                return dets
            }
        }
    }

    override fun close() { session.close() }

    companion object { const val MODEL = "yolo26n-416.onnx" }
}
