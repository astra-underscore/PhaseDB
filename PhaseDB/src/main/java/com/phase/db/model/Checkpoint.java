package com.phase.db.model;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.databind.annotation.JsonDeserialize;
import com.fasterxml.jackson.databind.annotation.JsonSerialize;
import java.util.*;

/**
 * Compact snapshot written periodically as a type 0x03 entry.
 *
 * Stores only the LATEST revision per (file, path) — full history lives in
 * the WAL commit entries (type 0x02) interleaved in the data segment.
 *
 * <h2>M76 rewrite (design doc §3.4)</h2>
 * Each {@code Revision} now addresses exactly one scalar value at one exact
 * {@link SubscriptPath} — not a whole Pick-style record. {@code files} maps
 * each global name to a {@link NavigableMap} keyed by {@code SubscriptPath},
 * relying on {@link SubscriptPath}'s natural ordering (ancestor immediately
 * before its descendants) so that {@code subMap(prefix, prefix.subtreeUpperBound())}
 * yields exactly "this node and everything beneath it" as one contiguous
 * range. This is the primitive both subtree {@code KILL} and one-level
 * {@code $ORDER} traversal are built on.
 *
 * <pre>
 *   files            : global name → SubscriptPath → latest Revision (tombstones included)
 *   cas              : sha256 → BlobInfo
 *   blobMeta         : sha256 → BlobMeta
 *   txId             : last committed transaction number
 *   historyStart     : global name → byte offset; WAL replay for history starts here.
 *                      Bumped by truncateHistoryBefore() to drop old log entries.
 *                      Defaults to PhaseDB.DATA_START when missing.
 *   truncated        : global name → SubscriptPath → tx of last truncation sentinel
 *                      (for diagnostics; path-granular for the same reason files is)
 * </pre>
 *
 * Versioning: written at {@code PHASEDB\u0004} files (bumped from {@code \u0003}
 * because the on-disk checkpoint JSON shape changed incompatibly — see
 * {@code PhaseDB}'s file-format javadoc for the migration note).
 */
@JsonIgnoreProperties(ignoreUnknown = true)
public class Checkpoint {

    /** global name → SubscriptPath → latest Revision (tombstones included). */
    @JsonSerialize(keyUsing = SubscriptPathKeySerializer.class)
    @JsonDeserialize(keyUsing = SubscriptPathKeyDeserializer.class)
    public Map<String, NavigableMap<SubscriptPath, Revision>> files = new LinkedHashMap<>();

    public Map<String, BlobInfo> cas      = new LinkedHashMap<>();
    public Map<String, BlobMeta> blobMeta = new LinkedHashMap<>();
    public long                  txId     = 0;

    /** global name → first WAL offset that is still valid for history scans. */
    public Map<String, Long> historyStart = new LinkedHashMap<>();

    /** global name → SubscriptPath → truncatedAt tx (sentinel marker for HISTORY rows). */
    @JsonSerialize(keyUsing = SubscriptPathKeySerializer.class)
    @JsonDeserialize(keyUsing = SubscriptPathKeyDeserializer.class)
    public Map<String, NavigableMap<SubscriptPath, Long>> truncated = new LinkedHashMap<>();

    public Checkpoint() {}

    public static Checkpoint empty() { return new Checkpoint(); }

    /**
     * Get-or-create the per-global revision map. Declaring {@code files} as
     * {@code NavigableMap} (not {@code Map}) is what makes Jackson choose
     * {@code TreeMap} on deserialization, constructed via its no-arg
     * constructor — which means natural ordering, i.e. exactly
     * {@link SubscriptPath#compareTo}. No explicit comparator wiring is
     * needed; this only documents why the declared type matters.
     */
    public NavigableMap<SubscriptPath, Revision> filesFor(String global) {
        return files.computeIfAbsent(global, k -> new TreeMap<>());
    }

    public NavigableMap<SubscriptPath, Long> truncatedFor(String global) {
        return truncated.computeIfAbsent(global, k -> new TreeMap<>());
    }
}
