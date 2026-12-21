package ke.chamacore.group

import jakarta.validation.Valid
import jakarta.validation.constraints.DecimalMax
import jakarta.validation.constraints.DecimalMin
import jakarta.validation.constraints.Max
import jakarta.validation.constraints.Min
import jakarta.validation.constraints.NotBlank
import jakarta.validation.constraints.NotNull
import jakarta.validation.constraints.Pattern
import jakarta.validation.constraints.Positive
import jakarta.validation.constraints.Size
import ke.chamacore.audit.AuditLog
import ke.chamacore.audit.AuditRecord
import ke.chamacore.common.Forbidden
import ke.chamacore.common.Money
import ke.chamacore.ledger.AccountBalance
import ke.chamacore.ledger.Accounts
import ke.chamacore.ledger.Ledger
import ke.chamacore.ledger.StatementLine
import ke.chamacore.loan.Decision
import ke.chamacore.loan.Loan
import ke.chamacore.loan.Payments
import org.springframework.http.HttpStatus
import org.springframework.security.core.annotation.AuthenticationPrincipal
import org.springframework.security.oauth2.jwt.Jwt
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestHeader
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.ResponseStatus
import org.springframework.web.bind.annotation.RestController
import java.math.BigDecimal
import java.util.UUID

private const val PHONE = "^254[17][0-9]{8}$"

data class CreateGroupRequest(
    @field:NotBlank @field:Size(min = 3, max = 100) val name: String = "",
    @field:Pattern(regexp = "^[A-Z0-9]{3,12}$", message = "3-12 capital letters or digits") val accountCode: String = "",
    @field:NotNull @field:Positive val contributionAmount: BigDecimal? = null,
    @field:Min(0) @field:Max(2000) val interestRateBps: Int = 100,
    @field:NotNull @field:DecimalMin("0.5") @field:DecimalMax("10") val maxLoanMultiple: BigDecimal? = null,
    @field:NotBlank @field:Size(min = 2, max = 100) val chairName: String = "",
    @field:Pattern(regexp = PHONE, message = "use the 2547XXXXXXXX format") val chairPhone: String = "",
)

data class AddMemberRequest(
    @field:NotBlank @field:Size(max = 200) val subject: String = "",
    @field:NotBlank @field:Size(min = 2, max = 100) val name: String = "",
    @field:Pattern(regexp = PHONE, message = "use the 2547XXXXXXXX format") val phone: String = "",
    @field:NotNull val role: Role? = null,
)

data class MoneyRequest(
    @field:NotNull val memberId: UUID? = null,
    @field:NotNull @field:Positive val amount: BigDecimal? = null,
    @field:NotBlank @field:Size(max = 60) val reference: String = "",
)

data class LoanRequest(
    @field:NotNull @field:Positive val amount: BigDecimal? = null,
    @field:Min(1) @field:Max(36) val termMonths: Int = 0,
    @field:NotBlank @field:Size(min = 3, max = 200) val purpose: String = "",
)

data class DecisionRequest(@field:NotNull val decision: Decision? = null)

data class GroupView(val id: UUID, val name: String, val accountCode: String, val contributionKes: BigDecimal, val interestRateBps: Int, val maxLoanMultiple: BigDecimal)

/** Members see each other's names and roles; phone numbers only reach officials. */
data class MemberView(val id: UUID, val memberNo: Int, val name: String, val role: Role, val active: Boolean, val phone: String?)

data class EntryView(val entryId: UUID, val duplicate: Boolean)

data class LoanView(
    val id: UUID,
    val memberId: UUID,
    val principalKes: BigDecimal,
    val interestKes: BigDecimal,
    val termMonths: Int,
    val purpose: String,
    val status: String,
)

data class StatementView(val memberNo: Int, val savingsKes: BigDecimal, val loanOutstandingKes: BigDecimal, val lines: List<StatementLine>)

private fun Group.view() = GroupView(id, name, accountCode, Money.toKes(contributionCents), interestRateBps, maxLoanMultiple)

private fun Loan.view() = LoanView(id, memberId, Money.toKes(principalCents), Money.toKes(interestCents), termMonths, purpose, status.name)

/** The caller's identity; a token without a subject cannot act on any group. */
private val Jwt.user: String get() = subject?.takeIf { it.isNotBlank() } ?: throw Forbidden("token has no subject")

private fun idempotencyKey(key: String): String {
    require(key.length in 8..100 && key.all { it.isLetterOrDigit() || it in "-_:." }) { "Idempotency-Key must be 8-100 letters, digits or -_:." }
    return key
}

@RestController
@RequestMapping("/api/groups")
class GroupApi(
    private val groups: Groups,
    private val access: Access,
    private val payments: Payments,
    private val ledger: Ledger,
    private val audit: AuditLog,
) {
    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    fun create(@AuthenticationPrincipal jwt: Jwt, @Valid @RequestBody r: CreateGroupRequest): GroupView {
        val input = NewGroup(r.name, r.accountCode, Money.toCents(r.contributionAmount!!), r.interestRateBps, r.maxLoanMultiple!!, r.chairName, r.chairPhone)
        return groups.create(input, jwt.user).first.view()
    }

    @GetMapping("/{groupId}")
    fun get(@AuthenticationPrincipal jwt: Jwt, @PathVariable groupId: UUID): GroupView {
        access.member(groupId, jwt.user)
        return groups.group(groupId).view()
    }

    @GetMapping("/{groupId}/members")
    fun members(@AuthenticationPrincipal jwt: Jwt, @PathVariable groupId: UUID): List<MemberView> {
        val me = access.member(groupId, jwt.user)
        return groups.members(groupId).map { MemberView(it.id, it.memberNo, it.name, it.role, it.active, if (me.role.official) it.phone else null) }
    }

    @PostMapping("/{groupId}/members")
    @ResponseStatus(HttpStatus.CREATED)
    fun addMember(@AuthenticationPrincipal jwt: Jwt, @PathVariable groupId: UUID, @Valid @RequestBody r: AddMemberRequest): MemberView {
        val actor = access.member(groupId, jwt.user)
        val m = groups.addMember(groupId, actor, NewMember(r.subject, r.name, r.phone, r.role!!))
        return MemberView(m.id, m.memberNo, m.name, m.role, m.active, m.phone)
    }

    @PostMapping("/{groupId}/contributions")
    @ResponseStatus(HttpStatus.CREATED)
    fun contribution(
        @AuthenticationPrincipal jwt: Jwt,
        @PathVariable groupId: UUID,
        @RequestHeader("Idempotency-Key") key: String,
        @Valid @RequestBody r: MoneyRequest,
    ): EntryView {
        val actor = access.member(groupId, jwt.user)
        val posted = payments.recordContribution(groupId, actor, r.memberId!!, Money.toCents(r.amount!!), r.reference, idempotencyKey(key))
        return EntryView(posted.entryId, posted.duplicate)
    }

    @GetMapping("/{groupId}/members/{memberId}/statement")
    fun statement(@AuthenticationPrincipal jwt: Jwt, @PathVariable groupId: UUID, @PathVariable memberId: UUID): StatementView {
        val me = access.member(groupId, jwt.user)
        if (me.id != memberId && !me.role.official) throw Forbidden("members can only see their own statement")
        val m = groups.member(groupId, memberId)
        val codes = listOf(Accounts.savings(m.memberNo), Accounts.loan(m.memberNo))
        return StatementView(
            m.memberNo,
            Money.toKes(ledger.balance(groupId, codes[0])),
            Money.toKes(payments.outstanding(groupId, m)),
            ledger.statement(groupId, codes),
        )
    }

    @GetMapping("/{groupId}/balances")
    fun balances(@AuthenticationPrincipal jwt: Jwt, @PathVariable groupId: UUID): List<AccountBalance> {
        Access.requireOfficial(access.member(groupId, jwt.user))
        return ledger.trialBalance(groupId)
    }

    @GetMapping("/{groupId}/audit")
    fun audit(@AuthenticationPrincipal jwt: Jwt, @PathVariable groupId: UUID): List<AuditRecord> {
        Access.requireRole(access.member(groupId, jwt.user), Role.CHAIR)
        return audit.forGroup(groupId)
    }

    // -------------------------------------------------------------------- loans

    @GetMapping("/{groupId}/loans")
    fun loans(@AuthenticationPrincipal jwt: Jwt, @PathVariable groupId: UUID): List<LoanView> {
        val me = access.member(groupId, jwt.user)
        return payments.loans(groupId).filter { me.role.official || it.memberId == me.id }.map { it.view() }
    }

    @PostMapping("/{groupId}/loans")
    @ResponseStatus(HttpStatus.CREATED)
    fun requestLoan(@AuthenticationPrincipal jwt: Jwt, @PathVariable groupId: UUID, @Valid @RequestBody r: LoanRequest): LoanView {
        val me = access.member(groupId, jwt.user)
        return payments.requestLoan(groupId, me, Money.toCents(r.amount!!), r.termMonths, r.purpose).view()
    }

    @PostMapping("/{groupId}/loans/{loanId}/decisions")
    fun decide(
        @AuthenticationPrincipal jwt: Jwt,
        @PathVariable groupId: UUID,
        @PathVariable loanId: UUID,
        @Valid @RequestBody r: DecisionRequest,
    ): LoanView = payments.decide(groupId, loanId, access.member(groupId, jwt.user), r.decision!!).view()

    @PostMapping("/{groupId}/loans/{loanId}/disbursement")
    fun disburse(
        @AuthenticationPrincipal jwt: Jwt,
        @PathVariable groupId: UUID,
        @PathVariable loanId: UUID,
        @RequestHeader("Idempotency-Key") key: String,
    ): LoanView = payments.disburse(groupId, loanId, access.member(groupId, jwt.user), idempotencyKey(key)).view()

    @PostMapping("/{groupId}/repayments")
    @ResponseStatus(HttpStatus.CREATED)
    fun repayment(
        @AuthenticationPrincipal jwt: Jwt,
        @PathVariable groupId: UUID,
        @RequestHeader("Idempotency-Key") key: String,
        @Valid @RequestBody r: MoneyRequest,
    ): EntryView {
        val actor = access.member(groupId, jwt.user)
        val posted = payments.recordRepayment(groupId, actor, r.memberId!!, Money.toCents(r.amount!!), r.reference, idempotencyKey(key))
        return EntryView(posted.entryId, posted.duplicate)
    }
}
