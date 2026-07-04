package com.phase.db.lang;

import com.phase.db.model.Subscript;
import com.phase.db.model.SubscriptPath;
import java.util.*;

/**
 * Local-variable storage for one M process (one {@link Interpreter}
 * instance's whole call stack shares a single {@code Environment} — locals
 * are process-global in M, not per-{@code DO}-frame, UNTIL a {@code NEW}
 * explicitly stack-scopes a name; see below).
 *
 * <h2>Locals have the same node duality as globals</h2>
 * A bare local {@code X} and a subscripted local {@code X(1)} are
 * independent storage slots that can both be live at once — exactly the
 * node-duality design used for globals (design doc §3.6). So this class
 * reuses {@link SubscriptPath} internally: a bare local's own value lives
 * at the empty {@link SubscriptPath#ROOT} "slot" for that name, and
 * subscripted values live at deeper paths — letting {@code $DATA}-on-a-
 * local, {@code KILL} of a local subtree, and {@code $ORDER} over local
 * subscripts reuse the exact same {@link com.phase.db.model.GlobalRanges}
 * primitive the storage layer already uses for globals, rather than a
 * second, parallel implementation of prefix-range queries.
 *
 * <h2>{@code NEW}'s stack-scoping</h2>
 * {@code NEW X,Y} (or bare {@code NEW}, meaning "all current locals") saves
 * the named locals' current bindings and removes them from visibility, for
 * the remainder of the current {@code DO}/tag-call frame; the saved values
 * are restored automatically when that frame {@code QUIT}s. This is
 * implemented as a stack of "restore actions" pushed by {@code newScope}
 * and popped by {@code popFrame} — {@link Interpreter} calls
 * {@code pushFrame}/{@code popFrame} on every {@code DO}/tag-call
 * enter/exit, giving {@code NEW} a natural frame boundary to scope against
 * without this class needing to know anything about the call stack's
 * control-flow shape itself.
 */
public final class Environment {

    /** One local variable's storage: possible own-value plus a subscript tree, mirroring a global's shape. */
    private static final class LocalVar {

        final NavigableMap<SubscriptPath, String> values = new TreeMap<>();
    }

    private final Map<String, LocalVar> locals = new HashMap<>();

    /**
     * One stack frame's pending NEW-restores, applied in reverse order on
     * {@link #popFrame()}. Each frame is a list because a single DO/tag-call
     * frame can contain multiple NEW statements.
     */
    private final Deque<List<Runnable>> frameRestores = new ArrayDeque<>();

    public Environment() {
        frameRestores.push(new ArrayList<>()); // top-level (routine entry) frame
    }

    // -----------------------------------------------------------------------
    // Frame lifecycle (called by Interpreter around DO/tag-call enter/exit)
    // -----------------------------------------------------------------------

    public void pushFrame() {
        frameRestores.push(new ArrayList<>());
    }

    public void popFrame() {
        List<Runnable> restores = frameRestores.pop();
        // Reverse order: if NEW X was followed by NEW X again in the same
        // frame (unusual but legal), restoring in reverse un-nests correctly.
        for (int i = restores.size() - 1; i >= 0; i--) restores.get(i).run();
    }

    // -----------------------------------------------------------------------
    // NEW
    // -----------------------------------------------------------------------

    /** {@code NEW name} — save current binding (or "was undefined"), clear it, restore on frame exit. */
    public void newVar(String name) {
        LocalVar saved = locals.remove(name);
        frameRestores.peek().add(() -> {
            if (saved == null) locals.remove(name);
            else locals.put(name, saved);
        });
    }

    /** Bare {@code NEW} — stack-scope every currently-defined local. */
    public void newAll() {
        List<String> names = new ArrayList<>(locals.keySet());
        for (String n : names) newVar(n);
    }

    /**
     * Design doc §4.4: bind {@code name} as a by-reference alias into
     * {@code targetName}'s own storage — not a copy. Both names end up
     * sharing the exact same {@link LocalVar} object, so a {@code set}/
     * {@code get}/{@code kill} through either name reads and writes the
     * same underlying subscript tree, exactly the way real reference
     * parameters behave. Scoped and un-aliased on frame exit with the
     * identical push/pop discipline {@link #newVar} already uses — an
     * aliased entry is just as "stack-scoped, restore to whatever `name`
     * was before" as an ordinary NEWed one, it merely points elsewhere
     * while live (this is a real, contained addition, not a change to
     * Environment's overall model: locals remain a single flat process-wide
     * pool with NEW's stack-discipline restore as the only lifetime tool).
     */
    public void alias(String name, String targetName) {
        LocalVar saved = locals.get(name);
        LocalVar target = locals.computeIfAbsent(targetName, k ->
            new LocalVar()
        );
        locals.put(name, target);
        frameRestores.peek().add(() -> {
            if (saved == null) locals.remove(name);
            else locals.put(name, saved);
        });
    }

    // -----------------------------------------------------------------------
    // Read / write / kill / data / order — bare (no subscripts)
    // -----------------------------------------------------------------------

    public boolean isDefined(String name) {
        LocalVar lv = locals.get(name);
        return lv != null && lv.values.containsKey(SubscriptPath.ROOT);
    }

    /**
     * Every currently-live local's bare name (REPL/introspection convenience,
     * e.g. {@code .vars} — not used by any language-level construct). A name
     * appears here as soon as it has a bare value and/or any subscripted
     * value at all, mirroring what {@link #data} would report as non-zero.
     */
    public Set<String> names() {
        return new TreeSet<>(locals.keySet());
    }

    /** Bare read. Throws per M semantics if undefined — callers wanting a safe check should use {@link #data}. */
    public String get(String name) {
        LocalVar lv = locals.get(name);
        String v = lv == null ? null : lv.values.get(SubscriptPath.ROOT);
        if (v == null) throw new MRuntimeException(
            "<UNDEFINED VARIABLE> " + name
        );
        return v;
    }

    public void set(String name, String value) {
        locals
            .computeIfAbsent(name, k -> new LocalVar())
            .values.put(SubscriptPath.ROOT, value);
    }

    public void kill(String name) {
        locals.remove(name);
    }

    /** Four-state {@code $DATA} for a bare local, same semantics as {@code PhaseDB.data} for globals. */
    public int data(String name) {
        LocalVar lv = locals.get(name);
        if (lv == null) return 0;
        boolean hasValue = lv.values.containsKey(SubscriptPath.ROOT);
        boolean hasChildren = lv.values
            .navigableKeySet()
            .stream()
            .anyMatch(p -> !p.equals(SubscriptPath.ROOT));
        if (hasValue && hasChildren) return 11;
        if (hasChildren) return 10;
        if (hasValue) return 1;
        return 0;
    }

    // -----------------------------------------------------------------------
    // Read / write / kill / data / order — subscripted
    // -----------------------------------------------------------------------

    public boolean isDefined(String name, SubscriptPath path) {
        LocalVar lv = locals.get(name);
        return lv != null && lv.values.containsKey(path);
    }

    public String get(String name, SubscriptPath path) {
        LocalVar lv = locals.get(name);
        String v = lv == null ? null : lv.values.get(path);
        if (v == null) throw new MRuntimeException(
            "<UNDEFINED VARIABLE> " + name + path
        );
        return v;
    }

    public void set(String name, SubscriptPath path, String value) {
        locals
            .computeIfAbsent(name, k -> new LocalVar())
            .values.put(path, value);
    }

    /** Point-kill: remove exactly this path's own value, leaving descendants untouched. */
    public void pointKill(String name, SubscriptPath path) {
        LocalVar lv = locals.get(name);
        if (lv != null) lv.values.remove(path);
    }

    /** Subtree-kill: remove this path's own value and every live descendant. */
    public void killSubtree(String name, SubscriptPath path) {
        LocalVar lv = locals.get(name);
        if (lv == null) return;
        com.phase.db.model.GlobalRanges.subtree(lv.values, path).clear();
    }

    /**
     * Every live entry (own value, if any, plus every live descendant at any
     * depth) at/under {@code path} for local {@code name} — the local
     * counterpart to {@code PhaseDB.dumpSubtree}, used by the {@code WRITE
     * TREE} language extension. Returns an empty map if {@code name} is
     * undefined or has nothing live at/under {@code path}; the returned map
     * is a live view (standard {@code NavigableMap.subMap} semantics) so
     * callers must treat it as read-only.
     */
    public NavigableMap<SubscriptPath, String> subtreeValues(
        String name,
        SubscriptPath path
    ) {
        LocalVar lv = locals.get(name);
        if (lv == null) return Collections.emptyNavigableMap();
        return com.phase.db.model.GlobalRanges.subtree(lv.values, path);
    }

    public int data(String name, SubscriptPath path) {
        LocalVar lv = locals.get(name);
        if (lv == null) return 0;
        boolean hasValue = lv.values.containsKey(path);
        boolean hasChildren = com.phase.db.model.GlobalRanges.subtree(
            lv.values,
            path
        )
            .keySet()
            .stream()
            .anyMatch(p -> !p.equals(path));
        if (hasValue && hasChildren) return 11;
        if (hasChildren) return 10;
        if (hasValue) return 1;
        return 0;
    }

    /**
     * {@code $ORDER} over a local's subscripts — next sibling at the same
     * depth as {@code path}'s last segment, or null if {@code path} is the
     * last sibling. Mirrors {@code PhaseDB.order}'s semantics exactly,
     * including the empty-string starting-sentinel handling (see that
     * method's javadoc for both the "starting point need not itself be
     * live" rule and why {@code ""} needs to be treated as "start from the
     * first sibling" rather than searched for via {@code Subscript.ORDER}'s
     * ordinary — StringSub-after-NumericSub — collation position).
     */
    public SubscriptPath order(String name, SubscriptPath path) {
        SubscriptPath parent = path.parent();
        if (parent == null) throw new MRuntimeException(
            "<SUBSCRIPT> $ORDER requires a subscripted local"
        );
        LocalVar lv = locals.get(name);
        if (lv == null) return null;
        NavigableMap<SubscriptPath, String> siblingScope =
            com.phase.db.model.GlobalRanges.immediateChildren(
                lv.values,
                parent
            );
        boolean isStartSentinel =
            path.last() instanceof com.phase.db.model.StringSub ss &&
            ss.s().isEmpty();
        NavigableMap<SubscriptPath, String> scanFrom = isStartSentinel
            ? siblingScope
            : siblingScope.tailMap(path, false);
        for (Map.Entry<SubscriptPath, String> e : scanFrom.entrySet()) {
            return e.getKey();
        }
        return null;
    }
}
