package com.kinetix.payment.application;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.kinetix.payment.domain.entity.PaymentTransaction.PaymentMethod;
import com.kinetix.payment.domain.exception.InvalidArgumentException;
import java.math.BigDecimal;
import org.junit.jupiter.api.Test;

class TopUpLimitsTest {
    private static final BigDecimal QRIS_MIN = new BigDecimal("1000");
    private static final BigDecimal VA_MIN = new BigDecimal("20000");
    private static final BigDecimal MAX_TOP_UP = new BigDecimal("2000000");
    private static final BigDecimal MAX_BALANCE = new BigDecimal("2000000");
    private static final BigDecimal VA_FEE = new BigDecimal("4500");

    @Test
    void computesFlatVaFeeAndCeilingBasisPointsQrisFeeInWholeRupiah() {
        TopUpLimits limits = defaults();

        assertEquals(new BigDecimal("4500.00"), limits.adminFeeFor(PaymentMethod.MIDTRANS_VA, new BigDecimal("20000")));
        assertEquals(new BigDecimal("4500.00"), limits.adminFeeFor(PaymentMethod.MIDTRANS_VA, MAX_TOP_UP));
        assertEquals(new BigDecimal("7.00"), limits.adminFeeFor(PaymentMethod.MIDTRANS_QRIS, new BigDecimal("1000")));
        assertEquals(new BigDecimal("8.00"), limits.adminFeeFor(PaymentMethod.MIDTRANS_QRIS, new BigDecimal("1001")));
        assertEquals(new BigDecimal("11.00"), limits.adminFeeFor(PaymentMethod.MIDTRANS_QRIS, new BigDecimal("1500")));
        assertEquals(new BigDecimal("350.00"), limits.adminFeeFor(PaymentMethod.MIDTRANS_QRIS, new BigDecimal("50000")));
        assertEquals(new BigDecimal("14000.00"), limits.adminFeeFor(PaymentMethod.MIDTRANS_QRIS, MAX_TOP_UP));
    }

    @Test
    void allowsZeroAdminFees() {
        TopUpLimits free = new TopUpLimits(
            QRIS_MIN,
            VA_MIN,
            MAX_TOP_UP,
            MAX_BALANCE,
            BigDecimal.ZERO,
            0,
            1,
            120,
            15
        );

        assertEquals(new BigDecimal("0.00"), free.adminFeeFor(PaymentMethod.MIDTRANS_VA, VA_MIN));
        assertEquals(new BigDecimal("0.00"), free.adminFeeFor(PaymentMethod.MIDTRANS_QRIS, QRIS_MIN));
    }

    @Test
    void rejectsInvalidStartupBounds() {
        assertThrows(
            InvalidArgumentException.class,
            () -> new TopUpLimits(BigDecimal.ZERO, VA_MIN, MAX_TOP_UP, MAX_BALANCE, VA_FEE, 70, 1, 120, 15)
        );
        assertThrows(
            InvalidArgumentException.class,
            () -> new TopUpLimits(QRIS_MIN, new BigDecimal("2000001"), MAX_TOP_UP, MAX_BALANCE, VA_FEE, 70, 1, 120, 15)
        );
        assertThrows(
            InvalidArgumentException.class,
            () -> new TopUpLimits(QRIS_MIN, VA_MIN, MAX_TOP_UP, MAX_BALANCE, new BigDecimal("-1"), 70, 1, 120, 15)
        );
        assertThrows(
            InvalidArgumentException.class,
            () -> new TopUpLimits(QRIS_MIN, VA_MIN, MAX_TOP_UP, MAX_BALANCE, new BigDecimal("4500.5"), 70, 1, 120, 15)
        );
        assertThrows(
            InvalidArgumentException.class,
            () -> new TopUpLimits(QRIS_MIN, VA_MIN, MAX_TOP_UP, MAX_BALANCE, VA_FEE, -1, 1, 120, 15)
        );
        assertThrows(
            InvalidArgumentException.class,
            () -> new TopUpLimits(QRIS_MIN, VA_MIN, MAX_TOP_UP, MAX_BALANCE, VA_FEE, 10_001, 1, 120, 15)
        );
        assertThrows(
            InvalidArgumentException.class,
            () -> new TopUpLimits(QRIS_MIN, VA_MIN, MAX_TOP_UP, MAX_BALANCE, VA_FEE, 70, 0, 120, 15)
        );
        assertThrows(
            InvalidArgumentException.class,
            () -> new TopUpLimits(QRIS_MIN, VA_MIN, MAX_TOP_UP, MAX_BALANCE, VA_FEE, 70, 1, 0, 15)
        );
        assertThrows(
            InvalidArgumentException.class,
            () -> new TopUpLimits(QRIS_MIN, VA_MIN, MAX_TOP_UP, MAX_BALANCE, VA_FEE, 70, 1, 120, 0)
        );
    }

    private static TopUpLimits defaults() {
        return new TopUpLimits(QRIS_MIN, VA_MIN, MAX_TOP_UP, MAX_BALANCE, VA_FEE, 70, 1, 120, 15);
    }
}
