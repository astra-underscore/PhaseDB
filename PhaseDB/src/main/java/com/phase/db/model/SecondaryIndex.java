package com.phase.db.model;

import java.util.Objects;

/**
 * Definition for a secondary index over a PhaseDB global.
 *
 * <h2>Storage layout for the index</h2>
 * <pre>
 *   ^_IDX_&lt;indexName&gt;(value, primaryKey...) = ""
 * </pre>
 * Where:
 * <ul>
 *   <li>{@code indexName}  — unique name of this index</li>
 *   <li>{@code value}      — the indexed value (the subscript at
 *       {@code subscriptPosition} in the source path)</li>
 *   <li>{@code primaryKey} — the remaining subscripts identifying the source row</li>
 * </ul>
 *
 * <p>This is a pure descriptor; all maintenance logic lives in
 * {@link com.phase.db.PhaseDB} and the {@code Interpreter}.
 */
public record SecondaryIndex(
    /** Unique name for this index (user-supplied, e.g. {@code "statusIdx"}). */
    String indexName,
    /** The global being indexed (e.g. {@code "ORDERS"}). */
    String globalName,
    /**
     * Zero-based position of the subscript to index within the full subscript
     * path.  For {@code ^ORDERS(id, "STATUS")}, indexing by "STATUS" means
     * {@code subscriptPosition = 1}.
     */
    int subscriptPosition
) {
    /** Prefix of the synthetic global name that backs index storage. */
    public static final String INDEX_GLOBAL_PREFIX = "_IDX_";

    public SecondaryIndex {
        Objects.requireNonNull(indexName,  "indexName");
        Objects.requireNonNull(globalName, "globalName");
        if (subscriptPosition < 0)
            throw new IllegalArgumentException("subscriptPosition must be >= 0");
    }

    /**
     * The reserved global name used to store this index's entries.
     */
    public String indexGlobal() {
        return "IDX." + indexName;
    }
}
