package ke.chamacore

import org.apache.kafka.clients.consumer.Consumer
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.kafka.core.ConsumerFactory
import java.time.Duration
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class EventsTest : IntegrationTest() {
    @Autowired lateinit var consumers: ConsumerFactory<String, String>

    @Autowired lateinit var sms: RecordingSms

    @Test
    fun `money movements are published to Kafka through the outbox, keyed by group`() {
        val c = newGroup()
        contribute(c, "kamau", "1200")

        eventually {
            val pending = jdbc.sql("select count(*) from outbox where group_id = cast(:g as uuid) and published_at is null")
                .param("g", c.id).query(Long::class.javaObjectType).single()
            assertEquals(0L, pending)
        }

        val consumer: Consumer<String, String> = consumers.createConsumer("events-test-$run", null)
        consumer.use {
            it.subscribe(listOf("chama.events"))
            val seen = mutableListOf<String>()
            val type = Regex(""""type":\s*"contribution\.received"""")
            val amount = Regex(""""amountKes":\s*"1200\.00"""")
            eventually {
                it.poll(Duration.ofMillis(500)).filter { r -> r.key() == c.id }.forEach { r -> seen += r.value() }
                assertTrue(seen.any { v -> type.containsMatchIn(v) && amount.containsMatchIn(v) }, seen.toString())
            }
            assertTrue(seen.all { v -> "\"eventId\":" in v })
        }
    }

    @Test
    fun `members get a text message when their contribution arrives`() {
        val c = newGroup()
        contribute(c, "njeri", "450")
        eventually {
            assertTrue(sms.sent.any { (member, text) -> member == c.ids["njeri"] && "KES 450.00" in text }, sms.sent.toString())
        }
    }
}
