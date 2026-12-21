package ke.chamacore

import org.junit.jupiter.api.Test
import kotlin.test.assertEquals

class LoanTest : IntegrationTest() {
    private fun request(c: Chama, who: String, amount: String, months: Int = 3) =
        postJson("/api/groups/${c.id}/loans", who, """{"amount":$amount,"termMonths":$months,"purpose":"Dairy cow"}""")

    private fun decide(c: Chama, loan: String, who: String, decision: String = "APPROVE") =
        postJson("/api/groups/${c.id}/loans/$loan/decisions", who, """{"decision":"$decision"}""")

    private fun disburse(c: Chama, loan: String, who: String, key: String = "disb-$loan") =
        postJson("/api/groups/${c.id}/loans/$loan/disbursement", who, "", key)

    @Test
    fun `full loan life - limit, two approvals, disbursement, repayment`() {
        val c = newGroup(multiple = "3")
        contribute(c, "kamau", "1000")

        request(c, "kamau", "3000.01").andExpect { status { isEqualTo(422) }; jsonPath("$.code") { value("over_limit") } }
        val loan = request(c, "kamau", "3000").andExpect {
            status { isCreated() }
            jsonPath("$.status") { value("REQUESTED") }
            jsonPath("$.interestKes") { value(90.0) } // 1% a month for 3 months
        }.body().at<String>("$.id")
        request(c, "kamau", "100").andExpect { status { isConflict() }; jsonPath("$.code") { value("open_loan") } }

        // Maker-checker: two different officials, never the borrower, and members cannot decide.
        decide(c, loan, "njeri").andExpect { status { isForbidden() } }
        decide(c, loan, "wanjiru").andExpect { status { isOk() }; jsonPath("$.status") { value("REQUESTED") } }
        decide(c, loan, "wanjiru").andExpect { status { isConflict() }; jsonPath("$.code") { value("already_decided") } }
        disburse(c, loan, "otieno").andExpect { status { isConflict() }; jsonPath("$.code") { value("not_approved") } }
        decide(c, loan, "otieno").andExpect { status { isOk() }; jsonPath("$.status") { value("APPROVED") } }

        // Only the treasurer pays out, and only money the group has.
        disburse(c, loan, "akinyi").andExpect { status { isForbidden() } }
        disburse(c, loan, "otieno").andExpect { status { isConflict() }; jsonPath("$.code") { value("insufficient_funds") } }
        contribute(c, "njeri", "5000")
        disburse(c, loan, "otieno").andExpect { status { isOk() }; jsonPath("$.status") { value("DISBURSED") } }
        disburse(c, loan, "otieno").andExpect { status { isOk() } } // replay: no second payout
        assertEquals(mapOf("CASH" to 3000.0, "LOAN-4" to 3090.0, "INTEREST" to 90.0, "SAVINGS-4" to 1000.0, "SAVINGS-5" to 5000.0), balances(c).filterValues { it != 0.0 })

        val repay = { amount: String, key: String ->
            postJson("/api/groups/${c.id}/repayments", "otieno", """{"memberId":"${c.ids["kamau"]}","amount":$amount,"reference":"cash"}""", key)
        }
        repay("3090.01", "repay-0001").andExpect { status { isEqualTo(422) }; jsonPath("$.code") { value("overpayment") } }
        repay("1000", "repay-0002").andExpect { status { isCreated() } }
        repay("2090", "repay-0003").andExpect { status { isCreated() } }
        getAs("/api/groups/${c.id}/loans", "kamau").andExpect { jsonPath("$[0].status") { value("REPAID") } }
        repay("1", "repay-0004").andExpect { status { isConflict() }; jsonPath("$.code") { value("no_loan") } }
        assertEquals(6090.0, balances(c)["CASH"])
    }

    @Test
    fun `officials cannot approve their own loans, and one rejection ends a request`() {
        val c = newGroup()
        contribute(c, "otieno", "2000")
        contribute(c, "njeri", "2000")
        val own = request(c, "otieno", "1000").andExpect { status { isCreated() } }.body().at<String>("$.id")
        decide(c, own, "otieno").andExpect { status { isForbidden() } }

        val other = request(c, "njeri", "1000").andExpect { status { isCreated() } }.body().at<String>("$.id")
        decide(c, other, "akinyi", "REJECT").andExpect { status { isOk() }; jsonPath("$.status") { value("REJECTED") } }
        decide(c, other, "wanjiru").andExpect { status { isConflict() } }
        request(c, "njeri", "500").andExpect { status { isCreated() } } // a rejected loan is not "open"
    }

    @Test
    fun `members see only their own loans, officials see all`() {
        val c = newGroup()
        contribute(c, "kamau", "1000")
        contribute(c, "njeri", "1000")
        request(c, "kamau", "500")
        request(c, "njeri", "500")
        assertEquals(1, getAs("/api/groups/${c.id}/loans", "kamau").body().at<List<Any>>("$").size)
        assertEquals(2, getAs("/api/groups/${c.id}/loans", "akinyi").body().at<List<Any>>("$").size)
        getAs("/api/groups/${c.id}/loans", "stranger").andExpect { status { isNotFound() } }
    }
}
