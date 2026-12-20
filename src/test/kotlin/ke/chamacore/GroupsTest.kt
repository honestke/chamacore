package ke.chamacore

import org.junit.jupiter.api.Test
import org.springframework.test.web.servlet.get
import kotlin.test.assertEquals
import kotlin.test.assertNull

class GroupsTest : IntegrationTest() {
    @Test
    fun `the API needs a signed-in user`() {
        mvc.get("/api/groups/${java.util.UUID.randomUUID()}").andExpect { status { isUnauthorized() } }
        postJson("/api/groups", null, "{}").andExpect { status { isUnauthorized() } }
    }

    @Test
    fun `the creator becomes chair and other people cannot even see the group`() {
        val c = newGroup()
        getAs("/api/groups/${c.id}", "wanjiru").andExpect {
            status { isOk() }
            jsonPath("$.accountCode") { value(c.code) }
            jsonPath("$.contributionKes") { value(1000.0) }
        }
        getAs("/api/groups/${c.id}", "stranger").andExpect { status { isNotFound() } }
        getAs("/api/groups/${c.id}/members", "stranger").andExpect { status { isNotFound() } }
    }

    @Test
    fun `phone numbers are visible to officials only`() {
        val c = newGroup()
        val asMember = getAs("/api/groups/${c.id}/members", "kamau").andExpect { status { isOk() } }.body()
        val asOfficial = getAs("/api/groups/${c.id}/members", "akinyi").andExpect { status { isOk() } }.body()
        assertEquals(5, asMember.at<List<Any>>("$").size)
        assertNull(asMember.at<Any?>("$[0].phone"))
        assertEquals("254711000001", asOfficial.at("$[0].phone"))
    }

    @Test
    fun `only the chair and secretary add members, and there is one chair`() {
        val c = newGroup()
        val newbie = """{"subject":"${user("baraka")}","name":"Baraka","phone":"254722000099","role":"MEMBER"}"""
        postJson("/api/groups/${c.id}/members", "kamau", newbie).andExpect { status { isForbidden() } }
        postJson("/api/groups/${c.id}/members", "otieno", newbie).andExpect { status { isForbidden() } }
        postJson("/api/groups/${c.id}/members", "akinyi", newbie).andExpect {
            status { isCreated() }
            jsonPath("$.memberNo") { value(6) }
        }
        postJson("/api/groups/${c.id}/members", "akinyi", newbie).andExpect {
            status { isConflict() }
            jsonPath("$.code") { value("already_member") }
        }
        val chair = """{"subject":"${user("coup")}","name":"Coup","phone":"254722000098","role":"CHAIR"}"""
        postJson("/api/groups/${c.id}/members", "wanjiru", chair).andExpect { status { isForbidden() } }
    }

    @Test
    fun `input is validated and account codes are unique`() {
        val c = newGroup()
        postJson(
            "/api/groups", "someone",
            """{"name":"X","accountCode":"bad code","contributionAmount":-5,"maxLoanMultiple":50,"chairName":"A","chairPhone":"0711"}""",
        ).andExpect { status { isBadRequest() } }
        postJson(
            "/api/groups", "someone",
            """{"name":"Copycat","accountCode":"${c.code}","contributionAmount":500,"maxLoanMultiple":2,"chairName":"Ali","chairPhone":"254711999999"}""",
        ).andExpect {
            status { isConflict() }
            jsonPath("$.code") { value("account_code_taken") }
        }
    }

    @Test
    fun `responses carry security headers and errors do not leak internals`() {
        getAs("/api/groups/not-a-uuid", "wanjiru").andExpect {
            status { isBadRequest() }
            header { string("X-Content-Type-Options", "nosniff") }
            header { string("X-Frame-Options", "DENY") }
            header { exists("Content-Security-Policy") }
            content { string(org.hamcrest.Matchers.not(org.hamcrest.Matchers.containsString("Exception"))) }
        }
    }
}
