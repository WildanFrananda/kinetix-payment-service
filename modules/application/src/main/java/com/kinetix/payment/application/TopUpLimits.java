package com.kinetix.payment.application;

import com.kinetix.payment.domain.entity.PaymentTransaction.PaymentMethod;
import com.kinetix.payment.domain.exception.InvalidArgumentException;
import java.math.BigDecimal;
import java.math.RoundingMode;

public record TopUpLimits(
    BigDecimal minimumQrisAmount,
    BigDecimal minimumVaAmount,
    BigDecimal maximumTopUp,
    BigDecimal maximumCustomerBalance,
    BigDecimal vaAdminFee,
    int qrisAdminFeeBps,
    int maximumPendingCount,
    int vaExpiryMinutes,
    int qrisExpiryMinutes
) {
    private static final BigDecimal LEDGER_CEILING = new BigDecimal("9999999999.99");
    private static final BigDecimal BPS_DENOMINATOR = new BigDecimal("10000");
    private static final int MAX_BPS = 10_000;
    private static final int LEDGER_SCALE = 2;

    public TopUpLimits {
        requireWholeRupiah(minimumQrisAmount, "the smallest QRIS top-up", false);
        requireWholeRupiah(minimumVaAmount, "the smallest virtual-account top-up", false);
        requireWholeRupiah(maximumTopUp, "the largest single top-up", false);
        requireWholeRupiah(maximumCustomerBalance, "the largest customer wallet balance", false);
        requireWholeRupiah(vaAdminFee, "the virtual-account top-up admin fee", true);

        if (qrisAdminFeeBps < 0 || qrisAdminFeeBps > MAX_BPS) {
            throw new InvalidArgumentException(
                "the QRIS top-up admin fee in basis points must be between 0 and " + MAX_BPS
            );
        }

        if (maximumPendingCount < 1) {
            throw new InvalidArgumentException("the maximum number of pending top-ups must be at least 1");
        }

        if (vaExpiryMinutes < 1) {
            throw new InvalidArgumentException("the virtual-account top-up expiry must be at least 1 minute");
        }

        if (qrisExpiryMinutes < 1) {
            throw new InvalidArgumentException("the QRIS top-up expiry must be at least 1 minute");
        }

        if (maximumTopUp.compareTo(minimumQrisAmount) < 0) {
            throw new InvalidArgumentException(
                "the largest single top-up, " + maximumTopUp.toPlainString()
                    + ", is below the smallest QRIS top-up, " + minimumQrisAmount.toPlainString()
            );
        }

        if (maximumTopUp.compareTo(minimumVaAmount) < 0) {
            throw new InvalidArgumentException(
                "the largest single top-up, " + maximumTopUp.toPlainString()
                    + ", is below the smallest virtual-account top-up, " + minimumVaAmount.toPlainString()
            );
        }

        if (maximumTopUp.compareTo(maximumCustomerBalance) > 0) {
            throw new InvalidArgumentException(
                "a top-up of " + maximumTopUp.toPlainString() + " could never be credited to a wallet "
                    + "that may hold at most " + maximumCustomerBalance.toPlainString()
            );
        }

        if (maximumTopUp.add(vaAdminFee).compareTo(LEDGER_CEILING) > 0) {
            throw new InvalidArgumentException(
                "the largest virtual-account charge exceeds the ledger's numeric(12,2) ceiling"
            );
        }

        BigDecimal maxQrisFee = qrisFeeFor(maximumTopUp, qrisAdminFeeBps);
        if (maximumTopUp.add(maxQrisFee).compareTo(LEDGER_CEILING) > 0) {
            throw new InvalidArgumentException(
                "the largest QRIS charge exceeds the ledger's numeric(12,2) ceiling"
            );
        }
    }

    public BigDecimal minimumFor(PaymentMethod method) {
        return switch (method) {
            case MIDTRANS_VA -> minimumVaAmount;
            case MIDTRANS_QRIS -> minimumQrisAmount;
            default -> throw new InvalidArgumentException("a top-up is paid by virtual account or QRIS");
        };
    }

    public BigDecimal adminFeeFor(PaymentMethod method, BigDecimal amount) {
        BigDecimal fee = switch (method) {
            case MIDTRANS_VA -> vaAdminFee;
            case MIDTRANS_QRIS -> qrisFeeFor(amount, qrisAdminFeeBps);
            default -> throw new InvalidArgumentException("a top-up is paid by virtual account or QRIS");
        };
        return fee.setScale(LEDGER_SCALE, RoundingMode.UNNECESSARY);
    }

    public int expiryMinutesFor(PaymentMethod method) {
        return switch (method) {
            case MIDTRANS_VA -> vaExpiryMinutes;
            case MIDTRANS_QRIS -> qrisExpiryMinutes;
            default -> throw new InvalidArgumentException("a top-up is paid by virtual account or QRIS");
        };
    }

    private static BigDecimal qrisFeeFor(BigDecimal amount, int bps) {
        if (bps == 0) {
            return BigDecimal.ZERO;
        }

        return amount.multiply(BigDecimal.valueOf(bps))
            .divide(BPS_DENOMINATOR, 0, RoundingMode.CEILING);
    }

    private static void requireWholeRupiah(BigDecimal value, String what, boolean allowZero) {
        if (value == null || (allowZero ? value.signum() < 0 : value.signum() <= 0)) {
            throw new InvalidArgumentException(
                what + (allowZero ? " must be zero or positive" : " must be a positive amount")
            );
        }

        if (value.stripTrailingZeros().scale() > 0) {
            throw new InvalidArgumentException(what + " must be a whole rupiah amount, not " + value.toPlainString());
        }

        if (value.compareTo(LEDGER_CEILING) > 0) {
            throw new InvalidArgumentException(
                what + ", " + value.toPlainString() + ", does not fit the ledger's numeric(12,2) columns"
            );
        }
    }
}
