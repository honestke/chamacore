package ke.chamacore

import ke.chamacore.common.Money
import ke.chamacore.loan.LoanMath
import ke.chamacore.mpesa.AccountRef
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import java.math.BigDecimal
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull

class MoneyTest {
    @Test
    fun `converts shillings to cents exactly`() {
        assertEquals(150_000L, Money.toCents(BigDecimal("1500")))
        assertEquals(150_050L, Money.parse("1500.50"))
        assertEquals(1L, Money.parse(" 0.01 "))
        assertEquals(BigDecimal("1500.50"), Money.toKes(150_050))
    }

    @ParameterizedTest
    @ValueSource(strings = ["0", "-5", "1.005", "1000000.01", "abc", "", "1e3x"])
    fun `refuses bad amounts`(text: String) {
        assertFailsWith<IllegalArgumentException> { Money.parse(text) }
    }
}

class LoanMathTest {
    @Test
    fun `flat monthly interest rounds half up`() {
        assertEquals(30_000L, LoanMath.flatInterest(1_000_000, 100, 3)) // KES 10,000 at 1%/month for 3 months = KES 300
        assertEquals(0L, LoanMath.flatInterest(1_000_000, 0, 12))
        assertEquals(1L, LoanMath.flatInterest(50, 100, 1)) // 0.5 cent rounds up
        assertEquals(720_000_000L, LoanMath.flatInterest(Money.MAX_CENTS, 2000, 36)) // largest case fits
    }

    @Test
    fun `loan limit is savings times the multiple, rounded down`() {
        assertEquals(300_000L, LoanMath.limit(100_000, BigDecimal("3")))
        assertEquals(150_001L, LoanMath.limit(100_001, BigDecimal("1.5")))
        assertEquals(0L, LoanMath.limit(0, BigDecimal("3")))
        assertEquals(0L, LoanMath.limit(-500, BigDecimal("3")))
    }
}

class AccountRefTest {
    @Test
    fun `parses the paybill account numbers members type`() {
        assertEquals(AccountRef("UMOJA", 7, false), AccountRef.parse("UMOJA.7"))
        assertEquals(AccountRef("UMOJA", 7, false), AccountRef.parse(" umoja-7 "))
        assertEquals(AccountRef("UMOJA", 12, true), AccountRef.parse("UMOJA 12 LOAN"))
        assertEquals(AccountRef("UMOJA", null, false), AccountRef.parse("UMOJA"))
    }

    @ParameterizedTest
    @ValueSource(strings = ["", "U", "UMOJA.LOAN", "UMOJA.7.LOAN.X", "UMOJA;DROP TABLE", "UMOJA.123456", "ÜMOJA.1"])
    fun `refuses anything else`(raw: String) {
        assertNull(AccountRef.parse(raw))
    }
}
