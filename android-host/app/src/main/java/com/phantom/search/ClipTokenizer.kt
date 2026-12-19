package com.phantom.search

import java.text.Normalizer
import java.util.Locale
import java.util.regex.Pattern
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/**
 * The CLIP byte-level BPE tokenizer for MobileCLIP-S0, implemented in
 * pure Kotlin (no native tokenizer library — keeping the app light).
 *
 * This mirrors the Hugging Face `tokenizers` pipeline for
 * Xenova/mobileclip_s0 exactly:
 * 1. Normalise: NFC → collapse `\s+` to a single space → lowercase.
 * 2. Pre-tokenise with the CLIP split regex (contractions, letter runs,
 *    single digits, punctuation runs).
 * 3. Byte-level encode each word (GPT-2 bytes_to_unicode), append the
 *    `</w>` end-of-word suffix to the last symbol, then BPE-merge by
 *    rank until no pair is in the merge table.
 * 4. Add BOS (49406) + EOS (49407), truncate the content to 75 tokens,
 *    pad with 0 to [SearchModel.CONTEXT_LENGTH] (77).
 *
 * The implementation is verified against the reference `tokenizers`
 * library in [ClipTokenizerTest] (test vectors computed from the real
 * tokenizer.json, shipped as a test resource).
 */
class ClipTokenizer private constructor(
    private val vocab: Map<String, Int>,
    private val merges: Map<Pair<String, String>, Int>,
) {

    /** Tokenize [text] into exactly 77 token ids (BOS + content + EOS, zero-padded). */
    fun encode(text: String): IntArray {
        val normalized = Normalizer.normalize(text, Normalizer.Form.NFC)
            .replace(WHITESPACE, " ")
            .lowercase(Locale.ROOT)

        val tokens = mutableListOf<Int>()
        val matcher = SPLIT_PATTERN.matcher(normalized)
        while (matcher.find()) {
            val word = matcher.group()
            for (symbol in bpe(byteEncode(word))) {
                // Every symbol should be in the vocab (byte-level BPE
                // guarantees single chars are); skip defensively if not.
                vocab[symbol]?.let { tokens.add(it) }
            }
        }

        val content = tokens.take(SearchModel.CONTEXT_LENGTH - 2)
        val ids = IntArray(SearchModel.CONTEXT_LENGTH)
        ids[0] = BOS_ID
        content.forEachIndexed { index, id -> ids[index + 1] = id }
        ids[content.size + 1] = EOS_ID
        return ids
    }

    /** BPE-merge one byte-level-encoded word (with `</w>` on the last symbol). */
    private fun bpe(word: String): List<String> {
        var symbols = word.map { it.toString() }.toMutableList()
        if (symbols.isEmpty()) return emptyList()
        symbols[symbols.lastIndex] = symbols.last() + END_OF_WORD_SUFFIX
        while (symbols.size >= 2) {
            var bestRank = Int.MAX_VALUE
            var bestPair: Pair<String, String>? = null
            for (i in 0 until symbols.size - 1) {
                val pair = symbols[i] to symbols[i + 1]
                val rank = merges[pair]
                if (rank != null && rank < bestRank) {
                    bestRank = rank
                    bestPair = pair
                }
            }
            val pair = bestPair ?: break
            val merged = mutableListOf<String>()
            var i = 0
            while (i < symbols.size) {
                if (i < symbols.size - 1 &&
                    symbols[i] == pair.first && symbols[i + 1] == pair.second
                ) {
                    merged.add(symbols[i] + symbols[i + 1])
                    i += 2
                } else {
                    merged.add(symbols[i])
                    i++
                }
            }
            symbols = merged
        }
        return symbols
    }

    companion object {
        const val BOS_ID = 49406 // <|startoftext|>
        const val EOS_ID = 49407 // <|endoftext|>
        const val END_OF_WORD_SUFFIX = "</w>"

        private val WHITESPACE = Regex("\\s+")

        /** The CLIP pre-tokenizer split regex (from tokenizer.json). */
        private val SPLIT_PATTERN = Pattern.compile(
            """'s|'t|'re|'ve|'m|'ll|'d|[\p{L}]+|[\p{N}]|[^\s\p{L}\p{N}]+""",
        )

        private val json = Json { ignoreUnknownKeys = true }

        /**
         * GPT-2 byte-to-unicode table: printable bytes map to themselves;
         * the remaining bytes (control bytes, 127–160, 173) map to
         * codepoints 256+ in order. Computed once, exactly as in the
         * original bytes_to_unicode() construction.
         */
        private val byteEncoder: IntArray = run {
            val printable = (33..126) + (161..172) + (174..255)
            val encoder = IntArray(256)
            printable.forEach { encoder[it] = it }
            var n = 0
            for (b in 0..255) {
                if (b !in printable) {
                    encoder[b] = 256 + n
                    n++
                }
            }
            encoder
        }

        /** Encode a word's UTF-8 bytes to the GPT-2 byte-level alphabet. */
        private fun byteEncode(word: String): String {
            val bytes = word.toByteArray(Charsets.UTF_8)
            val chars = CharArray(bytes.size) { byteEncoder[bytes[it].toInt() and 0xFF].toChar() }
            return chars.concatToString()
        }

        /** Parse a tokenizer.json (only `model.vocab` and `model.merges` are read). */
        fun load(tokenizerJson: String): ClipTokenizer {
            val parsed = json.decodeFromString<TokenizerFile>(tokenizerJson)
            val merges = parsed.model.merges.mapIndexed { index, entry ->
                val parts = entry.split(" ", limit = 2)
                require(parts.size == 2) { "Malformed BPE merge entry: $entry" }
                (parts[0] to parts[1]) to index
            }.toMap()
            return ClipTokenizer(parsed.model.vocab, merges)
        }

        @Serializable
        private data class TokenizerFile(val model: TokenizerModel)

        @Serializable
        private data class TokenizerModel(
            val vocab: Map<String, Int>,
            val merges: List<String>,
        )
    }
}
