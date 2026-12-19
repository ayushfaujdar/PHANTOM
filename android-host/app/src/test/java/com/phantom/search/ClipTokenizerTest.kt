package com.phantom.search

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * JVM unit tests for the CLIP BPE tokenizer, against the REAL
 * tokenizer.json (shipped as a test resource). The expected token ids
 * were computed with the reference Hugging Face `tokenizers` Python
 * library from the same file — if the Kotlin implementation drifts,
 * these tests catch it.
 */
class ClipTokenizerTest {

    private fun loadTokenizer(): ClipTokenizer {
        val text = javaClass.classLoader
            .getResourceAsStream("mobileclip_tokenizer.json")!!
            .bufferedReader(Charsets.UTF_8).readText()
        return ClipTokenizer.load(text)
    }

    /** Drop the zero padding: everything up to and including EOS. */
    private fun trimmed(ids: IntArray): List<Int> {
        val eosIndex = ids.indexOf(ClipTokenizer.EOS_ID)
        require(eosIndex >= 0) { "No EOS token in $ids" }
        return ids.take(eosIndex + 1)
    }

    @Test
    fun `tokenizes plain descriptions`() {
        val tokenizer = loadTokenizer()
        assertEquals(
            listOf(49406, 320, 1125, 539, 320, 2117, 49407),
            trimmed(tokenizer.encode("a photo of a beach")),
        )
        assertEquals(
            listOf(49406, 1166, 2972, 593, 15472, 49407),
            trimmed(tokenizer.encode("birthday cake with candles")),
        )
        assertEquals(
            listOf(49406, 12646, 539, 320, 3231, 4500, 49407),
            trimmed(tokenizer.encode("screenshot of a train ticket")),
        )
        assertEquals(
            listOf(49406, 18218, 3073, 536, 930, 49407),
            trimmed(tokenizer.encode("Diwali lights at night")),
        )
        assertEquals(
            listOf(49406, 1929, 1629, 530, 320, 1452, 49407),
            trimmed(tokenizer.encode("dog playing in a park")),
        )
    }

    @Test
    fun `tokenizes contractions digits and punctuation`() {
        val tokenizer = loadTokenizer()
        // "don't" splits into "don" + "'t" (the CLIP split regex).
        assertEquals(
            listOf(49406, 847, 713, 1691, 49407),
            trimmed(tokenizer.encode("don't stop")),
        )
        // Digits are single tokens (the regex matches one digit at a time).
        assertEquals(
            listOf(49406, 3306, 272, 273, 274, 1002, 49407),
            trimmed(tokenizer.encode("hello123 world")),
        )
        assertEquals(
            listOf(49406, 686, 2705, 256, 49407),
            trimmed(tokenizer.encode("New York!")),
        )
        assertEquals(
            listOf(49406, 272, 271, 3989, 267, 273, 3255, 269, 49407),
            trimmed(tokenizer.encode("10 cats, 2 dogs.")),
        )
    }

    @Test
    fun `tokenizes non-ascii text via byte-level encoding`() {
        val tokenizer = loadTokenizer()
        // 'é' is UTF-8 bytes C3 A9, which map to 'Ã' '©' in the
        // byte-level alphabet — the tokenizer must reproduce that.
        assertEquals(
            listOf(49406, 15304, 2566, 572, 585, 49407),
            trimmed(tokenizer.encode("café au lait")),
        )
    }

    @Test
    fun `empty text is just BOS and EOS`() {
        val tokenizer = loadTokenizer()
        assertEquals(
            listOf(49406, 49407),
            trimmed(tokenizer.encode("")),
        )
    }

    @Test
    fun `output is always 77 tokens, zero-padded`() {
        val tokenizer = loadTokenizer()
        val ids = tokenizer.encode("a b c")
        assertEquals(77, ids.size)
        assertEquals(
            listOf(49406, 320, 321, 322, 49407),
            trimmed(ids),
        )
        // Everything after EOS is padding.
        assertArrayEquals(IntArray(77 - 5), ids.copyOfRange(5, 77))
    }

    @Test
    fun `long input truncates to 77 tokens`() {
        val tokenizer = loadTokenizer()
        val longText = ("word ".repeat(100)).trim()
        val ids = tokenizer.encode(longText)
        assertEquals(77, ids.size)
        assertEquals(49406, ids[0])
        // The last slot is EOS (content truncated to 75 tokens).
        assertEquals(49407, ids[76])
    }

    @Test
    fun `lowercase and whitespace normalisation match the reference`() {
        val tokenizer = loadTokenizer()
        // Uppercase input and extra whitespace normalise to the same ids.
        assertArrayEquals(
            tokenizer.encode("a photo of a beach"),
            tokenizer.encode("  A   PHOTO of  a Beach "),
        )
    }
}
