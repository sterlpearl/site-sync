package sitesync.intake

import ai.djl.huggingface.tokenizers.HuggingFaceTokenizer
import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import io.micronaut.context.annotation.Value
import jakarta.annotation.PreDestroy
import jakarta.inject.Singleton
import java.nio.file.Path
import kotlin.math.sqrt

/**
 * all-MiniLM-L6-v2, run locally, so the catalog never leaves the machine (SPEC 6.8, 6.9, 9.22).
 *
 * What a sentence-transformers embedding is, spelled out: tokenize ([CLS] text [SEP], WordPiece),
 * run the model to get one 384-dimension vector per token, average the vectors of the real tokens
 * (mean pooling), and scale the result to length 1, so cosine distance compares two texts. This is
 * what intake-service's transformers.js pipeline does with `pooling: 'mean', normalize: true`; a
 * test checks the two agree (contract/embedding-reference.json).
 */
@Singleton
class Embedder(@Value("\${intake.embedding.model-dir}") modelDir: Path) : AutoCloseable {
    private val environment = OrtEnvironment.getEnvironment()
    private val session = environment.createSession(modelDir.resolve("model.onnx").toString(), OrtSession.SessionOptions())

    // No padding: one text per run, so every token is real. Truncation at the model's 512 positions,
    // as transformers.js does; catalog descriptions and document lines are far shorter.
    private val tokenizer = HuggingFaceTokenizer.builder()
        .optTokenizerPath(modelDir.resolve("tokenizer.json"))
        .optPadding(false)
        .optTruncation(true)
        .optMaxLength(MAX_TOKENS)
        .build()

    /** One normalized embedding per text, in order. */
    fun embed(texts: List<String>): List<FloatArray> = texts.map(::embed)

    fun embed(text: String): FloatArray {
        val encoding = tokenizer.encode(text)
        val inputs = mapOf(
            "input_ids" to encoding.ids,
            "attention_mask" to encoding.attentionMask,
            "token_type_ids" to encoding.typeIds,
        ).filterKeys { it in session.inputNames }
            .mapValues { (_, values) -> OnnxTensor.createTensor(environment, arrayOf(values)) }
        try {
            session.run(inputs).use { result ->
                @Suppress("UNCHECKED_CAST")
                val tokens = (result[0].value as Array<Array<FloatArray>>)[0]
                return meanPoolAndNormalize(tokens, encoding.attentionMask)
            }
        } finally {
            inputs.values.forEach(OnnxTensor::close)
        }
    }

    @PreDestroy
    override fun close() {
        tokenizer.close()
        session.close()
    }

    companion object {
        const val DIMENSIONS = 384
        private const val MAX_TOKENS = 512

        /** The average of the real tokens' vectors (mask 1), scaled to length 1. */
        fun meanPoolAndNormalize(tokens: Array<FloatArray>, mask: LongArray): FloatArray {
            val sum = DoubleArray(DIMENSIONS)
            var count = 0
            for ((i, token) in tokens.withIndex()) {
                if (mask[i] == 0L) continue
                count++
                for (d in 0 until DIMENSIONS) sum[d] += token[d].toDouble()
            }
            require(count > 0) { "no tokens to pool" }
            val mean = sum.map { it / count }
            val length = sqrt(mean.sumOf { it * it })
            return FloatArray(DIMENSIONS) { (mean[it] / length).toFloat() }
        }
    }
}

/** pgvector's text form, for a `?::vector` parameter. */
fun FloatArray.toVector(): String = joinToString(",", "[", "]")
