package com.dls.autopilot.vision

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import org.tensorflow.lite.DataType
import org.tensorflow.lite.Interpreter
import java.io.FileInputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.channels.FileChannel
import kotlin.math.max
import kotlin.math.min

data class YoloDetection(
    val classId: Int, // 0=ball, 1=ally, 2=opponent, 3=gk
    val confidence: Float,
    val centerX: Float,
    val centerY: Float,
    val width: Float,
    val height: Float
)

/**
 * Lightweight TensorFlow Lite YOLOv8-nano detector for DLS entities.
 * Supports both INT8 quantized (dls_yolov8n_int8.tflite) and FP32 models,
 * reuses buffers to avoid GC churn, and rejects crowd/ad-board/pitch-marking
 * false positives on ball detections.
 */
class YoloObjectDetector(context: Context) {

    companion object {
        private const val MODEL_FILE = "dls_yolov8n_int8.tflite"
        private const val FALLBACK_FP32_MODEL = "dls_yolov8n.tflite"
        private const val INPUT_SIZE = 320
        private const val CONF_THRESHOLD = 0.42f
        private const val BALL_CONF_THRESHOLD = 0.36f
        private const val IOU_THRESHOLD = 0.45f
    }

    private var interpreter: Interpreter? = null
    private var inputIsUint8 = false
    private var inputScale = 1f / 255f
    private var inputZeroPoint = 0
    private var outChannels = 8
    private var outAnchors = 2100

    private val pixelBuffer = IntArray(INPUT_SIZE * INPUT_SIZE)
    private var inputBuffer: ByteBuffer =
        ByteBuffer.allocateDirect(4 * INPUT_SIZE * INPUT_SIZE * 3).order(ByteOrder.nativeOrder())
    private var outputBuffer: Array<Array<FloatArray>>? = null
    private var outputByteBuffer: ByteBuffer? = null
    private var outputIsUint8 = false
    private var outputScale = 1f
    private var outputZeroPoint = 0

    val isReady: Boolean
        get() = interpreter != null

    init {
        val modelAsset = listOf(MODEL_FILE, FALLBACK_FP32_MODEL).firstOrNull { assetExists(context, it) }
        if (modelAsset != null) {
            try {
                val afd = context.assets.openFd(modelAsset)
                val fis = FileInputStream(afd.fileDescriptor)
                val mapped = fis.channel.map(FileChannel.MapMode.READ_ONLY, afd.startOffset, afd.declaredLength)
                val opts = Interpreter.Options().apply { setNumThreads(2) }
                val interp = Interpreter(mapped, opts)

                val inTensor = interp.getInputTensor(0)
                inputIsUint8 = inTensor.dataType() == DataType.UINT8 || inTensor.dataType() == DataType.INT8
                if (inputIsUint8) {
                    val qp = inTensor.quantizationParams()
                    inputScale = if (qp.scale > 0f) qp.scale else (1f / 255f)
                    inputZeroPoint = qp.zeroPoint
                    inputBuffer = ByteBuffer.allocateDirect(INPUT_SIZE * INPUT_SIZE * 3).order(ByteOrder.nativeOrder())
                }

                val outTensor = interp.getOutputTensor(0)
                val outShape = outTensor.shape()
                if (outShape.size == 3) {
                    outChannels = outShape[1]
                    outAnchors = outShape[2]
                }
                outputIsUint8 = outTensor.dataType() == DataType.UINT8 || outTensor.dataType() == DataType.INT8
                if (outputIsUint8) {
                    val qp = outTensor.quantizationParams()
                    outputScale = if (qp.scale > 0f) qp.scale else 1f
                    outputZeroPoint = qp.zeroPoint
                    outputByteBuffer = ByteBuffer.allocateDirect(outChannels * outAnchors).order(ByteOrder.nativeOrder())
                } else {
                    outputBuffer = Array(1) { Array(outChannels) { FloatArray(outAnchors) } }
                }

                interpreter = interp
                fis.close()
            } catch (_: Exception) {
                interpreter = null
            }
        }
    }

    private fun assetExists(context: Context, name: String): Boolean {
        return try {
            context.assets.openFd(name).close()
            true
        } catch (_: Exception) {
            false
        }
    }

    fun detect(bitmap: Bitmap): List<YoloDetection> {
        val tflite = interpreter ?: return emptyList()
        val resized = Bitmap.createScaledBitmap(bitmap, INPUT_SIZE, INPUT_SIZE, true)
        resized.getPixels(pixelBuffer, 0, INPUT_SIZE, 0, 0, INPUT_SIZE, INPUT_SIZE)
        if (resized != bitmap) resized.recycle()

        inputBuffer.rewind()
        if (inputIsUint8) {
            for (px in pixelBuffer) {
                inputBuffer.put(Color.red(px).coerceIn(0, 255).toByte())
                inputBuffer.put(Color.green(px).coerceIn(0, 255).toByte())
                inputBuffer.put(Color.blue(px).coerceIn(0, 255).toByte())
            }
        } else {
            for (px in pixelBuffer) {
                inputBuffer.putFloat(Color.red(px) / 255.0f)
                inputBuffer.putFloat(Color.green(px) / 255.0f)
                inputBuffer.putFloat(Color.blue(px) / 255.0f)
            }
        }

        val raw = mutableListOf<YoloDetection>()
        val numClasses = (outChannels - 4).coerceAtLeast(1)

        if (outputIsUint8 && outputByteBuffer != null) {
            val ob = outputByteBuffer!!
            ob.rewind()
            tflite.run(inputBuffer, ob)
            ob.rewind()
            val bytes = ByteArray(outChannels * outAnchors)
            ob.get(bytes)

            fun readVal(ch: Int, anchor: Int): Float {
                val rawByte = bytes[ch * outAnchors + anchor].toInt() and 0xFF
                return (rawByte - outputZeroPoint) * outputScale
            }

            for (a in 0 until outAnchors) {
                var bestClass = 0
                var bestScore = 0f
                for (c in 0 until numClasses) {
                    val s = readVal(4 + c, a)
                    if (s > bestScore) {
                        bestScore = s
                        bestClass = c
                    }
                }
                val thresh = if (bestClass == 0) BALL_CONF_THRESHOLD else CONF_THRESHOLD
                if (bestScore >= thresh) {
                    val det = buildDetection(
                        bestClass, bestScore,
                        readVal(0, a), readVal(1, a), readVal(2, a), readVal(3, a)
                    )
                    if (bestClass != 0 || isValidBallBox(det)) raw.add(det)
                }
            }
        } else {
            val outArr = outputBuffer ?: return emptyList()
            tflite.run(inputBuffer, outArr)

            for (a in 0 until outAnchors) {
                var bestClass = 0
                var bestScore = 0f
                for (c in 0 until numClasses) {
                    val s = outArr[0][4 + c][a]
                    if (s > bestScore) {
                        bestScore = s
                        bestClass = c
                    }
                }
                val thresh = if (bestClass == 0) BALL_CONF_THRESHOLD else CONF_THRESHOLD
                if (bestScore >= thresh) {
                    val det = buildDetection(
                        bestClass, bestScore,
                        outArr[0][0][a], outArr[0][1][a], outArr[0][2][a], outArr[0][3][a]
                    )
                    if (bestClass != 0 || isValidBallBox(det)) raw.add(det)
                }
            }
        }

        return applyNms(raw)
    }

    private fun buildDetection(
        classId: Int,
        confidence: Float,
        x: Float,
        y: Float,
        w: Float,
        h: Float
    ): YoloDetection {
        // Support both pixel-scaled [0..INPUT_SIZE] and pre-normalized [0..1] YOLOv8 exports
        val scale = if (x > 1.5f || y > 1.5f || w > 1.5f || h > 1.5f) 1f / INPUT_SIZE else 1f
        return YoloDetection(
            classId = classId,
            confidence = confidence.coerceIn(0f, 1f),
            centerX = (x * scale).coerceIn(0f, 1f),
            centerY = (y * scale).coerceIn(0f, 1f),
            width = (w * scale).coerceIn(0f, 1f),
            height = (h * scale).coerceIn(0f, 1f)
        )
    }

    /**
     * Rejects false-positive ball detections from stadium crowd, ad boards,
     * touch-control icons, or elongated white pitch lines.
     */
    fun isValidBallBox(det: YoloDetection): Boolean {
        if (det.classId != 0) return false
        // Exclude top crowd/scoreboard strip & very bottom edge
        if (det.centerY < 0.12f || det.centerY > 0.92f) return false
        // Exclude joystick / A-B-C touch HUD corners
        if ((det.centerX < 0.24f && det.centerY > 0.54f) || (det.centerX > 0.74f && det.centerY > 0.52f)) return false
        // Ball bounding box must be compact and roughly circular (reject elongated pitch lines / kits)
        if (det.width < 0.008f || det.height < 0.008f) return false
        if (det.width > 0.090f || det.height > 0.120f) return false
        val aspect = det.width / det.height.coerceAtLeast(0.001f)
        return aspect in 0.50f..1.85f
    }

    private fun applyNms(boxes: List<YoloDetection>): List<YoloDetection> {
        val sorted = boxes.sortedByDescending { it.confidence }.toMutableList()
        val kept = mutableListOf<YoloDetection>()
        while (sorted.isNotEmpty()) {
            val head = sorted.removeAt(0)
            kept.add(head)
            sorted.removeAll { iou(head, it) > IOU_THRESHOLD && it.classId == head.classId }
        }
        return kept
    }

    private fun iou(a: YoloDetection, b: YoloDetection): Float {
        val aL = a.centerX - a.width / 2f
        val aR = a.centerX + a.width / 2f
        val aT = a.centerY - a.height / 2f
        val aB = a.centerY + a.height / 2f

        val bL = b.centerX - b.width / 2f
        val bR = b.centerX + b.width / 2f
        val bT = b.centerY - b.height / 2f
        val bB = b.centerY + b.height / 2f

        val interW = max(0f, min(aR, bR) - max(aL, bL))
        val interH = max(0f, min(aB, bB) - max(aT, bT))
        val inter = interW * interH
        val union = a.width * a.height + b.width * b.height - inter
        return if (union > 0f) inter / union else 0f
    }

    fun close() {
        interpreter?.close()
        interpreter = null
    }
}
