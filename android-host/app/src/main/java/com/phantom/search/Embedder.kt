package com.phantom.search

/**
 * Embeds images and text into the shared 512-dimensional MobileCLIP
 * space. Implementations must return L2-normalised vectors so cosine
 * similarity is a plain dot product.
 *
 * The interface takes JPEG bytes (not Bitmap) so it stays unit-testable
 * on the JVM: the real implementation decodes with BitmapFactory, the
 * test fake ignores the bytes and returns preset vectors. Same pattern
 * as [com.phantom.media.MediaRepository] — interface + Android impl +
 * fake for tests.
 *
 * All calls are suspending and run inference on a background dispatcher;
 * they must never be called on a Ktor server thread directly (callers
 * dispatch through [kotlinx.coroutines.Dispatchers.Default] or the
 * indexer's own scope).
 */
interface Embedder {
    /** Embedding dimension (512 for MobileCLIP-S0). */
    val embeddingDim: Int

    /**
     * Embed an image. Callers pass the 512px thumbnail JPEG from
     * MediaStore — one code path for images and videos (videos are
     * indexed by their thumbnail frame), low memory, and no accuracy
     * loss since the model input is 256×256 anyway.
     */
    suspend fun embedImage(jpegBytes: ByteArray): FloatArray

    /** Embed a text query (tokenized with [ClipTokenizer], max 77 tokens). */
    suspend fun embedText(text: String): FloatArray
}

/**
 * Cosine similarity and float-vector serialisation helpers (pure
 * functions, JVM-testable).
 */
object Similarity {
    /** Cosine similarity of two equal-length vectors. */
    fun cosine(a: FloatArray, b: FloatArray): Float {
        require(a.size == b.size) { "Vector dimensions differ: ${a.size} vs ${b.size}" }
        var dot = 0f
        var normA = 0f
        var normB = 0f
        for (i in a.indices) {
            dot += a[i] * b[i]
            normA += a[i] * a[i]
            normB += b[i] * b[i]
        }
        val denom = kotlin.math.sqrt(normA) * kotlin.math.sqrt(normB)
        return if (denom == 0f) 0f else dot / denom
    }

    /** Dot product — equal to cosine similarity for L2-normalised vectors. */
    fun dot(a: FloatArray, b: FloatArray): Float {
        require(a.size == b.size) { "Vector dimensions differ: ${a.size} vs ${b.size}" }
        var sum = 0f
        for (i in a.indices) sum += a[i] * b[i]
        return sum
    }

    /** L2-normalise a vector in place (returns the same array for chaining). */
    fun normalize(vector: FloatArray): FloatArray {
        var sum = 0f
        for (v in vector) sum += v * v
        val norm = kotlin.math.sqrt(sum)
        if (norm == 0f) return vector
        for (i in vector.indices) vector[i] /= norm
        return vector
    }

    /** Serialise a float vector to little-endian bytes for the Room BLOB column. */
    fun toBytes(vector: FloatArray): ByteArray {
        val buffer = java.nio.ByteBuffer.allocate(vector.size * 4)
            .order(java.nio.ByteOrder.LITTLE_ENDIAN)
        buffer.asFloatBuffer().put(vector)
        return buffer.array()
    }

    /** Deserialise a float vector from little-endian bytes. */
    fun fromBytes(bytes: ByteArray): FloatArray {
        require(bytes.size % 4 == 0) { "Embedding blob size ${bytes.size} is not a multiple of 4" }
        val buffer = java.nio.ByteBuffer.wrap(bytes).order(java.nio.ByteOrder.LITTLE_ENDIAN)
        val out = FloatArray(bytes.size / 4)
        buffer.asFloatBuffer().get(out)
        return out
    }
}
