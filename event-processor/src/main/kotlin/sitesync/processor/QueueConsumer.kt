package sitesync.processor

import io.micronaut.context.annotation.ConfigurationInject
import io.micronaut.context.annotation.ConfigurationProperties
import io.micronaut.context.event.StartupEvent
import io.micronaut.json.JsonMapper
import io.micronaut.runtime.event.annotation.EventListener
import jakarta.annotation.PreDestroy
import jakarta.inject.Singleton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineName
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.future.await
import kotlinx.coroutines.isActive
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.slf4j.LoggerFactory
import sitesync.common.Heartbeat
import sitesync.common.HeartbeatReceived
import sitesync.common.InventoryEvent
import sitesync.common.MessageKind
import software.amazon.awssdk.services.sqs.SqsAsyncClient
import software.amazon.awssdk.services.sqs.model.DeleteMessageBatchRequestEntry
import software.amazon.awssdk.services.sqs.model.Message
import java.sql.SQLException
import java.time.Duration
import java.util.concurrent.ConcurrentLinkedQueue
import kotlin.time.Duration.Companion.minutes
import kotlin.time.toKotlinDuration

private val STATS_INTERVAL = 1.minutes

@ConfigurationProperties("processor")
data class ProcessorConfig @ConfigurationInject constructor(
    val queueName: String,
    val pollers: Int,
    val waitTimeSeconds: Int,
    val maxMessages: Int,
    val errorDelay: Duration,
    val dlqName: String,
)

/**
 * Long-polls SQS with [ProcessorConfig.pollers] coroutines (SPEC 6.3). Each message is applied in
 * its own Postgres transaction. Once a receive's messages have been applied, the ones that
 * committed are deleted with one DeleteMessageBatch. A message that fails for any reason
 * (poison, sequence reuse, database down) is left on the queue: SQS redelivers it once the
 * visibility timeout passes, and after 5 receives the redrive policy moves it to the DLQ.
 */
@Singleton
class QueueConsumer(
    private val sqs: SqsAsyncClient,
    private val store: EventStore,
    private val json: JsonMapper,
    private val config: ProcessorConfig,
    private val tracing: ProcessorTracing,
) {
    private val log = LoggerFactory.getLogger(QueueConsumer::class.java)

    // Dispatchers.IO because the JDBC work in EventStore blocks.
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO + CoroutineName("queue-consumer"))
    private val stats = ConsumerStats()

    @EventListener
    fun start(@Suppress("UNUSED_PARAMETER") event: StartupEvent) {
        log.info("Starting {} pollers on queue {}", config.pollers, config.queueName)
        repeat(config.pollers) { n -> scope.launch(CoroutineName("poller-$n")) { poll() } }
        scope.launch(CoroutineName("consumer-stats")) {
            while (currentCoroutineContext().isActive) {
                delay(STATS_INTERVAL)
                stats.drain()?.let { log.info("{}", it) }
            }
        }
    }

    @PreDestroy
    fun stop() = runBlocking { scope.coroutineContext.job.cancelAndJoin() }

    private suspend fun poll() {
        val queueUrl = queueUrl()
        while (currentCoroutineContext().isActive) {
            val messages = try {
                sqs.receiveMessage {
                    it.queueUrl(queueUrl).maxNumberOfMessages(config.maxMessages).waitTimeSeconds(config.waitTimeSeconds)
                        .messageAttributeNames(MessageKind.ATTRIBUTE, ProcessorTracing.TRACEPARENT)
                }.await().messages()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                log.warn("Receiving from SQS failed, retrying in {}: {}", config.errorDelay, e.message)
                delay(config.errorDelay.toKotlinDuration())
                continue
            }
            val committed = messages.filter { message -> stats.timeApply { handle(message) } }
            delete(queueUrl, committed)
        }
    }

    /** Retries until SQS answers, so the processor can start before the queue is reachable. */
    private suspend fun queueUrl(): String {
        while (true) {
            try {
                return sqs.getQueueUrl { it.queueName(config.queueName) }.await().queueUrl()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                log.warn("Looking up queue {} failed, retrying in {}: {}", config.queueName, config.errorDelay, e.message)
                delay(config.errorDelay.toKotlinDuration())
            }
        }
    }

    /** True once the message's work is committed and it can be deleted. */
    private fun handle(message: Message): Boolean =
        when (val kind = message.messageAttributes()[MessageKind.ATTRIBUTE]?.stringValue() ?: MessageKind.EVENT) {
            MessageKind.EVENT -> applyEvent(message)
            MessageKind.HEARTBEAT -> applyHeartbeat(message)
            else -> {
                log.warn("Poison message {}: unknown kind {}", message.messageId(), kind)
                false
            }
        }

    /** One DeleteMessageBatch for a receive's committed messages (at most 10, SQS's batch limit). */
    private suspend fun delete(queueUrl: String, committed: List<Message>) {
        if (committed.isEmpty()) return
        val started = System.nanoTime()
        try {
            val response = sqs.deleteMessageBatch { request ->
                request.queueUrl(queueUrl).entries(
                    committed.mapIndexed { i, message ->
                        DeleteMessageBatchRequestEntry.builder().id(i.toString()).receiptHandle(message.receiptHandle()).build()
                    },
                )
            }.await()
            // Already committed; a redelivered copy is deduped on eventId.
            response.failed().forEach { failure ->
                val message = committed[failure.id().toInt()]
                log.warn("Message {}: delete failed ({}), it will be redelivered and ignored", message.messageId(), failure.code())
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            log.warn("Deleting {} messages failed, they will be redelivered and ignored: {}", committed.size, e.message)
        } finally {
            stats.recordDelete(System.nanoTime() - started)
        }
    }

    /** True once the event is committed; false leaves the message for redelivery or the DLQ. */
    private fun applyEvent(message: Message): Boolean = tracing.consume(message) { span ->
        val event = decode(message) ?: return@consume false
        with(ProcessorTracing) { event.tag(span) }
        applyEvent(message, event)
    }

    private fun applyEvent(message: Message, event: InventoryEvent): Boolean {
        try {
            tracing.apply(event) { store.apply(event) }
        } catch (e: Exception) {
            if (e.isUniqueViolation()) {
                log.error("Message {}: site {} reused siteSeq {} with a different eventId {}; leaving it for the DLQ",
                    message.messageId(), event.siteId.value, event.siteSeq, event.eventId)
            } else {
                log.error("Message {}: applying event {} failed; it will be redelivered", message.messageId(), event.eventId, e)
            }
            return false
        }
        return true
    }

    /** A redelivered heartbeat is harmless: the store only moves its columns forward. */
    private fun applyHeartbeat(message: Message): Boolean {
        val received = try {
            json.readValue(message.body(), HeartbeatReceived::class.java)
        } catch (e: Exception) {
            log.warn("Poison message {}: body is not a valid HeartbeatReceived: {}", message.messageId(), e.message)
            return false
        }
        if (received == null || received.heartbeat.schemaVersion !in Heartbeat.SUPPORTED_SCHEMA_VERSIONS) {
            log.warn("Poison message {}: empty heartbeat or unsupported schemaVersion", message.messageId())
            return false
        }
        try {
            store.apply(received)
        } catch (e: Exception) {
            log.error("Message {}: applying a heartbeat for {} failed; it will be redelivered", message.messageId(), received.heartbeat.siteId.value, e)
            return false
        }
        return true
    }

    /** The event in this message, or null for a poison message (logged and left on the queue). */
    private fun decode(message: Message): InventoryEvent? {
        val event = try {
            json.readValue(message.body(), InventoryEvent::class.java)
        } catch (e: Exception) {
            log.warn("Poison message {}: body is not a valid InventoryEvent: {}", message.messageId(), e.message)
            return null
        }
        if (event == null) {
            log.warn("Poison message {}: empty body", message.messageId())
            return null
        }
        if (event.schemaVersion !in InventoryEvent.SUPPORTED_SCHEMA_VERSIONS) {
            log.warn("Poison message {}: unsupported schemaVersion {}", message.messageId(), event.schemaVersion)
            return null
        }
        return event
    }

    private fun Throwable.isUniqueViolation(): Boolean =
        generateSequence(this) { it.cause }.any { it is SQLException && it.sqlState == "23505" }
}

/**
 * Timings for the once-a-minute log line (SPEC 6.3): messages handled, and the median and p95
 * time to apply one message and to delete one batch. The scale test reads it (issue #26).
 */
class ConsumerStats {
    private val applies = ConcurrentLinkedQueue<Long>()
    private val deletes = ConcurrentLinkedQueue<Long>()

    fun <T> timeApply(block: () -> T): T {
        val started = System.nanoTime()
        try {
            return block()
        } finally {
            applies.add(System.nanoTime() - started)
        }
    }

    fun recordDelete(nanos: Long) {
        deletes.add(nanos)
    }

    /** The summary since the last call, or null if nothing was handled. */
    fun drain(): String? {
        val apply = take(applies)
        val delete = take(deletes)
        if (apply.isEmpty()) return null
        return "Handled ${apply.size} messages in the last minute; apply ${summary(apply)}; delete batch ${summary(delete)} " +
            "(${delete.size} batches)"
    }

    private fun take(queue: ConcurrentLinkedQueue<Long>): LongArray =
        generateSequence { queue.poll() }.toList().toLongArray().also { it.sort() }

    companion object {
        /** "median 1.2 ms, p95 3.4 ms" from sorted nanosecond timings. */
        fun summary(sorted: LongArray): String {
            if (sorted.isEmpty()) return "none"
            fun at(q: Double) = sorted[((sorted.size - 1) * q).toInt()] / 1e6
            return "median %.1f ms, p95 %.1f ms".format(at(0.5), at(0.95))
        }
    }
}
