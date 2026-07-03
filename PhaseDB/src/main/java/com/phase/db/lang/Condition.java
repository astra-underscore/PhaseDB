package com.phase.db.lang;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * A signaled condition (design doc §3): the narrowed, unwind-only cousin of a
 * Common Lisp condition. Carries a condition {@code name} (e.g.
 * {@code "CONFLICT"}, {@code "UNDEFINED"} — the bare name, without the
 * {@code <...>} surface-syntax brackets, which are purely a source-text
 * convention handled by {@code Parser#parseConditionName}) plus a flat
 * {@code Map<String, String>} of field values, consistent with
 * {@link MValue}'s everything-is-a-string model (§3.3).
 *
 * <p>Deliberately a plain {@link RuntimeException} rather than a checked
 * exception or a value type: per §3.3, {@code SIGNAL} is implemented as an
 * ordinary Java exception thrown from wherever the signal originates and
 * caught by {@link Interpreter}'s own dispatch loop, exactly the same
 * pattern already used internally for {@code QuitSignal}/{@code HaltSignal}.
 * Unlike those two purely-internal control-transfer signals, a
 * {@code Condition} can legitimately escape all the way out of
 * {@link Interpreter#run} (§3.5's "no matching HANDLE/CATCH anywhere"
 * escape path) — {@link #toRuntimeException()} is what promotes it into the
 * ordinary unwind-and-halt shape every other uncaught error already takes at
 * that boundary.
 */
public final class Condition extends RuntimeException {

    private final String name;
    private final Map<String, String> fields;

    public Condition(String name, Map<String, String> fields) {
        // No message/cause/suppression/stack-trace overhead (mirrors
        // QuitSignal/HaltSignal's own super(...) call) — a Condition is a
        // control-transfer signal caught at most a few frames up in the
        // ordinary case, not a diagnostic exception whose own stack trace
        // is ever inspected.
        super(null, null, false, false);
        this.name = name;
        this.fields = new LinkedHashMap<>(fields);
    }

    public String name() {
        return name;
    }

    public Map<String, String> fields() {
        return fields;
    }

    /**
     * Human-readable summary, exposed to a handler body under the
     * {@code message} field (§3.2's {@code e.message} example; see
     * {@code Interpreter#dispatchToClause}'s doc for why the actual binding
     * spelling is {@code e("message")} rather than dotted {@code e.message}
     * in this codebase today).
     */
    public String message() {
        if (fields.isEmpty()) return "<" + name + ">";
        StringBuilder sb = new StringBuilder("<").append(name).append("> ");
        boolean first = true;
        for (Map.Entry<String, String> e : fields.entrySet()) {
            if (!first) sb.append(", ");
            sb.append(e.getKey()).append('=').append(e.getValue());
            first = false;
        }
        return sb.toString();
    }

    /**
     * §3.5: promote an escaped condition (no enclosing HANDLE/CATCH matched
     * it anywhere up to the routine boundary) into the same
     * {@link MRuntimeException}-shaped halt an uncaught error produces
     * today — "this is what makes the mechanism strictly additive rather
     * than a rewrite."
     */
    public MRuntimeException toRuntimeException() {
        return new MRuntimeException(message(), this);
    }

    @Override
    public String getMessage() {
        return message();
    }
}
