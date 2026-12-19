package com.phantom.search

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtLoggingLevel
import ai.onnxruntime.OrtSession
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import java.io.File
import java.nio.FloatBuffer
import java.nio.LongBuffer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * The real [Embedder]: runs MobileCLIP-S0 on-device with ONNX Runtime.
 *
 * Sessions are created once (from the model files in [modelDir]) and
 * reused for every inference — creating the text session takes ~1s, so
 * it must not happen per query. Inference is serialised through one
 * [Mutex]: ORT sessions are thread-safe, but serialising keeps native
 * memory bounded (one in-flight run at a time) and lets a search
 * interleave between indexing images instead of fighting it.
 *
 * Preprocessing (verified against the Python reference implementation):
 * resize the shortest edge to 256, centre-crop 256×256, rescale to
 * [0, 1] — NO mean/std normalisation (this ONNX export was trained
 * without it; normalising makes its outputs explode).
 *
 * Both model graphs output unnormalised vectors, so every embedding is
 * L2-normalised here before it is returned or stored.
 */
class OnnxEmbedder private constructor(
    private val visionSession: OrtSession,
    private val textSession: OrtSession,
    private val tokenizer: ClipTokenizer,
) : Embedder {

    override val embeddingDim: Int = SearchModel.EMBEDDING_DIM

    private val env: OrtEnvironment = OrtEnvironment.getEnvironment()
    private val inferenceLock = Mutex()

    override suspend fun embedImage(jpegBytes: ByteArray): FloatArray =
        withContext(Dispatchers.Default) {
            val chw = preprocess(jpegBytes)
            inferenceLock.withLock {
                val input = OnnxTensor.createTensor(
                    env,
                    FloatBuffer.wrap(chw),
                    longArrayOf(1, 3, SearchModel.IMAGE_SIZE.toLong(), SearchModel.IMAGE_SIZE.toLong()),
                )
                input.use { tensor ->
                    visionSession.run(mapOf("pixel_values" to tensor)).use { result ->
                        val output = result.get(0).value as Array<FloatArray>
                        Similarity.normalize(output[0])
                    }
                }
            }
        }

    override suspend fun embedText(text: String): FloatArray =
        withContext(Dispatchers.Default) {
            val ids = tokenizer.encode(text)
            val longs = LongArray(ids.size) { ids[it].toLong() }
            inferenceLock.withLock {
                val input = OnnxTensor.createTensor(
                    env,
                    LongBuffer.wrap(longs),
                    longArrayOf(1, SearchModel.CONTEXT_LENGTH.toLong()),
                )
                input.use { tensor ->
                    textSession.run(mapOf("input_ids" to tensor)).use { result ->
                        val output = result.get(0).value as Array<FloatArray>
                        Similarity.normalize(output[0])
                    }
                }
            }
        }

    /** Close both ORT sessions. The shared OrtEnvironment is left alone. */
    fun close() {
        visionSession.close()
        textSession.close()
    }

    companion object {
        /**
         * Create an embedder from the verified model files in [modelDir].
         * Blocking (~1s for session creation) — runs on Dispatchers.Default.
         * Throws if any file is missing or a session fails to load; callers
         * report that as a model error with a re-download option.
         */
        suspend fun create(modelDir: File): OnnxEmbedder =
            withContext(Dispatchers.Default) {
                val tokenizerFile = File(modelDir, SearchModel.TOKENIZER_FILE)
                val visionFile = File(modelDir, SearchModel.VISION_FILE)
                val textFile = File(modelDir, SearchModel.TEXT_FILE)
                require(tokenizerFile.exists()) { "Tokenizer missing: ${tokenizerFile.name}" }
                require(visionFile.exists()) { "Vision model missing: ${visionFile.name}" }
                require(textFile.exists()) { "Text model missing: ${textFile.name}" }
                val tokenizer = ClipTokenizer.load(tokenizerFile.readText(Charsets.UTF_8))
                val env = OrtEnvironment.getEnvironment()
                val options = OrtSession.SessionOptions().apply {
                    // 2 intra-op threads: fast enough for a 22 MB model
                    // without hogging the phone during background indexing.
                    setIntraOpNumThreads(2)
                    setInterOpNumThreads(1)
                    setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT)
                    setSessionLogLevel(OrtLoggingLevel.ORT_LOGGING_LEVEL_WARNING)
                }
                options.use {
                    val vision = env.createSession(visionFile.absolutePath, it)
                    val text = env.createSession(textFile.absolutePath, it)
                    OnnxEmbedder(vision, text, tokenizer)
                }
            }

        /**
         * Decode JPEG bytes, resize the shortest edge to 256 (bilinear),
         * centre-crop 256×256, and lay out as CHW float32 in [0, 1].
         */
        internal fun preprocess(jpegBytes: ByteArray): FloatArray {
            val decoded = BitmapFactory.decodeByteArray(jpegBytes, 0, jpegBytes.size)
                ?: throw IllegalArgumentException("Could not decode image bytes")
            val size = SearchModel.IMAGE_SIZE
            val scale = size.toFloat() / minOf(decoded.width, decoded.height)
            val scaledWidth = (decoded.width * scale).toInt().coerceAtLeast(size)
            val scaledHeight = (decoded.height * scale).toInt().coerceAtLeast(size)
            val scaled = Bitmap.createScaledBitmap(decoded, scaledWidth, scaledHeight, true)
            if (scaled != decoded) decoded.recycle()
            val cropped = Bitmap.createBitmap(
                scaled,
                (scaledWidth - size) / 2,
                (scaledHeight - size) / 2,
                size,
                size,
            )
            if (cropped != scaled) scaled.recycle()
            val pixels = IntArray(size * size)
            cropped.getPixels(pixels, 0, size, 0, 0, size, size)
            cropped.recycle()
            val chw = FloatArray(3 * size * size)
            val plane = size * size
            for (i in pixels.indices) {
                val pixel = pixels[i]
                chw[i] = ((pixel shr 16) and 0xFF) / 255f
                chw[plane + i] = ((pixel shr 8) and 0xFF) / 255f
                chw[2 * plane + i] = (pixel and 0xFF) / 255f
            }
            return chw
        }
    }
}
