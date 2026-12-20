package ke.chamacore.loan

import ke.chamacore.audit.AuditLog
import ke.chamacore.common.Conflict
import ke.chamacore.common.Forbidden
import ke.chamacore.common.NotFound
import ke.chamacore.common.Unprocessable
import ke.chamacore.events.Outbox
import ke.chamacore.group.Access
import ke.chamacore.group.Groups
import ke.chamacore.group.Member
import ke.chamacore.group.Role
import ke.chamacore.ledger.Accounts
import ke.chamacore.ledger.Ledger
import ke.chamacore.ledger.Line
import ke.chamacore.ledger.Posted
import org.springframework.dao.DuplicateKeyException
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Propagation
import org.springframework.transaction.annotation.Transactional
import java.math.BigDecimal
import java.math.RoundingMode
import java.time.OffsetDateTime
import java.util.UUID

enum class LoanStatus { REQUESTED, APPROVED, REJECTED, DISBURSED, REPAID }

enum class Decision { APPROVE, REJECT }

data class Loan(
    val id: UUID,
    val groupId: UUID,
    val memberId: UUID,
    val principalCents: Long,
    val interestCents: Long,
    val termMonths: Int,
    val purpose: String,
    val status: LoanStatus,
    val requestedAt: OffsetDateTime,
)

object LoanMath {
    /** Approvals needed from officials other than the borrower (maker-checker). */
    const val APPROVALS_REQUIRED = 2

    /** Flat monthly interest, rounded half-up to the cent. */
    fun flatInterest(principalCents: Long, rateBps: Int, months: Int): Long {
        require(principalCents > 0 && rateBps >= 0 && months > 0)
        return BigDecimal.valueOf(principalCents)
            .multiply(BigDecimal.valueOf(rateBps.toLong() * months))
            .divide(BigDecimal.valueOf(10_000), 0, RoundingMode.HALF_UP)
            .longValueExact()
    }

    /** The most a member may borrow: their savings times the group's multiple, rounded down. */
    fun limit(savingsCents: Long, multiple: BigDecimal): Long =
        if (savingsCents <= 0) 0 else BigDecimal.valueOf(savingsCents).multiply(multiple).setScale(0, RoundingMode.DOWN).longValueExact()
}

@Service
class Payments(
    private val jdbc: JdbcClient,
    private val ledger: Ledger,
    private val groups: Groups,
    private val outbox: Outbox,
    private val audit: AuditLog,
) {
    // ------------------------------------------------------------ contributions

    /** Manual (cash or bank) contribution recorded by the treasurer. */
    @Transactional
    fun recordContribution(groupId: UUID, treasurer: Member, memberId: UUID, cents: Long, reference: String, key: String): Posted {
        Access.requireRole(treasurer, Role.TREASURER)
        val member = groups.member(groupId, memberId)
        if (!member.active) throw Unprocessable("member_inactive", "this member has left the group")
        return contribute(groupId, member, cents, reference, "manual:$key", treasurer.subject, "cash")
    }

    @Transactional(propagation = Propagation.MANDATORY)
    fun contribute(groupId: UUID, member: Member, cents: Long, reference: String, key: String, actor: String, channel: String): Posted {
        val posted = ledger.post(
            groupId, "CONTRIBUTION", reference, key, "Contribution from member ${member.memberNo} ($channel)", actor,
            listOf(Line(Accounts.CASH, cents), Line(Accounts.savings(member.memberNo), -cents)),
        )
        if (!posted.duplicate) {
            outbox.add(groupId, "contribution.received", event(member, cents, reference, posted))
            audit.record(groupId, actor, "contribution.recorded", mapOf("memberNo" to member.memberNo, "amountCents" to cents, "channel" to channel))
        }
        return posted
    }

    // -------------------------------------------------------------------- loans

    @Transactional
    fun requestLoan(groupId: UUID, borrower: Member, principalCents: Long, termMonths: Int, purpose: String): Loan {
        val group = groups.group(groupId)
        val savings = ledger.balance(groupId, Accounts.savings(borrower.memberNo))
        val limit = LoanMath.limit(savings, group.maxLoanMultiple)
        if (principalCents > limit) {
            throw Unprocessable("over_limit", "you can borrow up to KES ${Groups.kes(limit)} (${group.maxLoanMultiple}× your savings)")
        }
        val interest = LoanMath.flatInterest(principalCents, group.interestRateBps, termMonths)
        val id = UUID.randomUUID()
        try {
            jdbc.sql(
                """insert into loans (id, group_id, member_id, principal_cents, interest_cents, term_months, purpose, status)
                   values (:id, :g, :m, :p, :i, :t, :purpose, 'REQUESTED')""",
            )
                .param("id", id).param("g", groupId).param("m", borrower.id).param("p", principalCents)
                .param("i", interest).param("t", termMonths).param("purpose", purpose)
                .update()
        } catch (e: DuplicateKeyException) {
            throw Conflict("open_loan", "you already have a loan that is not repaid")
        }
        outbox.add(groupId, "loan.requested", mapOf("loanId" to id.toString(), "memberId" to borrower.id.toString(), "amountKes" to Groups.kes(principalCents)))
        audit.record(groupId, borrower.subject, "loan.requested", mapOf("loanId" to id.toString(), "principalCents" to principalCents))
        return loan(groupId, id)
    }

    /** Two different officials, neither of them the borrower, must approve; one rejection ends it. */
    @Transactional
    fun decide(groupId: UUID, loanId: UUID, official: Member, decision: Decision): Loan {
        Access.requireOfficial(official)
        val loan = lockLoan(groupId, loanId)
        if (loan.memberId == official.id) throw Forbidden("you cannot decide on your own loan")
        if (loan.status != LoanStatus.REQUESTED) throw Conflict("not_pending", "this loan is ${loan.status.name.lowercase()}")
        try {
            jdbc.sql("insert into loan_decisions (loan_id, official_id, decision) values (:l, :o, :d)")
                .param("l", loanId).param("o", official.id).param("d", decision.name)
                .update()
        } catch (e: DuplicateKeyException) {
            throw Conflict("already_decided", "you have already decided on this loan")
        }
        audit.record(groupId, official.subject, "loan.${decision.name.lowercase()}", mapOf("loanId" to loanId.toString()))
        val next = when {
            decision == Decision.REJECT -> LoanStatus.REJECTED
            approvals(loanId) >= LoanMath.APPROVALS_REQUIRED -> LoanStatus.APPROVED
            else -> return loan
        }
        setStatus(loanId, next)
        outbox.add(groupId, "loan.${next.name.lowercase()}", mapOf("loanId" to loanId.toString(), "memberId" to loan.memberId.toString()))
        return loan(groupId, loanId)
    }

    @Transactional
    fun disburse(groupId: UUID, loanId: UUID, treasurer: Member, key: String): Loan {
        Access.requireRole(treasurer, Role.TREASURER)
        val loan = lockLoan(groupId, loanId)
        val idempotencyKey = "disburse:$loanId"
        if (loan.status == LoanStatus.DISBURSED && ledger.existing(groupId, idempotencyKey) != null) return loan
        if (loan.status != LoanStatus.APPROVED) throw Conflict("not_approved", "only approved loans can be disbursed")
        val borrower = groups.member(groupId, loan.memberId)
        ledger.lock(groupId)
        val cash = ledger.balance(groupId, Accounts.CASH)
        if (cash < loan.principalCents) {
            throw Conflict("insufficient_funds", "the group has KES ${Groups.kes(cash)}, the loan needs KES ${Groups.kes(loan.principalCents)}")
        }
        val lines = buildList {
            add(Line(Accounts.loan(borrower.memberNo), loan.principalCents + loan.interestCents))
            add(Line(Accounts.CASH, -loan.principalCents))
            if (loan.interestCents > 0) add(Line(Accounts.INTEREST_INCOME, -loan.interestCents))
        }
        ledger.post(groupId, "LOAN_DISBURSEMENT", key, idempotencyKey, "Loan to member ${borrower.memberNo}", treasurer.subject, lines)
        jdbc.sql("update loans set status = 'DISBURSED', disbursed_at = now() where id = :id").param("id", loanId).update()
        outbox.add(groupId, "loan.disbursed", mapOf("loanId" to loanId.toString(), "memberId" to borrower.id.toString(), "amountKes" to Groups.kes(loan.principalCents)))
        audit.record(groupId, treasurer.subject, "loan.disbursed", mapOf("loanId" to loanId.toString(), "principalCents" to loan.principalCents))
        return loan(groupId, loanId)
    }

    /** Manual repayment recorded by the treasurer. Overpayments are refused. */
    @Transactional
    fun recordRepayment(groupId: UUID, treasurer: Member, memberId: UUID, cents: Long, reference: String, key: String): Posted {
        Access.requireRole(treasurer, Role.TREASURER)
        val member = groups.member(groupId, memberId)
        val outstanding = outstanding(groupId, member)
        if (outstanding == 0L) throw Conflict("no_loan", "this member has no loan to repay")
        if (cents > outstanding) throw Unprocessable("overpayment", "only KES ${Groups.kes(outstanding)} is outstanding")
        return repay(groupId, member, cents, reference, "manual:$key", treasurer.subject, "cash")
    }

    @Transactional(propagation = Propagation.MANDATORY)
    fun repay(groupId: UUID, member: Member, cents: Long, reference: String, key: String, actor: String, channel: String): Posted {
        val loan = openLoan(member.id) ?: throw Conflict("no_loan", "this member has no loan to repay")
        val posted = ledger.post(
            groupId, "LOAN_REPAYMENT", reference, key, "Loan repayment by member ${member.memberNo} ($channel)", actor,
            listOf(Line(Accounts.CASH, cents), Line(Accounts.loan(member.memberNo), -cents)),
        )
        if (posted.duplicate) return posted
        outbox.add(groupId, "loan.repayment", event(member, cents, reference, posted) + ("loanId" to loan.id.toString()))
        audit.record(groupId, actor, "loan.repayment", mapOf("loanId" to loan.id.toString(), "amountCents" to cents, "channel" to channel))
        if (ledger.balance(groupId, Accounts.loan(member.memberNo)) == 0L) {
            jdbc.sql("update loans set status = 'REPAID', repaid_at = now() where id = :id").param("id", loan.id).update()
            outbox.add(groupId, "loan.repaid", mapOf("loanId" to loan.id.toString(), "memberId" to member.id.toString()))
        }
        return posted
    }

    /** Outstanding balance of the member's disbursed loan (0 if none). */
    fun outstanding(groupId: UUID, member: Member): Long =
        if (openLoan(member.id) == null) 0 else ledger.balance(groupId, Accounts.loan(member.memberNo))

    fun loans(groupId: UUID): List<Loan> =
        jdbc.sql("select * from loans where group_id = :g order by requested_at desc").param("g", groupId).query { rs, _ -> map(rs) }.list()

    fun loan(groupId: UUID, id: UUID): Loan =
        jdbc.sql("select * from loans where group_id = :g and id = :id").param("g", groupId).param("id", id)
            .query { rs, _ -> map(rs) }.optional().orElseThrow { NotFound("loan") }

    private fun openLoan(memberId: UUID): Loan? =
        jdbc.sql("select * from loans where member_id = :m and status = 'DISBURSED'").param("m", memberId)
            .query { rs, _ -> map(rs) }.optional().orElse(null)

    private fun lockLoan(groupId: UUID, id: UUID): Loan =
        jdbc.sql("select * from loans where group_id = :g and id = :id for update").param("g", groupId).param("id", id)
            .query { rs, _ -> map(rs) }.optional().orElseThrow { NotFound("loan") }

    private fun approvals(loanId: UUID): Int =
        jdbc.sql("select count(*) from loan_decisions where loan_id = :l and decision = 'APPROVE'").param("l", loanId)
            .query(Int::class.javaObjectType).single()

    private fun setStatus(loanId: UUID, status: LoanStatus) {
        jdbc.sql("update loans set status = :s where id = :id").param("s", status.name).param("id", loanId).update()
    }

    private fun event(member: Member, cents: Long, reference: String, posted: Posted) = mapOf(
        "memberId" to member.id.toString(),
        "memberNo" to member.memberNo,
        "amountKes" to Groups.kes(cents),
        "reference" to reference,
        "entryId" to posted.entryId.toString(),
    )

    private fun map(rs: java.sql.ResultSet) = Loan(
        rs.getObject("id", UUID::class.java),
        rs.getObject("group_id", UUID::class.java),
        rs.getObject("member_id", UUID::class.java),
        rs.getLong("principal_cents"),
        rs.getLong("interest_cents"),
        rs.getInt("term_months"),
        rs.getString("purpose"),
        LoanStatus.valueOf(rs.getString("status")),
        rs.getObject("requested_at", OffsetDateTime::class.java),
    )
}
