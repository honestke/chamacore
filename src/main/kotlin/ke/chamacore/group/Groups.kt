package ke.chamacore.group

import ke.chamacore.audit.AuditLog
import ke.chamacore.common.Forbidden
import ke.chamacore.common.Money
import ke.chamacore.common.NotFound
import ke.chamacore.ledger.AccountType
import ke.chamacore.ledger.Accounts
import ke.chamacore.ledger.Ledger
import org.springframework.dao.DuplicateKeyException
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.math.BigDecimal
import java.sql.ResultSet
import java.util.UUID

enum class Role {
    CHAIR,
    TREASURER,
    SECRETARY,
    MEMBER,
    ;

    val official get() = this != MEMBER
}

data class Group(
    val id: UUID,
    val name: String,
    val accountCode: String,
    val contributionCents: Long,
    val interestRateBps: Int,
    val maxLoanMultiple: BigDecimal,
)

data class Member(
    val id: UUID,
    val groupId: UUID,
    val memberNo: Int,
    val subject: String,
    val name: String,
    val phone: String,
    val role: Role,
    val active: Boolean,
)

data class NewGroup(
    val name: String,
    val accountCode: String,
    val contributionCents: Long,
    val interestRateBps: Int,
    val maxLoanMultiple: BigDecimal,
    val chairName: String,
    val chairPhone: String,
)

data class NewMember(val subject: String, val name: String, val phone: String, val role: Role)

@Service
class Groups(private val jdbc: JdbcClient, private val ledger: Ledger, private val audit: AuditLog) {
    @Transactional
    fun create(input: NewGroup, creator: String): Pair<Group, Member> {
        val id = UUID.randomUUID()
        try {
            jdbc.sql(
                """insert into chama_groups (id, name, account_code, contribution_cents, interest_rate_bps, max_loan_multiple, created_by)
                   values (:id, :name, :code, :c, :bps, :mult, :by)""",
            )
                .param("id", id)
                .param("name", input.name)
                .param("code", input.accountCode)
                .param("c", input.contributionCents)
                .param("bps", input.interestRateBps)
                .param("mult", input.maxLoanMultiple)
                .param("by", creator)
                .update()
        } catch (e: DuplicateKeyException) {
            throw ke.chamacore.common.Conflict("account_code_taken", "the account code ${input.accountCode} is already used")
        }
        ledger.createAccount(id, Accounts.CASH, "M-Pesa paybill and cash", AccountType.ASSET)
        ledger.createAccount(id, Accounts.INTEREST_INCOME, "Loan interest", AccountType.INCOME)
        ledger.createAccount(id, Accounts.SUSPENSE, "Unmatched payments", AccountType.LIABILITY)
        val chair = insertMember(id, NewMember(creator, input.chairName, input.chairPhone, Role.CHAIR))
        audit.record(id, creator, "group.created", mapOf("name" to input.name, "accountCode" to input.accountCode))
        return group(id) to chair
    }

    @Transactional
    fun addMember(groupId: UUID, actor: Member, input: NewMember): Member {
        Access.requireRole(actor, Role.CHAIR, Role.SECRETARY)
        if (input.role == Role.CHAIR) throw Forbidden("a group has one chair")
        val member = try {
            insertMember(groupId, input)
        } catch (e: DuplicateKeyException) {
            throw ke.chamacore.common.Conflict("already_member", "this person or phone number is already in the group")
        }
        audit.record(groupId, actor.subject, "member.added", mapOf("memberNo" to member.memberNo, "role" to member.role.name))
        return member
    }

    private fun insertMember(groupId: UUID, input: NewMember): Member {
        ledger.lock(groupId)
        val no = jdbc.sql("select coalesce(max(member_no), 0) + 1 from members where group_id = :g")
            .param("g", groupId)
            .query(Int::class.javaObjectType)
            .single()
        val id = UUID.randomUUID()
        jdbc.sql(
            """insert into members (id, group_id, member_no, subject, name, phone, role)
               values (:id, :g, :no, :sub, :name, :phone, :role)""",
        )
            .param("id", id)
            .param("g", groupId)
            .param("no", no)
            .param("sub", input.subject)
            .param("name", input.name)
            .param("phone", input.phone)
            .param("role", input.role.name)
            .update()
        ledger.createAccount(groupId, Accounts.savings(no), "Savings of member $no", AccountType.LIABILITY, id)
        ledger.createAccount(groupId, Accounts.loan(no), "Loan to member $no", AccountType.ASSET, id)
        return Member(id, groupId, no, input.subject, input.name, input.phone, input.role, true)
    }

    fun group(id: UUID): Group =
        jdbc.sql("select * from chama_groups where id = :id")
            .param("id", id)
            .query { rs, _ ->
                Group(
                    rs.getObject("id", UUID::class.java),
                    rs.getString("name"),
                    rs.getString("account_code"),
                    rs.getLong("contribution_cents"),
                    rs.getInt("interest_rate_bps"),
                    rs.getBigDecimal("max_loan_multiple"),
                )
            }
            .optional()
            .orElseThrow { NotFound("group") }

    fun groupByAccountCode(code: String): Group? =
        jdbc.sql("select id from chama_groups where account_code = :c")
            .param("c", code)
            .query(UUID::class.java)
            .optional()
            .map { group(it) }
            .orElse(null)

    fun members(groupId: UUID): List<Member> =
        jdbc.sql("select * from members where group_id = :g order by member_no").param("g", groupId).query { rs, _ -> member(rs) }.list()

    fun member(groupId: UUID, memberId: UUID): Member =
        jdbc.sql("select * from members where group_id = :g and id = :id")
            .param("g", groupId)
            .param("id", memberId)
            .query { rs, _ -> member(rs) }
            .optional()
            .orElseThrow { NotFound("member") }

    fun memberByNo(groupId: UUID, no: Int): Member? =
        jdbc.sql("select * from members where group_id = :g and member_no = :no")
            .param("g", groupId)
            .param("no", no)
            .query { rs, _ -> member(rs) }
            .optional()
            .orElse(null)

    fun memberBySubject(groupId: UUID, subject: String): Member? =
        jdbc.sql("select * from members where group_id = :g and subject = :s")
            .param("g", groupId)
            .param("s", subject)
            .query { rs, _ -> member(rs) }
            .optional()
            .orElse(null)

    private fun member(rs: ResultSet) = Member(
        rs.getObject("id", UUID::class.java),
        rs.getObject("group_id", UUID::class.java),
        rs.getInt("member_no"),
        rs.getString("subject"),
        rs.getString("name"),
        rs.getString("phone"),
        Role.valueOf(rs.getString("role")),
        rs.getString("status") == "ACTIVE",
    )

    companion object {
        fun kes(cents: Long) = Money.toKes(cents).toPlainString()
    }
}

/** Group-scoped authorisation: roles come from the group's own records, never from the token. */
@Service
class Access(private val groups: Groups) {
    /** The caller's active membership. Non-members get "not found", so group ids cannot be probed. */
    fun member(groupId: UUID, subject: String): Member {
        val m = groups.memberBySubject(groupId, subject)
        if (m == null || !m.active) throw NotFound("group")
        return m
    }

    companion object {
        fun requireRole(member: Member, vararg roles: Role) {
            if (member.role !in roles) throw Forbidden("this needs one of: ${roles.joinToString { it.name.lowercase() }}")
        }

        fun requireOfficial(member: Member) {
            if (!member.role.official) throw Forbidden("only group officials can do this")
        }
    }
}
