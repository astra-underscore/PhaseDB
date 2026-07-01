package com.phase.db.model;

import java.math.BigDecimal;
import java.util.Comparator;

/**
 * A single M subscript: either a canonical number or a string.
 *
 * <h2>Canonical numeric form</h2>
 * M defines a "canonical number" as a numeric string with exactly one
 * representation: no leading zeros (except a single {@code 0} before a
 * decimal point), no leading {@code +}, no trailing {@code .}, no trailing
 * zeros after a decimal point, and no exponent notation. Examples:
 * <pre>
 *   "1", "23", "-4", "0", "1.5", "-0.25"     → canonical
 *   "1.0", "01", "+1", "1.50", "1E2", " 1"   → NOT canonical (plain strings)
 * </pre>
 * The distinction matters because M treats {@code ^A(1)} and {@code ^A("1.0")}
 * as different subscripts that happen to look numerically equal — only the
 * canonical form gets numeric collation.
 *
 * <p>{@link #of(String)} is the only public entry point and performs this
 * canonical check, returning a {@link NumericSub} or {@link StringSub}
 * accordingly. There is deliberately no public constructor for either record
 * that bypasses this check — going through {@code of} keeps "is this
 * canonical" decided in exactly one place.
 */
public sealed interface Subscript permits NumericSub, StringSub {

    /** The on-disk / display string form of this subscript, exactly as M would print it. */
    String asString();

    /**
     * Classify a raw subscript string as numeric or string form, per M's
     * canonical-number rule.
     */
    static Subscript of(String raw) {
        if (raw == null) throw new NullPointerException("subscript string");
        if (isCanonicalNumber(raw)) {
            return new NumericSub(new BigDecimal(raw), raw);
        }
        return new StringSub(raw);
    }

    /** Convenience factory for callers building subscripts from a known numeric value. */
    static Subscript of(long n) {
        return new NumericSub(BigDecimal.valueOf(n), Long.toString(n));
    }

    /**
     * True iff {@code s} is the unique canonical representation of some number —
     * i.e. parsing it and re-rendering it through M's number-to-string rules
     * would reproduce {@code s} exactly.
     *
     * <p>Canonical grammar (no whitespace anywhere):
     * <pre>
     *   ["-"] digits ["." digits]
     * </pre>
     * with the additional constraints: no leading zero in the integer part
     * unless the integer part is exactly "0"; if a fractional part is
     * present it must be non-empty and must not end in "0"; "-0" and
     * "-0.xxx" are not canonical ("0" has no negative form in M); a bare
     * "-" or "." alone is not canonical.
     */
    private static boolean isCanonicalNumber(String s) {
        int n = s.length();
        if (n == 0) return false;

        int i = 0;
        boolean negative = false;
        if (s.charAt(0) == '-') {
            negative = true;
            i = 1;
            if (i == n) return false; // bare "-"
        }

        int intStart = i;
        while (i < n && Character.isDigit(s.charAt(i))) i++;
        int intLen = i - intStart;
        if (intLen == 0) return false; // no integer digits at all (e.g. ".5", "-.5")

        // No leading zero unless the whole integer part is "0".
        if (intLen > 1 && s.charAt(intStart) == '0') return false;

        boolean negativeZeroInt = negative && intLen == 1 && s.charAt(intStart) == '0';

        if (i == n) {
            // Pure integer. "-0" is not canonical (no negative zero in M).
            return !negativeZeroInt;
        }

        if (s.charAt(i) != '.') return false; // trailing junk that isn't a decimal point
        i++;
        int fracStart = i;
        while (i < n && Character.isDigit(s.charAt(i))) i++;
        int fracLen = i - fracStart;
        if (i != n) return false;             // trailing junk after the fractional digits
        if (fracLen == 0) return false;        // "1." is not canonical
        if (s.charAt(n - 1) == '0') return false; // trailing zero in fraction
        // "-0.xxx" with a nonzero fraction IS valid (e.g. "-0.5"); only "-0" the
        // pure-integer case above is excluded.
        return true;
    }

    /**
     * Total order over {@link Subscript}: all {@link NumericSub} values sort
     * before all {@link StringSub} values; within each group, numerics sort
     * numerically and strings sort lexicographically (by raw UTF-16 code unit,
     * matching M's standard collation for non-numeric subscripts).
     */
    Comparator<Subscript> ORDER = (a, b) -> {
        boolean aNum = a instanceof NumericSub;
        boolean bNum = b instanceof NumericSub;
        if (aNum && bNum) {
            return ((NumericSub) a).n().compareTo(((NumericSub) b).n());
        }
        if (aNum != bNum) {
            return aNum ? -1 : 1; // numerics first
        }
        return ((StringSub) a).s().compareTo(((StringSub) b).s());
    };
}
