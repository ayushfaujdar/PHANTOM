package com.phantom.search

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Test

/** JVM unit tests for the vector math behind Smart Search. */
class SimilarityTest {

    @Test
    fun `cosine similarity of identical vectors is 1`() {
        val a = floatArrayOf(1f, 2f, 3f)
        assertEquals(1f, Similarity.cosine(a, a), 0.0001f)
    }

    @Test
    fun `cosine similarity of orthogonal vectors is 0`() {
        assertEquals(
            0f,
            Similarity.cosine(floatArrayOf(1f, 0f), floatArrayOf(0f, 1f)),
            0.0001f,
        )
    }

    @Test
    fun `cosine similarity of opposite vectors is minus 1`() {
        assertEquals(
            -1f,
            Similarity.cosine(floatArrayOf(1f, 2f), floatArrayOf(-1f, -2f)),
            0.0001f,
        )
    }

    @Test
    fun `dot equals cosine for normalised vectors`() {
        val a = Similarity.normalize(floatArrayOf(3f, 4f))
        val b = Similarity.normalize(floatArrayOf(1f, 1f))
        assertEquals(Similarity.cosine(a, b), Similarity.dot(a, b), 0.0001f)
    }

    @Test
    fun `normalize produces a unit vector`() {
        val normalized = Similarity.normalize(floatArrayOf(3f, 4f))
        assertEquals(0.6f, normalized[0], 0.0001f)
        assertEquals(0.8f, normalized[1], 0.0001f)
    }

    @Test
    fun `byte round-trip preserves the vector`() {
        val original = FloatArray(512) { (it % 17 - 8).toFloat() / 8f }
        val bytes = Similarity.toBytes(original)
        assertEquals(512 * 4, bytes.size)
        assertArrayEquals(original, Similarity.fromBytes(bytes), 0.0f)
    }
}
