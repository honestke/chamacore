package ke.chamacore.events

import org.slf4j.LoggerFactory
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.kafka.annotation.KafkaListener
import org.springframework.kafka.core.KafkaTemplate
import org.springframework.scheduling.annotation.Scheduled
import org.springframework.stereotype.Component
import org.springframework.transaction.annotation.Propagation
import org.springframework.transaction.annotation.Transactional
import org.springframework.transaction.support.TransactionTemplate
import ke.chamacore.config.ChamaProperties
import org.apache.kafka.clients.consumer.ConsumerRecord
import tools.jackson.databind.json.JsonMapper
import java.util.UUID
import java.util.concurrent.TimeUnit

/**
 * Transactional outbox: events are written in the same database transaction as
 * the money movement, so an event is published if and only if the change committed.
 */
@Component
class Outbox(private val jdbc: JdbcClient, private val json: JsonMapper) {
    @Transactional(propagation = Propagation.MANDATORY)
    fun add(groupId: UUID, type: String, payload: Map<String, Any?>) {
        jdbc.sql("insert into outbox (group_id, event_type, payload) values (:g, :t, cast(:p as jsonb))")
            .param("g", groupId)
            .param("t", type)
            .param("p", json.writeValueAsString(payload + mapOf("type" to type, "groupId" to groupId.toString())))
            .update()
    }
}

/** Publishes outbox rows to Kafka in order, at least once; consumers dedupe on the event id. */
@Component
class OutboxRelay(
    private val jdbc: JdbcClient,
    private val kafka: KafkaTemplate<String, String>,
    private val tx: TransactionTemplate,
    private val props: ChamaProperties,
) {
    private val log = LoggerFactory.getLogger(javaClass)

    @Scheduled(fixedDelayString = "\${chamacore.events.relay-interval-ms:1000}")
    fun relay() {
        try {
            while (publishBatch() == props.events.relayBatchSize) {
                // keep draining while full batches are found
            }
        } catch (e: Exception) {
            log.warn("outbox relay failed, will retry: {}", e.message)
        }
    }

    fun publishBatch(): Int = tx.execute {
        val rows = jdbc.sql(
            """select id, group_id, payload::text from outbox where published_at is null
               order by id limit :n for update skip locked""",
        )
            .param("n", props.events.relayBatchSize)
            .query { rs, _ -> Triple(rs.getLong(1), rs.getObject(2, UUID::class.java), rs.getString(3)) }
            .list()
        for ((id, groupId, payload) in rows) {
            // Keyed by group: one group's events stay in order on one partition.
            kafka.send(props.events.topic, groupId.toString(), withId(id, payload)).get(10, TimeUnit.SECONDS)
            jdbc.sql("update outbox set published_at = now() where id = :id").param("id", id).update()
        }
        rows.size
    } ?: 0

    private fun withId(id: Long, payload: String) = """{"eventId":$id,${payload.trim().removePrefix("{")}"""
}

/** Sends members a text message for events that concern them. */
interface SmsSender {
    fun send(memberId: String, text: String)
}

@Component
class LoggingSmsSender : SmsSender {
    private val log = LoggerFactory.getLogger(javaClass)

    // Logs the member id only, never the phone number.
    override fun send(memberId: String, text: String) = log.info("SMS to member {}: {}", memberId, text)
}

@Component
class NotificationListener(private val json: JsonMapper, private val sms: SmsSender) {
    @KafkaListener(topics = ["\${chamacore.events.topic}"], groupId = "chamacore-notifications")
    fun onEvent(record: ConsumerRecord<String, String>) {
        val event = json.readValue(record.value(), Map::class.java)
        val member = event["memberId"]?.toString() ?: return
        val amount = event["amountKes"]?.toString() ?: ""
        when (event["type"]) {
            "contribution.received" -> sms.send(member, "We received your contribution of KES $amount. Thank you.")
            "loan.disbursed" -> sms.send(member, "Your loan of KES $amount has been disbursed.")
            "loan.repaid" -> sms.send(member, "Your loan is fully repaid. Well done!")
        }
    }
}
