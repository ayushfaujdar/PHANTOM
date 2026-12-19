package com.phantom.search

/**
 * The Smart Search model: Apple MobileCLIP-S0, exported to ONNX by the
 * Transformers.js project (Xenova/mobileclip_s0 on Hugging Face).
 *
 * The model is NOT bundled in the APK. It is downloaded once, on demand,
 * by [ModelManager] from the URLs below, verified against the SHA-256
 * checksums, and stored in the app's private files directory.
 *
 * Why this combination (verified by experiment, see docs/architecture.md):
 * - Vision fp16 (21.8 MB): produces embeddings identical to the fp32
 *   vision model (cosine 1.0000 on test images) at half the size.
 * - Text int8-quantized (40.8 MB): works correctly; the fp32 text model
 *   is 161.9 MB for no measurable gain at this scale.
 * - The int8-quantized VISION model is broken (near-random similarities
 *   — verified), so it is deliberately not used despite being smaller.
 *
 * Total download: ~64.8 MB (vision 21.8 + text 40.8 + tokenizer 2.1).
 * Preprocessing: resize shortest edge to 256, center crop 256×256,
 * rescale to [0, 1] ONLY — no mean/std normalisation (verified: CLIP
 * normalisation makes this export's outputs explode).
 */
object SearchModel {
    /** Bumped when the model files change; old embeddings are re-indexed. */
    const val MODEL_VERSION = "mobileclip-s0-fp16-int8-v1"

    /** Embedding dimension of both the vision and text encoders. */
    const val EMBEDDING_DIM = 512

    /** Vision input is a 256×256 RGB image. */
    const val IMAGE_SIZE = 256

    /** Text input is padded/truncated to 77 tokens (BOS + text + EOS). */
    const val CONTEXT_LENGTH = 77

    /** Bytes per stored embedding: 512 float32 values. */
    const val EMBEDDING_BYTES = EMBEDDING_DIM * 4

    const val VISION_FILE = "vision_model_fp16.onnx"
    const val VISION_URL =
        "https://huggingface.co/Xenova/mobileclip_s0/resolve/main/onnx/vision_model_fp16.onnx"
    const val VISION_SIZE = 22_876_479L
    const val VISION_SHA256 =
        "22b1d36ecc6837e8205aee05003440a25e1c1ee0c7e2945dbb9dd597211c59dc"

    const val TEXT_FILE = "text_model_quantized.onnx"
    const val TEXT_URL =
        "https://huggingface.co/Xenova/mobileclip_s0/resolve/main/onnx/text_model_quantized.onnx"
    const val TEXT_SIZE = 42_799_238L
    const val TEXT_SHA256 =
        "b8557b10e5c23a0126c6d2e6eba48d240484979007917d128953b31618a04211"

    const val TOKENIZER_FILE = "tokenizer.json"
    const val TOKENIZER_URL =
        "https://huggingface.co/Xenova/mobileclip_s0/resolve/main/tokenizer.json"
    const val TOKENIZER_SIZE = 2_224_081L
    const val TOKENIZER_SHA256 =
        "72ed5c96db5729294468543e4bc75fce14ca63f58e37300290189ba1c1e52b85"

    /** Total bytes of all three files (for download progress). */
    val TOTAL_SIZE: Long = VISION_SIZE + TEXT_SIZE + TOKENIZER_SIZE

    /** All files in download order (smallest first, so a failure early on wastes less). */
    val FILES: List<ModelFile> = listOf(
        ModelFile(TOKENIZER_FILE, TOKENIZER_URL, TOKENIZER_SIZE, TOKENIZER_SHA256),
        ModelFile(VISION_FILE, VISION_URL, VISION_SIZE, VISION_SHA256),
        ModelFile(TEXT_FILE, TEXT_URL, TEXT_SIZE, TEXT_SHA256),
    )

    data class ModelFile(
        val name: String,
        val url: String,
        val sizeBytes: Long,
        val sha256: String,
    )
}
