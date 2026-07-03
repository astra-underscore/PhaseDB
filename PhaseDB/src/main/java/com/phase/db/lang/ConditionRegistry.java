package com.phase.db.lang;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Global, thread-safe registry of {@code CONDITION <name>(field1, field2,
 * ...)} declarations (design doc §3.2/§3.4), mirroring
 * {@link com.phase.db.model.SchemaRegistry}'s own shape: populated once per
 * routine by {@link RoutineBuilder#build} the same pass that collects the
 * {@code tags} map, and consulted by {@link Interpreter#execSignal} so a
 * {@code SIGNAL <NAME>(...)} with a typo'd or undeclared field name fails
 * loudly instead of silently accepting it.
 *
 * <p>A condition name with no registered declaration at all (a built-in
 * signal like {@code <CONFLICT>}, {@code <UNDEFINED>}, {@code
 * <DIVIDE-BY-ZERO>}, {@code <LOCK-TIMEOUT>} — none of which a routine
 * declares via {@code CONDITION} itself — is deliberately treated as
 * "unconstrained": validation only applies to conditions a routine has
 * actually declared, so the interpreter's own built-in signal sites don't
 * each need a matching {@code CONDITION} declaration to keep working.
 */
public final class ConditionRegistry {

    /** The process-wide singleton registry. */
    public static final ConditionRegistry GLOBAL = new ConditionRegistry();

    private final Map<String, List<String>> conditions = new ConcurrentHashMap<>();

    public ConditionRegistry() {}

    /** Register (or replace) a condition's declared field list. */
    public void register(String name, String... fields) {
        conditions.put(name, List.of(fields));
    }

    /** Look up a condition's declared field list, if it has been declared. */
    public Optional<List<String>> fieldsOf(String name) {
        return Optional.ofNullable(conditions.get(name));
    }

    public boolean isDeclared(String name) {
        return conditions.containsKey(name);
    }

    /**
     * Validate a {@code SIGNAL <name>(field: expr, ...)}'s field names
     * against this condition's declaration, if one exists. Throws
     * {@link MRuntimeException} on a field the declaration doesn't list;
     * a no-op for a condition with no {@code CONDITION} declaration at all
     * (see class doc — built-in signals aren't required to declare).
     */
    public void validateFields(String name, java.util.Set<String> usedFields) {
        List<String> declared = conditions.get(name);
        if (declared == null) return;
        for (String field : usedFields) {
            if (!declared.contains(field)) {
                throw new MRuntimeException(
                    "<SYNTAX> SIGNAL <" + name + "> has no field '" + field
                        + "' (declared fields: " + declared + ")");
            }
        }
    }

    /** Snapshot of all currently registered condition names (diagnostics / REPL). */
    public java.util.Set<String> names() {
        return java.util.Collections.unmodifiableSet(conditions.keySet());
    }

    /** Test/REPL hook: drop every registered declaration. */
    public void clear() {
        conditions.clear();
    }
}
