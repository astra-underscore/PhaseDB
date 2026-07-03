package com.phase.db.lang;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;

/**
 * COBOL-flavored PICTURE mask formatter, revived per design doc §8.2 as the
 * value-formatting engine behind string-interpolation format specifiers
 * ({@code "{expr:mask}"}), rather than as its own standalone command the way
 * an earlier, pre-fork version of this project had it. Compiles a mask once
 * and caches the compiled form, since the same mask is typically reused
 * across many interpolations of the same {@code WRITE}/routine.
 *
 * <h2>Mask grammar</h2>
 * <ul>
 *   <li>{@code 9} — one digit position (DIGIT-CODE / DECIMAL modes).</li>
 *   <li>{@code X} — one text/character position (TEXT mode).</li>
 *   <li>{@code V} — the assumed decimal point (DECIMAL mode only); unlike
 *       strict COBOL storage-layout PICTURE (where {@code V} does not
 *       occupy a printed column), this is a pure display formatter, so
 *       {@code V} prints as a literal {@code .} — the whole point of
 *       formatting a value for {@code WRITE} is to produce something a
 *       human reads, and an invisible decimal point would defeat that.</li>
 *   <li>{@code (n)} immediately after a {@code 9}/{@code X}/{@code V}
 *       repeats that mask character {@code n} times, e.g. {@code 9(6)}
 *       is six digit positions.</li>
 *   <li>Any other character is a literal, copied into the output verbatim
 *       at that position (e.g. the {@code -} separators in
 *       {@code 9(4)-99-99}).</li>
 * </ul>
 *
 * <h2>Modes</h2>
 * A mask is classified once, at compile time, by which special characters
 * it contains: a mask with any {@code X} is TEXT mode; otherwise a mask with
 * a {@code V} is DECIMAL mode; otherwise (only {@code 9}s and literals) it
 * is DIGIT-CODE mode. Mixing {@code X} with {@code 9}/{@code V} is not
 * supported — a mask commits to one mode.
 *
 * <h2>Overflow: {@code #}-fill</h2>
 * If a value does not fit the mask's capacity (more characters than TEXT
 * slots, more integer digits than DIGIT-CODE/DECIMAL's integer slots can
 * hold), the ENTIRE formatted field is replaced with a run of {@code #}
 * characters exactly as wide as the mask — the classic report-generator
 * convention of visibly flagging "this value doesn't fit" rather than
 * silently truncating it into something misleading.
 */
public final class PicFormat {

    private PicFormat() {}

    private sealed interface Tok {}

    private record DigitTok() implements Tok {}

    private record TextTok() implements Tok {}

    private record DecimalTok() implements Tok {}

    private record LitTok(char c) implements Tok {}

    /** A compiled mask: one {@link Tok} per printed output column. */
    public static final class Compiled {

        final List<Tok> tokens;
        final boolean isText;
        final boolean isDecimal;

        private Compiled(List<Tok> tokens) {
            this.tokens = tokens;
            boolean text = false, decimal = false;
            for (Tok t : tokens) {
                if (t instanceof TextTok) text = true;
                if (t instanceof DecimalTok) decimal = true;
            }
            this.isText = text;
            this.isDecimal = decimal;
        }

        public int width() {
            return tokens.size();
        }
    }

    private static final ConcurrentMap<String, Compiled> CACHE =
        new ConcurrentHashMap<>();

    public static Compiled compile(String mask) {
        return CACHE.computeIfAbsent(mask, PicFormat::compileUncached);
    }

    private static Compiled compileUncached(String mask) {
        List<Tok> tokens = new ArrayList<>();
        int i = 0;
        int n = mask.length();
        while (i < n) {
            char c = mask.charAt(i);
            Tok base;
            switch (c) {
                case '9':
                    base = new DigitTok();
                    break;
                case 'X':
                case 'x':
                    base = new TextTok();
                    break;
                case 'V':
                case 'v':
                    base = new DecimalTok();
                    break;
                default:
                    base = new LitTok(c);
                    break;
            }
            i++;
            int repeat = 1;
            if (i < n && mask.charAt(i) == '(') {
                int close = mask.indexOf(')', i);
                if (close > i) {
                    try {
                        repeat = Integer.parseInt(mask.substring(i + 1, close));
                        i = close + 1;
                    } catch (NumberFormatException ignored) {
                        // malformed "(...)" — treat '(' itself as a literal below
                    }
                }
            }
            for (int r = 0; r < repeat; r++) tokens.add(base);
        }
        return new Compiled(tokens);
    }

    /** Compile-once-and-format entry point used by {@code $FMT(value, mask)}. */
    public static String format(String mask, String value) {
        return format(compile(mask), value);
    }

    public static String format(Compiled c, String value) {
        if (c.isText) return formatText(c, value);
        if (c.isDecimal) return formatDecimal(c, value);
        return formatDigits(c, value);
    }

    private static String overflow(Compiled c) {
        return "#".repeat(c.width());
    }

    private static String formatText(Compiled c, String value) {
        int slots = 0;
        for (Tok t : c.tokens) if (t instanceof TextTok) slots++;
        if (value == null) value = "";
        if (value.length() > slots) return overflow(c);
        StringBuilder out = new StringBuilder(c.width());
        int vi = 0;
        for (Tok t : c.tokens) {
            if (t instanceof TextTok) {
                out.append(vi < value.length() ? value.charAt(vi) : ' ');
                vi++;
            } else if (t instanceof LitTok lit) {
                out.append(lit.c);
            }
        }
        return out.toString();
    }

    /** Digits-only (no sign, no decimal point) canonical representation of {@code value}'s integer magnitude. */
    private static String digitsOf(String value) {
        BigDecimal bd = MValue.toBigDecimal(value).abs();
        return bd.toBigInteger().toString();
    }

    private static String formatDigits(Compiled c, String value) {
        int slots = 0;
        for (Tok t : c.tokens) if (t instanceof DigitTok) slots++;
        String digits = digitsOf(value);
        if (digits.length() > slots) return overflow(c);
        String padded = "0".repeat(slots - digits.length()) + digits;
        StringBuilder out = new StringBuilder(c.width());
        int di = 0;
        for (Tok t : c.tokens) {
            if (t instanceof DigitTok) {
                out.append(padded.charAt(di));
                di++;
            } else if (t instanceof LitTok lit) {
                out.append(lit.c);
            }
        }
        return out.toString();
    }

    private static String formatDecimal(Compiled c, String value) {
        int intSlots = 0, fracSlots = 0;
        boolean seenV = false;
        for (Tok t : c.tokens) {
            if (t instanceof DecimalTok) {
                seenV = true;
            } else if (t instanceof DigitTok) {
                if (seenV) fracSlots++; else intSlots++;
            }
        }
        BigDecimal bd = MValue.toBigDecimal(value).abs();
        String intPart = bd.toBigInteger().toString();
        if (intPart.length() > intSlots) return overflow(c);
        String intPadded = "0".repeat(intSlots - intPart.length()) + intPart;

        BigDecimal scaled = bd.setScale(fracSlots, RoundingMode.DOWN);
        String plain = scaled.toPlainString();
        int dot = plain.indexOf('.');
        String fracPart = dot < 0 ? "" : plain.substring(dot + 1);
        if (fracPart.length() < fracSlots) fracPart +=
            "0".repeat(fracSlots - fracPart.length());
        if (fracPart.length() > fracSlots) fracPart = fracPart.substring(
            0,
            fracSlots
        );

        StringBuilder out = new StringBuilder(c.width());
        int ii = 0, fi = 0;
        boolean pastV = false;
        for (Tok t : c.tokens) {
            if (t instanceof DecimalTok) {
                out.append('.');
                pastV = true;
            } else if (t instanceof DigitTok) {
                if (!pastV) {
                    out.append(intPadded.charAt(ii));
                    ii++;
                } else {
                    out.append(fracPart.charAt(fi));
                    fi++;
                }
            } else if (t instanceof LitTok lit) {
                out.append(lit.c);
            }
        }
        return out.toString();
    }
}
