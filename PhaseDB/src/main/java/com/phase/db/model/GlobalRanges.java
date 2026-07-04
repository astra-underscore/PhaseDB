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
     * Return {@code prefix}'s immediate children, whether or not the child
     * itself has an own-value entry. In a sparse tree, browsing under
     * {@code ^G} must still surface child {@code 1} when the only stored
     * entries are deeper descendants like {@code ^G(1,"NAME")}; restricting
     * this helper to depth {@code prefix.depth()+1} entries would miss that
     * child entirely.
     *
     * <p>The returned map's key is the immediate child path itself. The value
     * is the first entry encountered in that child's subtree (the child's own
     * entry if one exists, otherwise the first deeper descendant). Callers who
     * need to know whether the child has its own value must still check the
     * original map at the returned key directly.
     */
    public static <V> NavigableMap<SubscriptPath, V> immediateChildren(
            NavigableMap<SubscriptPath, V> revisions, SubscriptPath prefix) {
        NavigableMap<SubscriptPath, V> sub = subtree(revisions, prefix);
        int childDepth = prefix.depth() + 1;
        NavigableMap<SubscriptPath, V> out = new TreeMap<>();
        for (var e : sub.entrySet()) {
            if (e.getKey().equals(prefix)) continue;
            if (e.getKey().depth() < childDepth) continue;
            SubscriptPath child = prefix.child(e.getKey().segments().get(prefix.depth()));
            out.putIfAbsent(child, e.getValue());
        }
        return out;
    }
}
