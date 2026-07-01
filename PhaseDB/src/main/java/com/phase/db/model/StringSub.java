package com.phase.db.model;

/**
 * A non-canonical-numeric subscript — a plain string, including numeric-looking
 * strings that aren't in canonical form (e.g. {@code "1.0"}, {@code "01"}, {@code "+1"}).
 *
 * <p>Construct only via {@link Subscript#of(String)}.
 */
public record StringSub(String s) implements Subscript {
    @Override
    public String asString() { return s; }

    @Override
    public String toString() { return s; }
}
