package com.phase.db.model;

import java.math.BigDecimal;

/**
 * A canonical-numeric subscript. {@code n} is the parsed value, used for
 * numeric comparison; {@code raw} is the exact canonical string M would
 * display (e.g. {@code "1.5"}, {@code "-4"}, {@code "0"}).
 *
 * <p>Construct only via {@link Subscript#of(String)} or
 * {@link Subscript#of(long)} — those are what enforce that {@code raw} is
 * actually canonical. This record itself does not re-validate.
 */
public record NumericSub(BigDecimal n, String raw) implements Subscript {
    @Override
    public String asString() { return raw; }

    @Override
    public String toString() { return raw; }
}
