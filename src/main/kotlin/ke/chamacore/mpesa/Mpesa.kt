package ke.chamacore.mpesa

import com.fasterxml.jackson.annotation.JsonProperty
import jakarta.servlet.http.HttpServletRequest
import ke.chamacore.audit.AuditLog
import ke.chamacore.common.Money
import ke.chamacore.config.ChamaProperties
import ke.chamacore.group.Groups
import ke.chamacore.group.Member
import ke.chamacore.ledger.Accounts
import ke.chamacore.ledger.Ledger
import ke.chamacore.ledger.Line
import ke.chamacore.loan.Payments
import org.springframework.http.HttpStatus
import org.springframework.http.ResponseEntity
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.security.web.util.matcher.IpAddressMatcher
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RestController
import java.security.MessageDigest
import java.util.UUID

/** Safaricom Daraja C2B callback body (the fields ChamaCore uses). */
data class C2BCallback(
    @JsonProperty("TransactionType") val transactionType: String? = null,
    @JsonProperty("TransID") val transId: String = "",
    @JsonProperty("TransTime") val transTime: String? = null,
    @JsonProperty("TransAmount") val transAmount: String = "",
    @JsonProperty("BusinessShortCode") val businessShortCode: String = "",
    @JsonProperty("BillRefNumber") val billRefNumber: String = "",
    @JsonProperty("MSISDN") val msisdn: String? = null,
)

data class C2BResponse(
    @JsonProperty("ResultCode") val resultCode: String,
    @JsonProperty("ResultDesc") val resultDesc: String,
) {
    companion object {
        val ACCEPTED = C2BResponse("0", "Accepted")
        val INVALID_ACCOUNT = C2BResponse("C2B00012", "Rejected: invalid account number")
        val INVALID_AMOUNT = C2BResponse("C2B00013", "Rejected: invalid amount")
    }
}

/**
 * Account numbers members type on the paybill: "<GROUP>.<member no>" for savings
 * and "<GROUP>.<member no>.LOAN" for loan repayments ("-" or a space also work).
 */
data class AccountRef(val groupCode: String, val memberNo: Int?, val loan: Boolean) {
    companion object {
        private val PATTERN = Regex("""^([A-Z0-9]{3,12})(?:[.\- ](\d{1,5}))?(?:[.\- ](LOAN))?$""")

        fun parse(raw: String): AccountRef? {
            val m = PATTERN.matchEntire(raw.trim().uppercase()) ?: return null
            val no = m.groupValues[2].takeIf { it.isNotEmpty() }?.toInt()
            val loan = m.groupValues[3].isNotEmpty()
            if (loan && no == null) return null
            return AccountRef(m.groupValues[1], no, loan)
        }
    }
}

@Service
class MpesaService(
    private val jdbc: JdbcClient,
    private val groups: Groups,
    private val ledger: Ledger,
    private val payments: Payments,
    private val audit: AuditLog,
) {
    fun validate(cb: C2BCallback): C2BResponse {
        runCatching { Money.parse(cb.transAmount) }.getOrNull() ?: return C2BResponse.INVALID_AMOUNT
        val ref = AccountRef.parse(cb.billRefNumber) ?: return C2BResponse.INVALID_ACCOUNT
        val group = groups.groupByAccountCode(ref.groupCode) ?: return C2BResponse.INVALID_ACCOUNT
        if (ref.memberNo != null && groups.memberByNo(group.id, ref.memberNo)?.active != true) return C2BResponse.INVALID_ACCOUNT
        return C2BResponse.ACCEPTED
    }

    /**
     * Records a confirmed payment exactly once per M-Pesa transaction id. Money is
     * never dropped: payments that can't be matched to a member go to the group's
     * suspense account for the treasurer to allocate.
     */
    @Transactional
    fun confirm(cb: C2BCallback): String {
        require(cb.transId.matches(Regex("^[A-Z0-9]{8,20}$"))) { "invalid TransID" }
        val cents = Money.parse(cb.transAmount)
        if (receiptExists(cb.transId)) return "duplicate"
        val ref = AccountRef.parse(cb.billRefNumber)
        val group = ref?.let { groups.groupByAccountCode(it.groupCode) }
        if (group == null) {
            // No group to post to: keep the receipt for manual follow-up with Safaricom statements.
            saveReceipt(cb, null, null, cents, "unmatched")
            audit.record(null, "mpesa", "mpesa.unmatched", mapOf("transId" to cb.transId, "billRef" to cb.billRefNumber.take(40)))
            return "unmatched"
        }
        ledger.lock(group.id)
        if (receiptExists(cb.transId)) return "duplicate"
        val member = ref.memberNo?.let { groups.memberByNo(group.id, it) }?.takeIf { it.active }
        val outcome = when {
            member == null -> suspense(group.id, cb, cents)
            ref.loan -> repayment(group.id, member, cb, cents)
            else -> {
                payments.contribute(group.id, member, cents, cb.transId, "mpesa:${cb.transId}", "mpesa", "M-Pesa")
                "contribution"
            }
        }
        saveReceipt(cb, group.id, member?.id, cents, outcome)
        return outcome
    }

    /** Pays the loan first; anything above the outstanding balance becomes savings. */
    private fun repayment(groupId: UUID, member: Member, cb: C2BCallback, cents: Long): String {
        val outstanding = payments.outstanding(groupId, member)
        if (outstanding == 0L) {
            payments.contribute(groupId, member, cents, cb.transId, "mpesa:${cb.transId}", "mpesa", "M-Pesa, no open loan")
            return "contribution"
        }
        val toLoan = minOf(cents, outstanding)
        payments.repay(groupId, member, toLoan, cb.transId, "mpesa:${cb.transId}:loan", "mpesa", "M-Pesa")
        if (cents > toLoan) {
            payments.contribute(groupId, member, cents - toLoan, cb.transId, "mpesa:${cb.transId}:extra", "mpesa", "M-Pesa overpayment")
            return "repayment+contribution"
        }
        return "repayment"
    }

    private fun suspense(groupId: UUID, cb: C2BCallback, cents: Long): String {
        ledger.post(
            groupId, "UNMATCHED_PAYMENT", cb.transId, "mpesa:${cb.transId}", "M-Pesa payment with unknown account '${cb.billRefNumber.take(40)}'", "mpesa",
            listOf(Line(Accounts.CASH, cents), Line(Accounts.SUSPENSE, -cents)),
        )
        audit.record(groupId, "mpesa", "mpesa.suspense", mapOf("transId" to cb.transId, "amountCents" to cents))
        return "suspense"
    }

    private fun receiptExists(transId: String) =
        jdbc.sql("select 1 from mpesa_receipts where trans_id = :t").param("t", transId).query { _, _ -> 1 }.optional().isPresent

    private fun saveReceipt(cb: C2BCallback, groupId: UUID?, memberId: UUID?, cents: Long, outcome: String) {
        jdbc.sql(
            """insert into mpesa_receipts (trans_id, group_id, member_id, bill_ref, amount_cents, outcome)
               values (:t, :g, :m, :ref, :c, :o) on conflict (trans_id) do nothing""",
        )
            .param("t", cb.transId).param("g", groupId).param("m", memberId)
            .param("ref", cb.billRefNumber.take(40)).param("c", cents).param("o", outcome)
            .update()
    }
}

/**
 * Daraja cannot authenticate with a bearer token, so a callback must (1) use the
 * secret token in the URL registered with Safaricom, (2) come from Safaricom's
 * addresses and (3) be for our shortcode. Anything else gets 403 and an audit entry.
 */
@RestController
@RequestMapping("/mpesa/c2b/{token}")
class MpesaController(
    private val service: MpesaService,
    private val props: ChamaProperties,
    private val audit: AuditLog,
) {
    private val allowed = props.mpesa.allowedCidrs.map { IpAddressMatcher(it.trim()) }
    private val token = props.mpesa.callbackToken.toByteArray()

    @PostMapping("/validation")
    fun validation(@PathVariable token: String, @RequestBody cb: C2BCallback, req: HttpServletRequest): ResponseEntity<C2BResponse> {
        rejection(token, cb, req)?.let { return it }
        return ResponseEntity.ok(service.validate(cb))
    }

    @PostMapping("/confirmation")
    fun confirmation(@PathVariable token: String, @RequestBody cb: C2BCallback, req: HttpServletRequest): ResponseEntity<C2BResponse> {
        rejection(token, cb, req)?.let { return it }
        service.confirm(cb)
        return ResponseEntity.ok(C2BResponse.ACCEPTED)
    }

    private fun rejection(given: String, cb: C2BCallback, req: HttpServletRequest): ResponseEntity<C2BResponse>? {
        val reason = when {
            !MessageDigest.isEqual(given.toByteArray(), token) -> "bad token"
            allowed.none { it.matches(req.remoteAddr) } -> "address not allowed"
            cb.businessShortCode != props.mpesa.shortcode -> "wrong shortcode"
            else -> return null
        }
        audit.record(null, "mpesa", "mpesa.rejected", mapOf("reason" to reason, "from" to req.remoteAddr))
        return ResponseEntity.status(HttpStatus.FORBIDDEN).body(C2BResponse("1", "Rejected"))
    }
}
