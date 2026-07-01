package com.phase.db.model;

import java.util.NavigableMap;
import java.util.TreeMap;

/**
 * The prefix-range query primitive described in design doc §3.4: given a
 * {@code NavigableMap<SubscriptPath, V>} (one global's revision map) and a
 * prefix path, return the contiguous {@code subMap} containing exactly that
 * node's own entry (if any) plus every descendant's entry.
 *
 * <p>This is the single primitive both subtree {@code KILL} (tombstone every
 * entry in the range) and one-level {@code $ORDER} traversal (children
 * immediately below a prefix, filtered by depth) are built on top of.
 * Neither operation is implemented here — this class only provides the
 * range itself; callers decide what to do with it.
 */
public final class GlobalRanges {

    private GlobalRanges() {}

    /**
     * Return the contiguous range {@code [prefix, prefix.subtreeUpperBound())}
     * from {@code revisions} — i.e. {@code prefix} itself (if present) and
     * every one of its descendants, in {@link SubscriptPath} order.
     *
     * <p>The returned map is a live view backed by {@code revisions} (standard
     * {@code NavigableMap.subMap} semantics): mutations to the view write
     * through to the underlying map, and vice versa. Callers performing a
     * subtree {@code KILL} can iterate-and-tombstone (or, since this is a
     * view, {@code clear()} it directly if tombstoning means removal rather
     * than marking deleted — see {@code Revision.tombstone} for which
     * convention this codebase uses).
     */
    public static <V> NavigableMap<SubscriptPath, V> subtree(
            NavigableMap<SubscriptPath, V> revisions, SubscriptPath prefix) {
        return revisions.subMap(prefix, true, prefix.subtreeUpperBound(), false);
    }

    /**
     * Return only {@code prefix}'s immediate children's own-value entries —
     * i.e. paths of depth exactly {@code prefix.depth() + 1} within
     * {@code subtree(revisions, prefix)}, skipping {@code prefix} itself and
     * any deeper descendants. This is the building block for {@code $ORDER}
     * at one level: callers still need to walk this in {@link SubscriptPath}
     * order (which {@code subtree} already provides) and apply $DATA/deleted
     * filtering on top, per the four-state semantics in §3.6.
     */
    public static <V> NavigableMap<SubscriptPath, V> immediateChildren(
            NavigableMap<SubscriptPath, V> revisions, SubscriptPath prefix) {
        NavigableMap<SubscriptPath, V> sub = subtree(revisions, prefix);
        int childDepth = prefix.depth() + 1;
        // subMap with a custom predicate isn't directly expressible via
        // NavigableMap's range methods alone (depth isn't monotonic with
        // SubscriptPath order in a way a single subMap bound captures), so
        // this filters explicitly. Still O(subtree size) rather than
        // O(whole global), which is the laziness property that matters.
        NavigableMap<SubscriptPath, V> out = new TreeMap<>();
        for (var e : sub.entrySet()) {
            if (e.getKey().depth() == childDepth) out.put(e.getKey(), e.getValue());
        }
        return out;
    }
}
