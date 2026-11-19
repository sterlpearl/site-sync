package sitesync.ingest

import io.micronaut.context.annotation.Property
import io.micronaut.json.JsonMapper
import jakarta.inject.Singleton
import org.slf4j.LoggerFactory
import sitesync.common.EventBatch
import sitesync.common.HeartbeatReceived
import sitesync.common.MessageKind
import software.amazon.awssdk.core.exception.SdkException
import software.amazon.awssdk.services.sqs.SqsClient
import software.amazon.awssdk.services.sqs.model.MessageAttributeValue
import software.amazon.awssdk.services.sqs.model.SendMessageBatchRequestEntry

class PublishFailedException(message: String, cause: Throwable? = null) : RuntimeException(message, cause)

/** Publishes one SQS message per event, in SendMessageBatch calls of up to 10. */
@Singleton
class EventPublisher(
    private val sqs: SqsClient,
    private val json: JsonMapper,
    @param:Property(name = "ingest.queue-name") private val queueName: String,
) {
    private val log = LoggerFactory.getLogger(EventPublisher::class.java)

    // Resolved on first publish, not at startup, so ingest-api starts even while SQS is down.
    // `lazy` doesn't cache a failure: the next publish tries again.
    private val queueUrl: String by lazy { sqs.getQueueUrl { it.queueName(queueName) }.queueUrl() }

    /**
     * Throws [PublishFailedException] if any event wasn't accepted by SQS, after the SDK's own retries.
     * Some events may already be on the queue by then; the edge resends the whole batch and the
     * processor dedupes on eventId.
     */
    fun publish(batch: EventBatch) {
        try {
            batch.events.chunked(SQS_MAX_BATCH).forEach { chunk ->
                val entries = chunk.mapIndexed { i, event ->
                    SendMessageBatchRequestEntry.builder()
                        .id(i.toString()) // only has to be unique within this call
                        .messageBody(json.writeValueAsString(event))
                        .messageAttributes(
                            mapOf(
                                MessageKind.ATTRIBUTE to stringAttribute(MessageKind.EVENT),
                                "siteId" to stringAttribute(event.siteId.value),
                                "eventId" to stringAttribute(event.eventId.toString()),
                                "batchId" to stringAttribute(batch.batchId.toString()),
                            ),
                        )
                        .build()
                }
                val response = sqs.sendMessageBatch { it.queueUrl(queueUrl).entries(entries) }
                if (response.hasFailed() && response.failed().isNotEmpty()) {
                    val reasons = response.failed().joinToString { "${it.code()}: ${it.message()}" }
                    throw PublishFailedException("SQS rejected ${response.failed().size} of ${entries.size} messages ($reasons)")
                }
            }
        } catch (e: SdkException) {
            log.warn("Publishing batch {} to SQS failed: {}", batch.batchId, e.message)
            throw PublishFailedException("SQS unavailable", e)
        }
    }

    /** One message with `kind=heartbeat`. Throws [PublishFailedException] if SQS doesn't take it. */
    fun publish(heartbeat: HeartbeatReceived) {
        try {
            sqs.sendMessage {
                it.queueUrl(queueUrl)
                    .messageBody(json.writeValueAsString(heartbeat))
                    .messageAttributes(
                        mapOf(
                            MessageKind.ATTRIBUTE to stringAttribute(MessageKind.HEARTBEAT),
                            "siteId" to stringAttribute(heartbeat.heartbeat.siteId.value),
                        ),
                    )
            }
        } catch (e: SdkException) {
            log.warn("Publishing a heartbeat for {} to SQS failed: {}", heartbeat.heartbeat.siteId.value, e.message)
            throw PublishFailedException("SQS unavailable", e)
        }
    }

    private fun stringAttribute(value: String): MessageAttributeValue =
        MessageAttributeValue.builder().dataType("String").stringValue(value).build()

    private companion object {
        const val SQS_MAX_BATCH = 10
    }
}
