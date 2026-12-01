package rs.pametnakupovina.backend.shoppinglist;

import java.math.BigDecimal;
import java.math.RoundingMode;

/**
 * The arithmetic of PostgreSQL's NUMERIC where Java's differs, for the plan
 * worked out in memory (arhitektura, faza 3): a quotient has as many digits
 * as the database gives it ({@code select_div_scale} in numeric.c), so that
 * {@code CEIL(a / b)} and a comparison of a quotient come out the same, and
 * {@code ROUND} goes half away from zero. Sums and products are exact in
 * both, with the same scale.
 */
final class PgNumeric {

    private static final int MIN_SIG_DIGITS = 16;
    private static final int DEC_DIGITS = 4;
    private static final int MAX_DISPLAY_SCALE = 1000;

    private PgNumeric() {
    }

    /** {@code a / b}; null when either is null or b is zero (as after NULLIF). */
    static BigDecimal divide(BigDecimal a, BigDecimal b) {
        if (a == null || b == null || b.signum() == 0) {
            return null;
        }
        int[] first = weight(a);
        int[] second = weight(b);
        int quotientWeight = first[0] - second[0];
        if (first[1] <= second[1]) {
            quotientWeight--;
        }
        int scale = MIN_SIG_DIGITS - quotientWeight * DEC_DIGITS;
        scale = Math.max(scale, Math.max(a.scale(), 0));
        scale = Math.max(scale, Math.max(b.scale(), 0));
        scale = Math.max(scale, 0);
        scale = Math.min(scale, MAX_DISPLAY_SCALE);
        return a.divide(b, scale, RoundingMode.HALF_UP);
    }

    /** The weight and first digit of a NUMERIC, in its base of 10,000. */
    private static int[] weight(BigDecimal value) {
        if (value.signum() == 0) {
            return new int[]{0, 0};
        }
        BigDecimal size = value.abs();
        int exponent = size.precision() - size.scale() - 1;
        int weight = Math.floorDiv(exponent, DEC_DIGITS);
        int firstDigit = size.movePointLeft(weight * DEC_DIGITS).intValue();
        return new int[]{weight, firstDigit};
    }

    /** {@code CEIL(value)}. */
    static BigDecimal ceil(BigDecimal value) {
        return value == null ? null : value.setScale(0, RoundingMode.CEILING);
    }

    /** {@code ROUND(value, scale)}: half away from zero. */
    static BigDecimal round(BigDecimal value, int scale) {
        return value == null ? null : value.setScale(scale, RoundingMode.HALF_UP);
    }

    /** {@code a * b}, null when either is null. */
    static BigDecimal times(BigDecimal a, BigDecimal b) {
        return a == null || b == null ? null : a.multiply(b);
    }
}
