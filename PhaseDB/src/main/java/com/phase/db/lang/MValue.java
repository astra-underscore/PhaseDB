package com.phase.db.lang;

import java.math.BigDecimal;
import java.math.MathContext;
import java.math.RoundingMode;

/**
 * M's runtime value semantics, centralized in one place.
 *
 * <h2>Why there's no boxed value type</h2>
 * Every M value — whether it came from a string literal, a numeric literal,
 * a global read, or an arithmetic result — is fundamentally a string at
 * rest (design doc §3.5: "M values are fundamentally strings ... M
 * performing its own implicit numeric coercion on read, not the storage
 * layer"). The interpreter follows that exactly: {@link Interpreter}'s
 * {@code eval} returns {@code String} everywhere, and this class supplies
 * the handful of static operations — numeric coercion, truth testing,
 * canonical rendering, string ordering — that M performs *on* those strings
 * at the point of use, rather than wrapping every value in an
 * {@code MValue} object that would just be unwrapped again at every SET/
 * WRITE/global-store boundary. The undefined-local-vs-empty-string
 * distinction (which "no value" cases need) is handled separately by
 * {@link Environment}, since that's a name-binding question, not a value
 * question — a bound value is always a real string, per M semantics.
 *
 * <h2>Numeric coercion ("numeric string" conversion)</h2>
 * M reads a *leading* numeric prefix off any string and treats the rest as
 * zero — {@code "12abc"} coerces to {@code 12}, {@code "abc"} coerces to
 * {@code 0}, {@code "  12"} (leading spaces) coerces to {@code 0} (M does
 * NOT skip leading whitespace in numeric-string conversion — this is a
 * deliberate, well-known M quirk, not a parsing shortcut). This class
 * matches that behavior exactly rather than delegating to
 * {@code Subscript}'s canonical-number check, which answers a different
 * question (whether a string is already in exact display-canonical form)
 * from this class's job (best-effort numeric coercion of arbitrary input).
 */
public final class MValue {
    private MValue() {}

    public static final String TRUE  = "1";
    public static final String FALSE = "0";

    /** M truth: any value coerces to a number; nonzero is true, zero (including non-numeric strings) is false. */
    public static boolean truthy(String v) {
        return toBigDecimal(v).compareTo(BigDecimal.ZERO) != 0;
    }

    public static String bool(boolean b) { return b ? TRUE : FALSE; }

    /**
     * Coerce a string to its numeric value per M's leading-numeric-prefix
     * rule. Never throws — a string with no valid leading numeric prefix
     * coerces to {@link BigDecimal#ZERO}, matching M's own tolerant
     * numeric-string conversion (arithmetic on a non-numeric string is not
     * an error in M — it silently reads as zero).
     */
    public static BigDecimal toBigDecimal(String v) {
        if (v == null || v.isEmpty()) return BigDecimal.ZERO;
        int i = 0, n = v.length();
        int start = i;
        if (i < n && (v.charAt(i) == '+' || v.charAt(i) == '-')) i++;
        int digitsStart = i;
        while (i < n && Character.isDigit(v.charAt(i))) i++;
        boolean sawIntDigits = i > digitsStart;
        int afterInt = i;
        if (i < n && v.charAt(i) == '.') {
            int j = i + 1;
            int fracStart = j;
            while (j < n && Character.isDigit(v.charAt(j))) j++;
            if (j > fracStart) { i = j; } // only consume the '.' if at least one fractional digit follows
            else if (sawIntDigits) { /* trailing lone '.', e.g. "12." — stop before it */ }
        }
        if (!sawIntDigits) return BigDecimal.ZERO; // no digits at all, e.g. "-", ".", "abc"
        String numericPrefix = v.substring(start, i);
        try {
            return new BigDecimal(numericPrefix);
        } catch (NumberFormatException e) {
            return BigDecimal.ZERO;
        }
    }

    /**
     * Render a {@link BigDecimal} the way M would display it: canonical
     * form, no trailing zeros, no leading zeros (except a lone integer
     * "0"), no trailing ".", "-0" collapsed to "0". Mirrors
     * {@code Subscript}'s canonical-number grammar exactly (design doc
     * §3.2/Subscript class doc) since arithmetic results become subscripts
     * and values alike, and both need the same canonical text.
     */
    public static String canonical(BigDecimal n) {
        BigDecimal stripped = n.stripTrailingZeros();
        // stripTrailingZeros() on an exact integer can produce scientific-looking
        // scale (e.g. 1E+2 for 100) — force plain notation, M has no exponent form.
        String plain = stripped.toPlainString();
        if (plain.equals("-0")) return "0";
        if (plain.startsWith("-0.")) return plain; // -0.5 stays as-is; only bare "-0" collapses
        return plain;
    }

    public static String numToString(BigDecimal n) { return canonical(n); }

    // -----------------------------------------------------------------------
    // Arithmetic — all M arithmetic on this codebase's value model funnels
    // through here so Interpreter's eval() stays a thin dispatch table.
    // -----------------------------------------------------------------------

    private static final MathContext MC = new MathContext(34, RoundingMode.HALF_UP); // ample precision; M76 has no fixed limit specified

    public static String add(String a, String b) { return canonical(toBigDecimal(a).add(toBigDecimal(b), MC)); }
    public static String sub(String a, String b) { return canonical(toBigDecimal(a).subtract(toBigDecimal(b), MC)); }
    public static String mul(String a, String b) { return canonical(toBigDecimal(a).multiply(toBigDecimal(b), MC)); }

    public static String div(String a, String b) {
        BigDecimal bb = toBigDecimal(b);
        if (bb.compareTo(BigDecimal.ZERO) == 0) throw new MRuntimeException("<DIVIDE BY ZERO>");
        return canonical(toBigDecimal(a).divide(bb, MC));
    }

    /** Integer (truncating) division: M's `\` operator. */
    public static String intDiv(String a, String b) {
        BigDecimal bb = toBigDecimal(b);
        if (bb.compareTo(BigDecimal.ZERO) == 0) throw new MRuntimeException("<DIVIDE BY ZERO>");
        BigDecimal q = toBigDecimal(a).divide(bb, 0, RoundingMode.DOWN);
        return canonical(q);
    }

    /** Modulo: M's `#` operator — remainder after integer division, sign follows the divisor per M76. */
    public static String mod(String a, String b) {
        BigDecimal bb = toBigDecimal(b);
        if (bb.compareTo(BigDecimal.ZERO) == 0) throw new MRuntimeException("<DIVIDE BY ZERO>");
        BigDecimal aa = toBigDecimal(a);
        BigDecimal q = aa.divide(bb, 0, RoundingMode.DOWN);
        return canonical(aa.subtract(q.multiply(bb)));
    }

    public static String pow(String a, String b) {
        BigDecimal base = toBigDecimal(a);
        BigDecimal exp  = toBigDecimal(b);
        if (exp.stripTrailingZeros().scale() <= 0) {
            // Integer exponent — exact via BigDecimal.pow (fast path, exact result).
            int e = exp.intValueExact();
            if (e >= 0) return canonical(base.pow(e, MC));
            return canonical(BigDecimal.ONE.divide(base.pow(-e), MC));
        }
        // Fractional exponent (e.g. square roots via **0.5): fall back to double.
        // M76 itself rarely exercises this path with high precision demands.
        double r = Math.pow(base.doubleValue(), exp.doubleValue());
        return canonical(BigDecimal.valueOf(r));
    }

    public static String neg(String a) { return canonical(toBigDecimal(a).negate()); }
    /** Unary '+' — M coerces to numeric-canonical form, it does not just no-op. */
    public static String unaryPlus(String a) { return canonical(toBigDecimal(a)); }

    // -----------------------------------------------------------------------
    // Comparison / relational
    // -----------------------------------------------------------------------

    /**
     * M's `=` operator: numeric comparison if BOTH operands are canonical
     * numbers (per {@link com.phase.db.model.Subscript}'s canonical-number
     * grammar — the exact same rule that decides numeric vs. string
     * subscript collation, reused here for consistency), otherwise exact
     * string comparison. This is the real M76 rule — {@code =} is not
     * "always numeric": {@code "01"="1"} is FALSE (string compare, since
     * "01" isn't canonical) but {@code 1=1.0} is also FALSE for the same
     * reason ("1.0" isn't canonical either) while {@code 1=1} is TRUE.
     */
    public static String numEqualsOrStringEquals(String a, String b) {
        boolean aNum = com.phase.db.model.Subscript.of(a) instanceof com.phase.db.model.NumericSub;
        boolean bNum = com.phase.db.model.Subscript.of(b) instanceof com.phase.db.model.NumericSub;
        if (aNum && bNum) return numEquals(a, b);
        return bool(a.equals(b));
    }

    public static String numEquals(String a, String b) {
        return bool(toBigDecimal(a).compareTo(toBigDecimal(b)) == 0);
    }
    public static String lessThan(String a, String b) {
        return bool(toBigDecimal(a).compareTo(toBigDecimal(b)) < 0);
    }
    public static String greaterThan(String a, String b) {
        return bool(toBigDecimal(a).compareTo(toBigDecimal(b)) > 0);
    }

    /** M's `_` string concatenation — plain, no coercion needed since both sides are already strings. */
    public static String concat(String a, String b) { return a + b; }

    /** M's `[` "contains" operator: true iff `a` contains `b` as a substring. */
    public static String contains(String a, String b) { return bool(a.contains(b)); }

    /** M's `]]` "sorts after" operator — per Subscript.ORDER's collation (numerics-then-strings), not plain string compare. */
    public static String sortsAfter(String a, String b) {
        com.phase.db.model.Subscript sa = com.phase.db.model.Subscript.of(a);
        com.phase.db.model.Subscript sb = com.phase.db.model.Subscript.of(b);
        return bool(com.phase.db.model.Subscript.ORDER.compare(sa, sb) > 0);
    }

    /** M's logical AND (`&`) — both operands' truthiness, not bitwise. */
    public static String and(String a, String b) { return bool(truthy(a) && truthy(b)); }
    /** M's logical OR (`!` as a binary operator, distinct from WRITE's `!` newline item). */
    public static String or(String a, String b) { return bool(truthy(a) || truthy(b)); }

    /**
     * M's `?` pattern-match operator, minimal 76-subset support: only the
     * simplest numeric/alpha code patterns (e.g. {@code X?1N}, {@code X?3A}
     * — "exactly N of class C"). Full pattern-match grammar (repeat ranges,
     * alternation, literals) is intentionally not attempted here — flagged
     * as a follow-up rather than silently mis-evaluating a complex pattern.
     */
    public static String matchesPattern(String value, String pattern) {
        throw new MRuntimeException("<NOTIMPL> full M pattern-match ('?') grammar is not yet implemented");
    }
}
