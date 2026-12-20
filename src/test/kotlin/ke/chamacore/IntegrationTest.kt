package ke.chamacore

import com.jayway.jsonpath.JsonPath
import org.junit.jupiter.api.BeforeEach
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.test.context.TestConfiguration
import org.springframework.boot.testcontainers.service.connection.ServiceConnection
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Import
import org.springframework.context.annotation.Primary
import ke.chamacore.events.SmsSender
import java.util.concurrent.CopyOnWriteArrayList
import org.springframework.http.MediaType
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.jwt
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.ResultActionsDsl
import org.springframework.test.web.servlet.get
import org.springframework.test.web.servlet.post
import org.testcontainers.kafka.KafkaContainer
import org.testcontainers.postgresql.PostgreSQLContainer
import java.util.UUID

@TestConfiguration(proxyBeanMethods = false)
class Containers {
    @Bean
    @ServiceConnection
    fun postgres() = PostgreSQLContainer("postgres:18-alpine")

    @Bean
    @ServiceConnection
    fun kafka() = KafkaContainer("apache/kafka-native:4.4.0")

    @Bean
    @Primary
    fun sms() = RecordingSms()
}

/** Captures text messages instead of logging them. */
class RecordingSms : SmsSender {
    val sent = CopyOnWriteArrayList<Pair<String, String>>()

    override fun send(memberId: String, text: String) {
        sent += memberId to text
    }
}

/** Polls until the check passes or the timeout expires. */
fun eventually(seconds: Long = 20, check: () -> Unit) {
    val deadline = System.nanoTime() + seconds * 1_000_000_000
    while (true) {
        try {
            return check()
        } catch (e: AssertionError) {
            if (System.nanoTime() > deadline) throw e
            Thread.sleep(200)
        }
    }
}

fun rootMessage(e: Throwable): String = generateSequence(e) { it.cause }.mapNotNull { it.message }.joinToString(" | ")

const val CALLBACK_TOKEN = "test-callback-token-0123456789abcdef"

/** Spring context with real PostgreSQL and Kafka; requests carry signed-in users as JWTs. */
@SpringBootTest(
    properties = [
        "chamacore.mpesa.callback-token=$CALLBACK_TOKEN",
        "chamacore.mpesa.shortcode=600111",
        "chamacore.mpesa.allowed-cidrs=196.201.214.200/32,127.0.0.1/32",
        "chamacore.events.relay-interval-ms=200",
    ],
)
@AutoConfigureMockMvc
@Import(Containers::class)
abstract class IntegrationTest {
    @Autowired lateinit var mvc: MockMvc

    @Autowired lateinit var jdbc: JdbcClient

    /** Unique per test so tests never share groups or users. */
    lateinit var run: String

    @BeforeEach
    fun newRun() {
        run = UUID.randomUUID().toString().take(8)
    }

    fun user(name: String) = "$name-$run"

    fun asUser(name: String) = jwt().jwt { it.subject(user(name)) }

    fun postJson(path: String, as_: String?, body: String, key: String? = null): ResultActionsDsl =
        mvc.post(path) {
            if (as_ != null) with(asUser(as_))
            contentType = MediaType.APPLICATION_JSON
            content = body
            if (key != null) header("Idempotency-Key", key)
        }

    fun getAs(path: String, as_: String): ResultActionsDsl = mvc.get(path) { with(asUser(as_)) }

    fun ResultActionsDsl.body(): String = andReturn().response.contentAsString

    fun <T> String.at(path: String): T = JsonPath.read(this, path)

    /**
     * A group with a chair (Wanjiru, member 1), treasurer (Otieno, 2), secretary
     * (Akinyi, 3) and two members (Kamau, 4 and Njeri, 5).
     */
    fun newGroup(code: String = ("G" + run.filter { it.isLetterOrDigit() }.uppercase()).take(12), multiple: String = "3"): Chama {
        val body = postJson(
            "/api/groups", "wanjiru",
            """{"name":"Umoja Women Group","accountCode":"$code","contributionAmount":1000,"interestRateBps":100,
               "maxLoanMultiple":$multiple,"chairName":"Wanjiru","chairPhone":"254711000001"}""",
        ).andExpect { status { isCreated() } }.body()
        val groupId = body.at<String>("$.id")
        val ids = mutableMapOf("wanjiru" to memberId(groupId, "wanjiru"))
        for ((i, p) in listOf("otieno" to "TREASURER", "akinyi" to "SECRETARY", "kamau" to "MEMBER", "njeri" to "MEMBER").withIndex()) {
            val m = postJson(
                "/api/groups/$groupId/members", "wanjiru",
                """{"subject":"${user(p.first)}","name":"${p.first}","phone":"25471100001${i + 2}","role":"${p.second}"}""",
            ).andExpect { status { isCreated() } }.body()
            ids[p.first] = m.at("$.id")
        }
        return Chama(groupId, code, ids)
    }

    private fun memberId(groupId: String, name: String) =
        jdbc.sql("select id from members where group_id = :g and subject = :s")
            .param("g", UUID.fromString(groupId)).param("s", user(name))
            .query(UUID::class.java).single().toString()

    fun contribute(c: Chama, member: String, amount: String, key: String = "k-${UUID.randomUUID()}") =
        postJson(
            "/api/groups/${c.id}/contributions", "otieno",
            """{"memberId":"${c.ids[member]}","amount":$amount,"reference":"cash book"}""", key,
        )

    fun balances(c: Chama): Map<String, Double> {
        val body = getAs("/api/groups/${c.id}/balances", "otieno").andExpect { status { isOk() } }.body()
        val codes: List<String> = body.at("$[*].code")
        val amounts: List<Number> = body.at("$[*].balanceCents")
        return codes.zip(amounts.map { it.toDouble() / 100 }).toMap()
    }

    data class Chama(val id: String, val code: String, val ids: Map<String, String>)
}
