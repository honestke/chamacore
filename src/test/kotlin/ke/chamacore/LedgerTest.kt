package ke.chamacore

import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.transaction.support.TransactionTemplate
import java.util.UUID
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class LedgerTest : IntegrationTest() {
    @Autowired lateinit var tx: TransactionTemplate

    @Test
    fun `the treasurer records contributions, once per idempotency key`() {
        val c = newGroup()
        contribute(c, "kamau", "1000", key = "cash-0001").andExpect { status { isCreated() }; jsonPath("$.duplicate") { value(false) } }
        contribute(c, "kamau", "1000", key = "cash-0001").andExpect { status { isCreated() }; jsonPath("$.duplicate") { value(true) } }
        contribute(c, "njeri", "250.50").andExpect { status { isCreated() } }
        assertEquals(mapOf("CASH" to 1250.5, "SAVINGS-4" to 1000.0, "SAVINGS-5" to 250.5), balances(c).filterValues { it != 0.0 })
    }

    @Test
    fun `members cannot record money, and amounts are checked`() {
        val c = newGroup()
        postJson("/api/groups/${c.id}/contributions", "kamau", """{"memberId":"${c.ids["kamau"]}","amount":5000,"reference":"me"}""", "self-0001")
            .andExpect { status { isForbidden() } }
        for (amount in listOf("0", "-100", "10.001", "1000000.01")) {
            contribute(c, "kamau", amount).andExpect { status { isBadRequest() } }
        }
        postJson("/api/groups/${c.id}/contributions", "otieno", """{"memberId":"${c.ids["kamau"]}","amount":10,"reference":"x"}""")
            .andExpect { status { isBadRequest() } } // no Idempotency-Key
        getAs("/api/groups/${c.id}/balances", "kamau").andExpect { status { isForbidden() } }
    }

    @Test
    fun `members see their own statement only`() {
        val c = newGroup()
        contribute(c, "kamau", "700")
        val mine = getAs("/api/groups/${c.id}/members/${c.ids["kamau"]}/statement", "kamau").andExpect { status { isOk() } }.body()
        assertEquals(700.0, mine.at<Number>("$.savingsKes").toDouble())
        assertEquals("CONTRIBUTION", mine.at("$.lines[0].kind"))
        getAs("/api/groups/${c.id}/members/${c.ids["kamau"]}/statement", "njeri").andExpect { status { isForbidden() } }
        getAs("/api/groups/${c.id}/members/${c.ids["kamau"]}/statement", "otieno").andExpect { status { isOk() } }
    }

    @Test
    fun `the database refuses edits and deletes of posted money`() {
        val c = newGroup()
        contribute(c, "kamau", "1000")
        for (sql in listOf(
            "update journal_lines set amount_cents = amount_cents * 10",
            "delete from journal_lines",
            "delete from journal_entries",
            "update audit_log set actor = 'nobody'",
            "truncate journal_lines cascade",
        )) {
            val e = assertFailsWith<Exception>(sql) { jdbc.sql(sql).update() }
            assertContains(rootMessage(e), "append-only")
        }
    }

    @Test
    fun `the database refuses unbalanced and cross-group entries`() {
        val a = newGroup()
        val b = newGroup(code = "B" + a.code.drop(1))
        fun entry(group: String, lines: List<Pair<String, Long>>, lineGroup: String = group) {
            tx.execute {
                val id = UUID.randomUUID()
                jdbc.sql(
                    """insert into journal_entries (id, group_id, kind, reference, idempotency_key, description, created_by)
                       values (:id, :g, 'TEST', 'x', :k, 'x', 'test')""",
                ).param("id", id).param("g", UUID.fromString(group)).param("k", id.toString()).update()
                for ((code, amount) in lines) {
                    jdbc.sql("insert into journal_lines (entry_id, account_id, amount_cents) select :e, id, :a from accounts where group_id = :g and code = :c")
                        .param("e", id).param("a", amount).param("g", UUID.fromString(lineGroup)).param("c", code).update()
                }
            }
        }
        assertContains(rootMessage(assertFailsWith<Exception> { entry(a.id, listOf("CASH" to 100L, "SAVINGS-4" to -99L)) }), "unbalanced")
        assertContains(rootMessage(assertFailsWith<Exception> { entry(a.id, listOf("CASH" to 100L)) }), "unbalanced")
        assertContains(rootMessage(assertFailsWith<Exception> { entry(a.id, emptyList()) }), "no lines")
        assertContains(
            rootMessage(assertFailsWith<Exception> { entry(a.id, listOf("CASH" to 100L, "SAVINGS-4" to -100L), lineGroup = b.id) }),
            "another group",
        )
        entry(a.id, listOf("CASH" to 100L, "SAVINGS-4" to -100L)) // a balanced entry is fine
        assertEquals(1.0, balances(a)["CASH"])
    }

    @Test
    fun `every money action is in the chair's audit trail`() {
        val c = newGroup()
        contribute(c, "kamau", "300")
        val trail = getAs("/api/groups/${c.id}/audit", "wanjiru").andExpect { status { isOk() } }.body()
        val actions: List<String> = trail.at("$[*].action")
        assertTrue("contribution.recorded" in actions && "member.added" in actions && "group.created" in actions, actions.toString())
        getAs("/api/groups/${c.id}/audit", "otieno").andExpect { status { isForbidden() } }
    }
}
