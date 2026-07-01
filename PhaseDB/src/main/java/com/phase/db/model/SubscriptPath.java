package com.phase.db.model;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * An immutable, ordered sequence of {@link Subscript}s addressing one node in
 * a global's sparse tree — e.g. {@code ^ORDERS(id,"LINES",1)} is the path
 * {@code [id, "LINES", 1]} within the {@code ORDERS} file.
 *
 * <h2>Ordering invariant</h2>
 * {@link #compareTo} is defined so that a path sorts immediately before any
 * path that extends it: {@code [id]} &lt; {@code [id,"LINES"]} &lt;
 * {@code [id,"LINES",1]}. This is standard lexicographic-with-shorter-prefix-first
 * ordering over the segment list, using {@link Subscript#ORDER} per segment.
 * It is what makes "this node and everything beneath it" a single contiguous
 * range in a {@code NavigableMap<SubscriptPath, Revision>} — see
 * {@link #subtreeUpperBound()}.
 *
 * <p>Two distinct {@code SubscriptPath} instances are never used to represent
 * the same logical path — equality and the comparator agree (segments equal
 * iff {@code compareTo} returns 0), which is required for correct
 * {@code NavigableMap} behavior.
 */
public final class SubscriptPath implements Comparable<SubscriptPath> {

    private final List<Subscript> segments; // unmodifiable

    /**
     * True only for the synthetic path produced by {@link #subtreeUpperBound()}.
     * Such a path is not a real node address — its {@code segments} list holds
     * the same prefix as the path it was derived from, and {@link #compareTo}
     * treats it as sorting strictly after that prefix and every one of its
     * descendants. It must never be stored, written, or treated as a real
     * {@code (file, path)} key.
     */
    private final boolean isUpperBoundSentinel;

    private SubscriptPath(List<Subscript> segments) {
        this(segments, false);
    }

    private SubscriptPath(List<Subscript> segments, boolean isUpperBoundSentinel) {
        this.segments = segments;
        this.isUpperBoundSentinel = isUpperBoundSentinel;
    }

    /** The root path — zero segments. Not itself a valid node address in most contexts;
     *  callers normally start from {@link #of(Subscript)} for a top-level id. */
    public static final SubscriptPath ROOT = new SubscriptPath(List.of());

    /** Build a single-segment path (the old "id" concept — the top-level subscript). */
    public static SubscriptPath of(Subscript first) {
        return new SubscriptPath(List.of(first));
    }

    /** Build a path from an explicit segment list (defensively copied). */
    public static SubscriptPath of(List<Subscript> segs) {
        return new SubscriptPath(Collections.unmodifiableList(new ArrayList<>(segs)));
    }

    /** Build a path from raw subscript strings, applying {@link Subscript#of(String)} to each. */
    public static SubscriptPath ofStrings(String... raw) {
        List<Subscript> segs = new ArrayList<>(raw.length);
        for (String r : raw) segs.add(Subscript.of(r));
        return new SubscriptPath(Collections.unmodifiableList(segs));
    }

    /** Append one more subscript, returning a new (deeper) path. */
    public SubscriptPath child(Subscript next) {
        List<Subscript> extended = new ArrayList<>(segments.size() + 1);
        extended.addAll(segments);
        extended.add(next);
        return new SubscriptPath(Collections.unmodifiableList(extended));
    }

    /** The path one level up, or {@code null} if this is already the root (zero segments). */
    public SubscriptPath parent() {
        if (segments.isEmpty()) return null;
        return new SubscriptPath(segments.subList(0, segments.size() - 1));
    }

    /** True iff {@code this} is a (possibly equal) prefix of {@code other} —
     *  i.e. {@code other} is this node or one of its descendants. */
    public boolean isPrefixOf(SubscriptPath other) {
        if (segments.size() > other.segments.size()) return false;
        for (int i = 0; i < segments.size(); i++) {
            if (Subscript.ORDER.compare(segments.get(i), other.segments.get(i)) != 0) return false;
        }
        return true;
    }

    /** True iff {@code this} is a strict ancestor of {@code other} (prefix, but not equal). */
    public boolean isStrictAncestorOf(SubscriptPath other) {
        return segments.size() < other.segments.size() && isPrefixOf(other);
    }

    public int depth() { return segments.size(); }

    /** The first (top-level) subscript — the old "id" concept. Throws if this path is empty. */
    public Subscript first() {
        if (segments.isEmpty()) throw new IllegalStateException("SubscriptPath has no segments");
        return segments.get(0);
    }

    /** The last (deepest) subscript. Throws if this path is empty. */
    public Subscript last() {
        if (segments.isEmpty()) throw new IllegalStateException("SubscriptPath has no segments");
        return segments.get(segments.size() - 1);
    }

    public List<Subscript> segments() { return segments; } // already unmodifiable

    /**
     * A synthetic path guaranteed to sort strictly after every descendant of
     * this path (and after this path itself), but before any path that
     * diverges from this prefix with a strictly greater subscript at or
     * before this depth — i.e. it is the exclusive upper bound for
     * {@code NavigableMap.subMap(this, this.subtreeUpperBound())} to yield
     * exactly "this node and everything beneath it."
     *
     * <p>The returned path shares this path's segment list and is marked as
     * a sentinel; {@link #compareTo} special-cases that marker to sort after
     * any non-sentinel path with the same prefix, regardless of how many
     * additional real segments that path has. It must never be used as an
     * actual storage key — only as a {@code subMap} bound.
     */
    public SubscriptPath subtreeUpperBound() {
        return new SubscriptPath(segments, true);
    }

    @Override
    public int compareTo(SubscriptPath other) {
        int n = Math.min(segments.size(), other.segments.size());
        for (int i = 0; i < n; i++) {
            int c = Subscript.ORDER.compare(segments.get(i), other.segments.get(i));
            if (c != 0) return c;
        }
        // Common prefix exhausted with no divergence: one segment list is a
        // (possibly equal-length) prefix of the other's.
        if (segments.size() == other.segments.size()) {
            // Identical segments. Differ, if at all, only by sentinel flag.
            if (isUpperBoundSentinel == other.isUpperBoundSentinel) return 0;
            return isUpperBoundSentinel ? 1 : -1;
        }
        boolean thisShorter = segments.size() < other.segments.size();
        // The shorter side is a real or sentinel path over a strict prefix of
        // the longer side's segments; the longer side is necessarily a real
        // descendant path (sentinels never get extended further). Ordinary
        // ancestor-before-descendant applies UNLESS the shorter side is itself
        // the sentinel for that prefix, in which case it represents "after
        // every descendant" and must sort after the longer (descendant) path.
        boolean shorterIsSentinel = thisShorter ? isUpperBoundSentinel : other.isUpperBoundSentinel;
        if (shorterIsSentinel) {
            // sentinel (shorter side) sorts after the descendant (longer side)
            return thisShorter ? 1 : -1;
        }
        // normal case: shorter (real ancestor) sorts before longer (descendant)
        return thisShorter ? -1 : 1;
    }

    @Override
    public boolean equals(Object o) {
        if (this == o) return true;
        if (!(o instanceof SubscriptPath other)) return false;
        return compareTo(other) == 0;
    }

    @Override
    public int hashCode() {
        // Must be consistent with compareTo==0 ⇒ equal hash. NumericSub/StringSub
        // records hash on their own fields, which is fine since equals() here
        // routes through compareTo (numeric value, not raw string, for NumericSub).
        // We hash on the canonical numeric value (not the raw string) for NumericSub
        // segments so that e.g. Subscript.of("1") and a hypothetical differently-
        // rendered-but-equal-value numeric subscript still collide correctly.
        int h = 0;
        for (Subscript s : segments) {
            int segHash = (s instanceof NumericSub ns) ? ns.n().stripTrailingZeros().hashCode()
                                                        : ((StringSub) s).s().hashCode();
            h = 31 * h + segHash;
        }
        return h;
    }

    @Override
    public String toString() {
        StringBuilder sb = new StringBuilder("[");
        for (int i = 0; i < segments.size(); i++) {
            if (i > 0) sb.append(",");
            Subscript s = segments.get(i);
            if (s instanceof StringSub) sb.append('"').append(s.asString()).append('"');
            else sb.append(s.asString());
        }
        return sb.append("]").toString();
    }
}
