package sitesync.intake

import io.micronaut.core.type.Argument
import io.micronaut.json.JsonMapper
import io.micronaut.serde.annotation.Serdeable
import jakarta.inject.Singleton
import java.security.MessageDigest
import java.sql.Connection
import java.sql.ResultSet
import java.sql.Timestamp
import java.sql.Types
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.UUID
import javax.sql.DataSource

/** AUTO and REVIEW come from processing; a person turns REVIEW into ACCEPTED, CORRECTED or REJECTED. */
enum class LineDecision { AUTO, REVIEW, ACCEPTED, CORRECTED, REJECTED }

/** NONE: under review or rejected. READY: a site may pull it. APPLIED: the site acked it. */
enum class ReceiptStatus { NONE, READY, APPLIED }

@Serdeable
data class LineView(
    val lineNo: Int,
    val rawText: String,
    val extracted: ExtractedLine?,
    val candidates: List<Candidate>,
    val matchedSku: String?,
    val confidence: Double?,
    val quantity: Long?,
    val decision: LineDecision,
    val reviewReason: String?,
    val receiptId: String,
    val receiptStatus: ReceiptStatus,
    val decidedAt: String?,
    val appliedAt: String?,
)

@Serdeable
data class DocumentView(
    val documentId: String,
    val siteId: String,
    val model: String,
    val promptVersion: String,
    /** The auto-accept threshold its lines were decided at. */
    val threshold: Double?,
    /** Tokens per model that answered; null when the client reported none (the fake model). */
    val usage: List<ModelUsage>?,
    val createdAt: String,
    val lines: List<LineView>,
)

/** A line waiting for a person: the line's fields, and the document and site it belongs to. */
@Serdeable
data class ReviewItem(
    val documentId: String,
    val siteId: String,
    val lineNo: Int,
    val rawText: String,
    val extracted: ExtractedLine?,
    val candidates: List<Candidate>,
    val matchedSku: String?,
    val confidence: Double?,
    val quantity: Long?,
    val decision: LineDecision,
    val reviewReason: String?,
    val receiptId: String,
    val receiptStatus: ReceiptStatus,
    val decidedAt: String?,
    val appliedAt: String?,
) {
    companion object {
        fun of(documentId: String, siteId: String, line: LineView) = ReviewItem(
            documentId, siteId, line.lineNo, line.rawText, line.extracted, line.candidates, line.matchedSku, line.confidence,
            line.quantity, line.decision, line.reviewReason, line.receiptId, line.receiptStatus, line.decidedAt, line.appliedAt,
        )
    }
}

@Serdeable
data class Receipt(val receiptId: String, val sku: String, val quantity: Long)

/** A person's decision on a REVIEW line (SPEC 6.8). */
sealed interface ReviewAction {
    data object Accept : ReviewAction
    data object Reject : ReviewAction
    data class Correct(val sku: String, val quantity: Long) : ReviewAction
}

sealed interface ReviewResult {
    data class Decided(val line: LineView) : ReviewResult
    data object NotFound : ReviewResult
    data class Conflict(val decision: LineDecision) : ReviewResult
    data class Invalid(val message: String) : ReviewResult
}

/** Tables document and line in schema intake_kt (SPEC 6.8, 6.9), with plain JDBC. */
@Singleton
class DocumentStore(private val dataSource: DataSource, private val json: JsonMapper) {

    fun find(documentId: String): DocumentView? = dataSource.connection.use { find(it, documentId) }

    private fun find(connection: Connection, documentId: String): DocumentView? {
        val doc = connection.prepareStatement(
            "SELECT document_id, site_id, model, prompt_version, threshold, usage::text, created_at FROM document WHERE document_id = ?",
        ).use { statement ->
            statement.setString(1, documentId)
            statement.executeQuery().use { rows ->
                if (!rows.next()) return null
                DocumentView(
                    documentId = rows.getString(1),
                    siteId = rows.getString(2),
                    model = rows.getString(3),
                    promptVersion = rows.getString(4),
                    threshold = rows.getObject(5) as Double?,
                    usage = rows.getString(6)?.let { json.readValue(it, Argument.listOf(ModelUsage::class.java)) },
                    createdAt = iso(rows.getTimestamp(7))!!,
                    lines = emptyList(),
                )
            }
        }
        val lines = connection.prepareStatement("SELECT $LINE_COLUMNS FROM line WHERE document_id = ? ORDER BY line_no").use { statement ->
            statement.setString(1, documentId)
            statement.executeQuery().use { rows -> buildList { while (rows.next()) add(line(rows)) } }
        }
        return doc.copy(lines = lines)
    }

    /**
     * Stores a processed document and its lines in one transaction. AUTO lines' receipts are READY at
     * once; REVIEW lines wait. If the same document was stored meanwhile, nothing is written and the
     * first result is returned (SPEC 6.8).
     */
    fun save(documentId: String, siteId: String, text: String, model: String, threshold: Double, usage: List<ModelUsage>?, processed: ProcessedDocument): DocumentView =
        dataSource.connection.use { connection ->
            connection.autoCommit = false
            try {
                val inserted = connection.prepareStatement(
                    """
                    INSERT INTO document (document_id, site_id, text, model, prompt_version, threshold, usage)
                    VALUES (?, ?, ?, ?, ?, ?, ?::jsonb) ON CONFLICT (document_id) DO NOTHING
                    """.trimIndent(),
                ).use { statement ->
                    statement.setString(1, documentId)
                    statement.setString(2, siteId)
                    statement.setString(3, text)
                    statement.setString(4, model)
                    statement.setString(5, processed.promptVersion)
                    statement.setDouble(6, threshold)
                    statement.setString(7, usage?.let { json.writeValueAsString(it) })
                    statement.executeUpdate()
                }
                if (inserted == 1) insertLines(connection, documentId, processed.lines)
                connection.commit()
            } catch (e: Exception) {
                connection.rollback()
                throw e
            }
            connection.autoCommit = true
            checkNotNull(find(connection, documentId)) { "document $documentId vanished after saving" }
        }

    private fun insertLines(connection: Connection, documentId: String, lines: List<ProcessedLine>) {
        connection.prepareStatement(
            """
            INSERT INTO line (document_id, line_no, raw_text, extracted, candidates, matched_sku, confidence, quantity,
              decision, review_reason, receipt_id, receipt_status, ready_at)
            VALUES (?, ?, ?, ?::jsonb, ?::jsonb, ?, ?, ?, ?, ?, ?, ?, CASE WHEN ? THEN now() END)
            """.trimIndent(),
        ).use { statement ->
            for (line in lines) {
                val ready = line.decision == Decision.AUTO
                statement.setString(1, documentId)
                statement.setInt(2, line.lineNo)
                statement.setString(3, line.rawText)
                statement.setString(4, line.extracted?.let { json.writeValueAsString(it) })
                statement.setString(5, json.writeValueAsString(line.candidates))
                statement.setString(6, line.matchedSku)
                if (line.confidence == null) statement.setNull(7, Types.DOUBLE) else statement.setDouble(7, line.confidence)
                if (line.quantity == null) statement.setNull(8, Types.INTEGER) else statement.setLong(8, line.quantity)
                statement.setString(9, line.decision.name)
                statement.setString(10, line.reviewReason)
                statement.setObject(11, receiptIdOf(documentId, line.lineNo))
                statement.setString(12, if (ready) ReceiptStatus.READY.name else ReceiptStatus.NONE.name)
                statement.setBoolean(13, ready)
                statement.addBatch()
            }
            statement.executeBatch()
        }
    }

    /** Lines waiting for a person, oldest document first (SPEC 6.8); every site's when `siteId` is null. */
    fun reviewQueue(siteId: String?): List<ReviewItem> = dataSource.connection.use { connection ->
        connection.prepareStatement(
            """
            SELECT ${LINE_COLUMNS.split(", ").joinToString(", ") { "l.$it" }}, d.site_id FROM line l JOIN document d USING (document_id)
            WHERE l.decision = 'REVIEW' AND (?::text IS NULL OR d.site_id = ?)
            ORDER BY d.created_at, l.document_id, l.line_no
            """.trimIndent(),
        ).use { statement ->
            statement.setString(1, siteId)
            statement.setString(2, siteId)
            statement.executeQuery().use { rows ->
                buildList { while (rows.next()) add(ReviewItem.of(rows.getString("document_id"), rows.getString("site_id"), line(rows))) }
            }
        }
    }

    /**
     * A person's decision on a REVIEW line (SPEC 6.8). ACCEPT keeps the line's match and quantity;
     * CORRECT replaces them with a catalog SKU and a quantity above 0; both make the receipt READY.
     * REJECT leaves it NONE. The update only applies while the line is still REVIEW, so two people
     * deciding at once can't both win: the second gets a conflict.
     */
    fun decide(documentId: String, lineNo: Int, action: ReviewAction): ReviewResult = dataSource.connection.use { connection ->
        val current = connection.prepareStatement("SELECT matched_sku, quantity, decision FROM line WHERE document_id = ? AND line_no = ?").use { statement ->
            statement.setString(1, documentId)
            statement.setInt(2, lineNo)
            statement.executeQuery().use { rows ->
                if (!rows.next()) return ReviewResult.NotFound
                Triple(rows.getString(1), rows.getObject(2) as Int?, LineDecision.valueOf(rows.getString(3)))
            }
        }
        val (matchedSku, quantity, decision) = current
        if (decision != LineDecision.REVIEW) return ReviewResult.Conflict(decision)

        val where = "WHERE document_id = ? AND line_no = ? AND decision = 'REVIEW'"
        val updated = when (action) {
            ReviewAction.Reject -> connection.update("UPDATE line SET decision = 'REJECTED', decided_at = now() $where", documentId, lineNo)
            ReviewAction.Accept -> {
                if (matchedSku == null || quantity == null) {
                    return ReviewResult.Invalid("the line has no match or no quantity to accept; use CORRECT with a sku and quantity")
                }
                connection.update(
                    "UPDATE line SET decision = 'ACCEPTED', receipt_status = 'READY', ready_at = now(), decided_at = now() $where",
                    documentId, lineNo,
                )
            }
            is ReviewAction.Correct -> {
                val known = connection.prepareStatement("SELECT 1 FROM sku_catalog WHERE sku = ?").use { statement ->
                    statement.setString(1, action.sku)
                    statement.executeQuery().use { it.next() }
                }
                if (!known) return ReviewResult.Invalid("sku ${action.sku} is not in the catalog")
                connection.prepareStatement(
                    """
                    UPDATE line SET decision = 'CORRECTED', matched_sku = ?, quantity = ?, receipt_status = 'READY',
                      ready_at = now(), decided_at = now() $where
                    """.trimIndent(),
                ).use { statement ->
                    statement.setString(1, action.sku)
                    statement.setLong(2, action.quantity)
                    statement.setString(3, documentId)
                    statement.setInt(4, lineNo)
                    statement.executeUpdate()
                }
            }
        }
        val doc = find(connection, documentId)
        val line = doc?.lines?.firstOrNull { it.lineNo == lineNo } ?: return ReviewResult.NotFound
        if (updated == 0) ReviewResult.Conflict(line.decision) else ReviewResult.Decided(line)
    }

    /** The site's READY receipts, oldest first by when they became READY (SPEC 6.8), at most [MAX_RECEIPTS]. */
    fun readyReceipts(siteId: String, limit: Int): List<Receipt> = dataSource.connection.use { connection ->
        connection.prepareStatement(
            """
            SELECT l.receipt_id, l.matched_sku, l.quantity FROM line l JOIN document d USING (document_id)
            WHERE l.receipt_status = 'READY' AND d.site_id = ?
            ORDER BY l.ready_at, l.receipt_id LIMIT ?
            """.trimIndent(),
        ).use { statement ->
            statement.setString(1, siteId)
            statement.setInt(2, minOf(limit, MAX_RECEIPTS))
            statement.executeQuery().use { rows ->
                buildList { while (rows.next()) add(Receipt(rows.getString(1), rows.getString(2), rows.getLong(3))) }
            }
        }
    }

    /**
     * Marks the site's receipt APPLIED and returns true. Acking an APPLIED receipt is a no-op that also
     * returns true; one that isn't the site's, or isn't READY or APPLIED, returns false (not found).
     */
    fun ack(siteId: String, receiptId: UUID): Boolean = dataSource.connection.use { connection ->
        connection.prepareStatement(
            """
            UPDATE line l SET receipt_status = 'APPLIED', applied_at = COALESCE(l.applied_at, now())
            FROM document d
            WHERE l.document_id = d.document_id AND d.site_id = ? AND l.receipt_id = ? AND l.receipt_status IN ('READY', 'APPLIED')
            """.trimIndent(),
        ).use { statement ->
            statement.setString(1, siteId)
            statement.setObject(2, receiptId)
            statement.executeUpdate() > 0
        }
    }

    private fun Connection.update(sql: String, documentId: String, lineNo: Int): Int = prepareStatement(sql).use { statement ->
        statement.setString(1, documentId)
        statement.setInt(2, lineNo)
        statement.executeUpdate()
    }

    private fun line(rows: ResultSet) = LineView(
        lineNo = rows.getInt("line_no"),
        rawText = rows.getString("raw_text"),
        extracted = rows.getString("extracted")?.let { json.readValue(it, ExtractedLine::class.java) },
        candidates = json.readValue(rows.getString("candidates"), Argument.listOf(Candidate::class.java)) ?: emptyList(),
        matchedSku = rows.getString("matched_sku"),
        confidence = rows.getObject("confidence") as Double?,
        quantity = (rows.getObject("quantity") as Int?)?.toLong(),
        decision = LineDecision.valueOf(rows.getString("decision")),
        reviewReason = rows.getString("review_reason"),
        receiptId = rows.getString("receipt_id"),
        receiptStatus = ReceiptStatus.valueOf(rows.getString("receipt_status")),
        decidedAt = iso(rows.getTimestamp("decided_at")),
        appliedAt = iso(rows.getTimestamp("applied_at")),
    )

    companion object {
        /** A receipt page's default and maximum size (SPEC 6.8). */
        const val MAX_RECEIPTS = 50

        private const val LINE_COLUMNS =
            "document_id, line_no, raw_text, extracted::text, candidates::text, matched_sku, confidence, quantity, " +
                "decision, review_reason, receipt_id, receipt_status, decided_at, applied_at"

        /** Milliseconds and a Z, as intake-service's toISOString() writes timestamps. */
        private val ISO = DateTimeFormatter.ofPattern("uuuu-MM-dd'T'HH:mm:ss.SSS'Z'").withZone(ZoneOffset.UTC)

        private fun iso(timestamp: Timestamp?): String? = timestamp?.let { ISO.format(it.toInstant()) }
    }
}

/**
 * JavaScript's `\s`, which intake-service splits on: Java's `\s` is ASCII only, and the two
 * implementations should name the same document the same way.
 */
private val WHITESPACE = Regex("[\\t\\n\\u000B\\f\\r \\u00A0\\u1680\\u2000-\\u200A\\u2028\\u2029\\u202F\\u205F\\u3000\\uFEFF]+")

/** SPEC 6.8: SHA-256 of the site ID and the text with whitespace normalized, so a resubmission finds the first result. */
fun documentIdOf(siteId: String, text: String): String {
    val normalized = text.split(WHITESPACE).filter { it.isNotEmpty() }.joinToString(" ")
    return MessageDigest.getInstance("SHA-256").digest("$siteId\n$normalized".toByteArray()).toHex()
}

/** Namespace for receipt IDs: intake-service's, so both name a line's receipt the same way. */
private val RECEIPT_NAMESPACE = UUID.fromString("f4b0d6a2-3c1e-4e8b-9a57-2d6c1b0e8f13")

/** SPEC 6.8: UUIDv5 of the document ID and the line number, so every retry names the same receipt (9.17). */
fun receiptIdOf(documentId: String, lineNo: Int): UUID {
    val sha1 = MessageDigest.getInstance("SHA-1")
    sha1.update(java.nio.ByteBuffer.allocate(16).putLong(RECEIPT_NAMESPACE.mostSignificantBits).putLong(RECEIPT_NAMESPACE.leastSignificantBits).array())
    val bytes = sha1.digest("$documentId:$lineNo".toByteArray()).copyOf(16)
    bytes[6] = ((bytes[6].toInt() and 0x0f) or 0x50).toByte() // version 5
    bytes[8] = ((bytes[8].toInt() and 0x3f) or 0x80).toByte() // RFC 4122 variant
    val buffer = java.nio.ByteBuffer.wrap(bytes)
    return UUID(buffer.long, buffer.long)
}

private fun ByteArray.toHex(): String = joinToString("") { "%02x".format(it) }
