package ke.chamacore.ledger

import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.stereotype.Component
import org.springframework.transaction.annotation.Propagation
import org.springframework.transaction.annotation.Transactional
import java.time.OffsetDateTime
import java.util.UUID

enum class AccountType(val debitNormal: Boolean) {
    ASSET(true),
    LIABILITY(false),
    EQUITY(false),
    INCOME(false),
}

/** Standard accounts every group has; member accounts are SAVINGS-<no> and LOAN-<no>. */
object Accounts {
    const val CASH = "CASH"
    const val INTEREST_INCOME = "INTEREST"
    const val SUSPENSE = "SUSPENSE"

    fun savings(memberNo: Int) = "SAVINGS-$memberNo"

    fun loan(memberNo: Int) = "LOAN-$memberNo"
}

/** One side of a posting: positive debits, negative credits. */
data class Line(val accountCode: String, val amountCents: Long)

data class Posted(val entryId: UUID, val duplicate: Boolean)

data class AccountBalance(val code: String, val name: String, val type: AccountType, val balanceCents: Long)

data class StatementLine(
    val at: OffsetDateTime,
    val kind: String,
    val reference: String,
    val description: String,
    val account: String,
    val amountCents: Long,
)

/**
 * Double-entry ledger. Postings for one group are serialised with an advisory lock,
 * so balance checks and idempotency checks cannot race. The database also refuses
 * unbalanced or edited entries (see V1__schema.sql).
 */
@Component
class Ledger(private val jdbc: JdbcClient) {
    @Transactional(propagation = Propagation.MANDATORY)
    fun lock(groupId: UUID) {
        jdbc.sql("select pg_advisory_xact_lock(hashtextextended(:g, 0))")
            .param("g", groupId.toString())
            .query { _, _ -> 1 }
            .list()
    }

    @Transactional(propagation = Propagation.MANDATORY)
    fun createAccount(groupId: UUID, code: String, name: String, type: AccountType, memberId: UUID? = null) {
        jdbc.sql("insert into accounts (id, group_id, code, name, type, member_id) values (:id, :g, :code, :name, :type, :m)")
            .param("id", UUID.randomUUID())
            .param("g", groupId)
            .param("code", code)
            .param("name", name)
            .param("type", type.name)
            .param("m", memberId)
            .update()
    }

    /**
     * Posts a balanced entry once per idempotency key. A repeated key returns the
     * original entry instead of moving money twice.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    fun post(
        groupId: UUID,
        kind: String,
        reference: String,
        idempotencyKey: String,
        description: String,
        actor: String,
        lines: List<Line>,
    ): Posted {
        require(lines.size >= 2) { "an entry needs at least two lines" }
        require(lines.none { it.amountCents == 0L }) { "zero-amount lines are not allowed" }
        require(lines.sumOf { it.amountCents } == 0L) { "debits and credits must balance" }
        lock(groupId)
        existing(groupId, idempotencyKey)?.let { return Posted(it, duplicate = true) }

        val entryId = UUID.randomUUID()
        jdbc.sql(
            """insert into journal_entries (id, group_id, kind, reference, idempotency_key, description, created_by)
               values (:id, :g, :kind, :ref, :key, :desc, :actor)""",
        )
            .param("id", entryId)
            .param("g", groupId)
            .param("kind", kind)
            .param("ref", reference)
            .param("key", idempotencyKey)
            .param("desc", description)
            .param("actor", actor)
            .update()
        for (line in lines) {
            val inserted = jdbc.sql(
                """insert into journal_lines (entry_id, account_id, amount_cents)
                   select :e, id, :amount from accounts where group_id = :g and code = :code""",
            )
                .param("e", entryId)
                .param("amount", line.amountCents)
                .param("g", groupId)
                .param("code", line.accountCode)
                .update()
            check(inserted == 1) { "unknown account ${line.accountCode}" }
        }
        return Posted(entryId, duplicate = false)
    }

    fun existing(groupId: UUID, idempotencyKey: String): UUID? =
        jdbc.sql("select id from journal_entries where group_id = :g and idempotency_key = :k")
            .param("g", groupId)
            .param("k", idempotencyKey)
            .query(UUID::class.java)
            .optional()
            .orElse(null)

    /** Balance in the account's natural direction (assets positive when debited, others when credited). */
    fun balance(groupId: UUID, code: String): Long =
        jdbc.sql(
            """select a.type, coalesce(sum(l.amount_cents), 0) from accounts a
               left join journal_lines l on l.account_id = a.id
               where a.group_id = :g and a.code = :code group by a.type""",
        )
            .param("g", groupId)
            .param("code", code)
            .query { rs, _ -> natural(AccountType.valueOf(rs.getString(1)), rs.getLong(2)) }
            .optional()
            .orElseThrow { IllegalStateException("unknown account $code") }

    fun trialBalance(groupId: UUID): List<AccountBalance> =
        jdbc.sql(
            """select a.code, a.name, a.type, coalesce(sum(l.amount_cents), 0) from accounts a
               left join journal_lines l on l.account_id = a.id
               where a.group_id = :g group by a.code, a.name, a.type order by a.code""",
        )
            .param("g", groupId)
            .query { rs, _ ->
                val type = AccountType.valueOf(rs.getString(3))
                AccountBalance(rs.getString(1), rs.getString(2), type, natural(type, rs.getLong(4)))
            }
            .list()

    fun statement(groupId: UUID, codes: List<String>): List<StatementLine> =
        jdbc.sql(
            """select e.created_at, e.kind, e.reference, e.description, a.code, a.type, l.amount_cents
               from journal_lines l
               join journal_entries e on e.id = l.entry_id
               join accounts a on a.id = l.account_id
               where a.group_id = :g and a.code in (:codes)
               order by e.created_at, l.id""",
        )
            .param("g", groupId)
            .param("codes", codes)
            .query { rs, _ ->
                StatementLine(
                    rs.getObject(1, OffsetDateTime::class.java),
                    rs.getString(2),
                    rs.getString(3),
                    rs.getString(4),
                    rs.getString(5),
                    natural(AccountType.valueOf(rs.getString(6)), rs.getLong(7)),
                )
            }
            .list()

    private fun natural(type: AccountType, rawDebitMinusCredit: Long) =
        if (type.debitNormal) rawDebitMinusCredit else -rawDebitMinusCredit
}
