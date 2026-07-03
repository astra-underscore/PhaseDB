package com.phase.db.model;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;

/**
 * Describes the expected shape of a global or local variable tree.
 *
 * <p>A {@code Schema} is a set of named {@link FieldDef} entries, each
 * describing one expected subscript key at a given depth, its allowed
 * Phase type, and whether it is required or optional.  Schemas are
 * registered by name in {@link SchemaRegistry} and enforced at
 * assignment time by {@code Interpreter.assign()} when the interpreter
 * is running a schema-validated routine.
 *
 * <h2>Type system</h2>
 * Phase values are strings at rest (per design doc §1.1).  The type
 * system here is therefore a classification of the *string content*
 * rather than a boxed type:
 * <ul>
 *   <li>{@code STRING}  — any string value (the permissive default)</li>
 *   <li>{@code NUMERIC} — the string must be parseable as a number
 *       (i.e. {@code MValue.isNumeric} returns true)</li>
 *   <li>{@code INTEGER} — further restricted to an integer (no decimal)</li>
 *   <li>{@code BOOLEAN} — {@code "0"} or {@code "1"}</li>
 *   <li>{@code DATE}    — ISO-8601 date string, parseable by
 *       {@code Instant.parse}</li>
 * </ul>
 */
public final class Schema {

    /** The allowed Phase data types for a single field. */
    public enum PhaseType {
        STRING,
        NUMERIC,
        INTEGER,
        BOOLEAN,
        DATE
    }

    /** Definition for one named field within a schema. */
    public record FieldDef(
        String name,
        PhaseType type,
        boolean required
    ) {
        public FieldDef {
            Objects.requireNonNull(name, "field name");
            Objects.requireNonNull(type, "field type");
        }
    }

    // -----------------------------------------------------------------------

    private final String name;
    private final Map<String, FieldDef> fields; // insertion-order, keyed by field name

    private Schema(String name, Map<String, FieldDef> fields) {
        this.name   = Objects.requireNonNull(name, "schema name");
        this.fields = Collections.unmodifiableMap(new LinkedHashMap<>(fields));
    }

    // -----------------------------------------------------------------------
    // Factory / builder
    // -----------------------------------------------------------------------

    public static Builder named(String name) {
        return new Builder(name);
    }

    public static final class Builder {
        private final String name;
        private final Map<String, FieldDef> fields = new LinkedHashMap<>();

        private Builder(String name) { this.name = name; }

        public Builder field(String fieldName, PhaseType type, boolean required) {
            fields.put(fieldName, new FieldDef(fieldName, type, required));
            return this;
        }

        public Builder field(String fieldName, PhaseType type) {
            return field(fieldName, type, false);
        }

        public Builder required(String fieldName, PhaseType type) {
            return field(fieldName, type, true);
        }

        public Schema build() {
            return new Schema(name, fields);
        }
    }

    // -----------------------------------------------------------------------
    // Accessors
    // -----------------------------------------------------------------------

    /** The name this schema was registered under (matches the SCHEMA declaration). */
    public String name() { return name; }

    /** All field definitions, in declaration order. */
    public Map<String, FieldDef> fields() { return fields; }

    /**
     * Validate that the given string value satisfies the type constraint for
     * the named field.
     *
     * @param fieldName  the subscript key being written
     * @param value      the string value to check
     * @return an error message, or {@code null} if valid
     */
    public String validate(String fieldName, String value) {
        FieldDef def = fields.get(fieldName);
        if (def == null) return null; // extra fields are allowed unless strict mode is added later

        return switch (def.type()) {
            case STRING  -> null; // anything goes
            case NUMERIC -> isNumeric(value)  ? null : "Field " + fieldName + " must be numeric, got: " + value;
            case INTEGER -> isInteger(value)  ? null : "Field " + fieldName + " must be an integer, got: " + value;
            case BOOLEAN -> isBoolean(value)  ? null : "Field " + fieldName + " must be 0 or 1, got: " + value;
            case DATE    -> isDate(value)     ? null : "Field " + fieldName + " must be an ISO-8601 date, got: " + value;
        };
    }

    /**
     * Check whether all required fields are present in the given value map.
     *
     * @param presentKeys  the keys that exist at this global/subscript level
     * @return an error message, or {@code null} if all required fields are present
     */
    public String checkRequired(java.util.Set<String> presentKeys) {
        for (FieldDef def : fields.values()) {
            if (def.required() && !presentKeys.contains(def.name())) {
                return "Required field missing: " + def.name() + " in schema " + name;
            }
        }
        return null;
    }

    // -----------------------------------------------------------------------
    // Helpers
    // -----------------------------------------------------------------------

    private static boolean isNumeric(String s) {
        if (s == null || s.isEmpty()) return false;
        try { new java.math.BigDecimal(s); return true; }
        catch (NumberFormatException e) { return false; }
    }

    private static boolean isInteger(String s) {
        if (!isNumeric(s)) return false;
        return !s.contains(".");
    }

    private static boolean isBoolean(String s) {
        return "0".equals(s) || "1".equals(s);
    }

    private static boolean isDate(String s) {
        try { java.time.Instant.parse(s); return true; }
        catch (Exception e) { return false; }
    }

    @Override public String toString() { return "Schema(" + name + ", fields=" + fields.keySet() + ")"; }
}
