package ke.chamacore.common

import java.math.BigDecimal
import java.math.RoundingMode

/** Kenyan shillings as integer cents; never floating point. */
object Money {
    /** One million shillings: far above any M-Pesa transaction, a guard against typos and abuse. */
    const val MAX_CENTS = 100_000_000L

    fun toCents(amount: BigDecimal): Long {
        require(amount.stripTrailingZeros().scale() <= 2) { "amounts have at most 2 decimal places" }
        val cents = amount.movePointRight(2).setScale(0, RoundingMode.UNNECESSARY).longValueExact()
        require(cents > 0) { "amount must be positive" }
        require(cents <= MAX_CENTS) { "amount is above the KES 1,000,000 limit" }
        return cents
    }

    fun parse(text: String): Long = toCents(
        text.trim().toBigDecimalOrNull() ?: throw IllegalArgumentException("not an amount: '$text'"),
    )

    fun toKes(cents: Long): BigDecimal = BigDecimal.valueOf(cents, 2)
}
