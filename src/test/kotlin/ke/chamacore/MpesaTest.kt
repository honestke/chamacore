package ke.chamacore

import org.junit.jupiter.api.Test
import org.springframework.http.MediaType
import org.springframework.test.web.servlet.post
import org.springframework.test.web.servlet.request.RequestPostProcessor
import java.util.UUID
import kotlin.test.assertEquals

class MpesaTest : IntegrationTest() {
    private fun callback(
        kind: String,
        billRef: String,
        amount: String = "500.00",
        transId: String = "TX" + UUID.randomUUID().toString().replace("-", "").take(10).uppercase(),
        token: String = CALLBACK_TOKEN,
        shortcode: String = "600111",
        from: String = "196.201.214.200",
    ) = mvc.post("/mpesa/c2b/$token/$kind") {
        with(RequestPostProcessor { it.remoteAddr = from; it })
        contentType = MediaType.APPLICATION_JSON
        content = """{"TransactionType":"Pay Bill","TransID":"$transId","TransTime":"20261221101500","TransAmount":"$amount",
            "BusinessShortCode":"$shortcode","BillRefNumber":"$billRef","MSISDN":"2547 ***** 126"}"""
    }

    private fun auditCount(action: String) =
        jdbc.sql("select count(*) from audit_log where action = :a").param("a", action).query(Long::class.javaObjectType).single()

    @Test
    fun `callbacks need the secret token, a Safaricom address and our shortcode`() {
        val c = newGroup()
        val before = auditCount("mpesa.rejected")
        callback("confirmation", "${c.code}.4", token = "wrong-token-wrong-token-wrong-token").andExpect { status { isForbidden() } }
        callback("confirmation", "${c.code}.4", from = "8.8.8.8").andExpect { status { isForbidden() } }
        callback("confirmation", "${c.code}.4", shortcode = "999999").andExpect { status { isForbidden() } }
        assertEquals(before + 3, auditCount("mpesa.rejected"))
        assertEquals(0.0, balances(c)["CASH"])
    }

    @Test
    fun `validation accepts known accounts and valid amounts only`() {
        val c = newGroup()
        callback("validation", "${c.code}.4").andExpect { jsonPath("$.ResultCode") { value("0") } }
        callback("validation", "${c.code}.4.LOAN").andExpect { jsonPath("$.ResultCode") { value("0") } }
        callback("validation", "${c.code}.99").andExpect { jsonPath("$.ResultCode") { value("C2B00012") } }
        callback("validation", "NOSUCHGROUP.1").andExpect { jsonPath("$.ResultCode") { value("C2B00012") } }
        callback("validation", "${c.code}.4", amount = "0").andExpect { jsonPath("$.ResultCode") { value("C2B00013") } }
    }

    @Test
    fun `a payment is recorded exactly once, even when Safaricom retries`() {
        val c = newGroup()
        val id = "TXRETRY" + run.uppercase().filter { it.isLetterOrDigit() }
        repeat(3) {
            callback("confirmation", "${c.code}.4", amount = "750.00", transId = id).andExpect {
                status { isOk() }
                jsonPath("$.ResultCode") { value("0") }
            }
        }
        assertEquals(750.0, balances(c)["SAVINGS-4"])
        assertEquals(750.0, balances(c)["CASH"])
    }

    @Test
    fun `money is never lost - unknown members go to suspense, unknown groups are kept as receipts`() {
        val c = newGroup()
        callback("confirmation", "${c.code}.99", amount = "300").andExpect { status { isOk() } }
        callback("confirmation", "${c.code}", amount = "200").andExpect { status { isOk() } }
        assertEquals(500.0, balances(c)["SUSPENSE"])
        assertEquals(500.0, balances(c)["CASH"])

        val tx = "TXNOGROUP" + run.uppercase().filter { it.isLetterOrDigit() }
        callback("confirmation", "WHO-KNOWS", transId = tx).andExpect { status { isOk() } }
        val outcome = jdbc.sql("select outcome from mpesa_receipts where trans_id = :t").param("t", tx).query(String::class.java).single()
        assertEquals("unmatched", outcome)
    }

    @Test
    fun `loan repayments by M-Pesa clear the loan and extra money becomes savings`() {
        val c = newGroup()
        contribute(c, "kamau", "1000")
        contribute(c, "njeri", "5000")
        val loan = postJson("/api/groups/${c.id}/loans", "kamau", """{"amount":2000,"termMonths":1,"purpose":"Seeds"}""").body().at<String>("$.id")
        for (who in listOf("wanjiru", "akinyi")) postJson("/api/groups/${c.id}/loans/$loan/decisions", who, """{"decision":"APPROVE"}""")
        postJson("/api/groups/${c.id}/loans/$loan/disbursement", "otieno", "", "disb-0001").andExpect { status { isOk() } }

        callback("confirmation", "${c.code}.4.LOAN", amount = "2100").andExpect { status { isOk() } } // owes 2,020
        val b = balances(c)
        assertEquals(0.0, b["LOAN-4"])
        assertEquals(1080.0, b["SAVINGS-4"])
        getAs("/api/groups/${c.id}/loans", "kamau").andExpect { jsonPath("$[0].status") { value("REPAID") } }
    }

    @Test
    fun `malformed callbacks are refused without touching the ledger`() {
        val c = newGroup()
        callback("confirmation", "${c.code}.4", transId = "bad id; drop").andExpect { status { isBadRequest() } }
        callback("confirmation", "${c.code}.4", amount = "lots").andExpect { status { isBadRequest() } }
        assertEquals(0.0, balances(c)["CASH"])
    }
}
