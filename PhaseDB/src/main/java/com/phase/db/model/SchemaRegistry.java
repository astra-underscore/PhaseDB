package com.phase.db.model;

import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Global, thread-safe registry for {@link Schema} instances.
 *
 * <p>Phase routines register schemas at parse/load time via
 * {@link #register(Schema)}, and the {@code Interpreter} looks them up
 * by name when processing {@code SCHEMA} statements or when a
 * schema-annotated SET is executed.
 *
 * <p>Backed by a {@link ConcurrentHashMap} so concurrent interpreter
 * threads (e.g. from separate REPL sessions sharing one process) can
 * safely read and write without external locking.
 */
public final class SchemaRegistry {

    /** The process-wide singleton registry. */
    public static final SchemaRegistry GLOBAL = new SchemaRegistry();

    private final Map<String, Schema> schemas = new ConcurrentHashMap<>();

    public SchemaRegistry() {}

    // -----------------------------------------------------------------------
    // Mutators
    // -----------------------------------------------------------------------

    /**
     * Register a schema under its own name.  Replaces any previously
     * registered schema with the same name.
     */
    public void register(Schema schema) {
        Objects.requireNonNull(schema, "schema");
        schemas.put(schema.name(), schema);
    }

    /**
     * Remove a schema by name.  No-op if not registered.
     */
    public void remove(String name) {
        schemas.remove(name);
    }

    // -----------------------------------------------------------------------
    // Accessors
    // -----------------------------------------------------------------------

    /**
     * Look up a schema by name.
     *
     * @param name  the name given in the {@code SCHEMA} declaration
     * @return an {@link Optional} containing the schema, or empty if not registered
     */
    public Optional<Schema> get(String name) {
        return Optional.ofNullable(schemas.get(name));
    }

    /**
     * Return true if a schema with the given name has been registered.
     */
    public boolean has(String name) {
        return schemas.containsKey(name);
    }

    /**
     * Snapshot of all currently registered schema names (for diagnostics / REPL).
     */
    public java.util.Set<String> names() {
        return java.util.Collections.unmodifiableSet(schemas.keySet());
    }
}
