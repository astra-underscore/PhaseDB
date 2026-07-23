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

    /**
     * A name bound to a live global reference rather than to its own
     * storage — what {@code FOR EACH...JOIN var FROM globalRef} creates.
     * Reading/writing/{@code $DATA}-ing/{@code KILL}-ing {@code var} or
     * {@code var(subs...)} redirects to {@code globalName(prefix ++ subs)}
     * in {@code PhaseDB} storage — this is a real alias to another
     * global's data, not a copy, so it reflects concurrent writes and a
     * write through it is a real write to that global. A name is at any
     * moment EITHER an ordinary local OR a ref-binding, never both;
     * binding shadows any existing ordinary local of the same name for as
     * long as it's active, restored via the same frame-based stack
     * discipline {@link #newVar} already uses.
     */
    private record GlobalBinding(String globalName, SubscriptPath prefix) {}

    private final Map<String, LocalVar> locals = new HashMap<>();
    private final Map<String, GlobalBinding> refBindings = new HashMap<>();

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

    /** {@code NEW name} — save current binding (local value OR ref-binding, or "was undefined"), clear it, restore on frame exit. */
    public void newVar(String name) {
        LocalVar savedLocal = locals.remove(name);
        GlobalBinding savedBinding = refBindings.remove(name);
        frameRestores.peek().add(() -> {
            locals.remove(name);
            refBindings.remove(name);
            if (savedBinding != null) refBindings.put(name, savedBinding);
            else if (savedLocal != null) locals.put(name, savedLocal);
        });
    }

    /** Bare {@code NEW} — stack-scope every currently-defined local AND every currently ref-bound name. */
    public void newAll() {
        List<String> names = new ArrayList<>(locals.keySet());
        for (String n : refBindings.keySet()) if (!names.contains(n)) names.add(n);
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

    /**
     * {@code JOIN name FROM globalName(prefix...)} — bind {@code name} as a
     * transparent alias into another global's storage, per {@link
     * GlobalBinding}'s doc. Saves whatever {@code name} was before (an
     * ordinary local, a prior ref-binding, or neither) and restores it on
     * frame exit, mirroring {@link #newVar}/{@link #alias}'s exact stack
     * discipline — this is deliberately not a new lifetime model, just a
     * new kind of thing that can occupy a name for the scope it's bound.
     */
    public void bindGlobalRef(String name, String globalName, SubscriptPath prefix) {
        LocalVar savedLocal = locals.remove(name);
        GlobalBinding savedBinding = refBindings.remove(name);
        refBindings.put(name, new GlobalBinding(globalName, prefix));
        frameRestores.peek().add(() -> {
            refBindings.remove(name);
            if (savedBinding != null) refBindings.put(name, savedBinding);
            else if (savedLocal != null) locals.put(name, savedLocal);
        });
    }

    /** True iff {@code name} currently resolves to a global reference (JOIN-bound), rather than being an ordinary local. */
    public boolean isRefBound(String name) {
        return refBindings.containsKey(name);
    }

    /** The (globalName, prefix) a ref-bound name currently redirects to. Throws if {@code name} isn't ref-bound — callers must check {@link #isRefBound} first. */
    public String refBoundGlobal(String name) {
        GlobalBinding b = refBindings.get(name);
        if (b == null) throw new MRuntimeException("<INTERNAL> " + name + " is not ref-bound");
        return b.globalName();
    }

    /** The stored prefix path a ref-bound name redirects to; combine with additional subscripts via {@code SubscriptPath} construction the same way {@code Expr.GlobalRef} subscripts already are. */
    public SubscriptPath refBoundPrefix(String name) {
        GlobalBinding b = refBindings.get(name);
        if (b == null) throw new MRuntimeException("<INTERNAL> " + name + " is not ref-bound");
        return b.prefix();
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

    /**
     * Plain local write. Also clears any stale ref-binding for {@code
     * name} first — an ordinary {@code set} always means "this name is now
     * unambiguously an ordinary local," never a leftover JOIN binding
     * shadowed underneath (retry-context restoration and CLOSURE
     * CAPTURING both write fresh names via this path, and neither goes
     * through {@link #newVar}/{@link #bindGlobalRef} first, so without
     * this the old ref-binding would silently persist in {@code
     * refBindings} until something else happened to overwrite or restore
     * it, later resolving reads against completely the wrong global).
     * {@code SET}'s own real assignment path never calls this directly for
     * a ref-bound name (see {@code Interpreter.assign}, which checks
     * ref-binding FIRST and redirects to the global instead) — this guard
     * is specifically for callers establishing a fresh binding outright.
     */
    public void set(String name, String value) {
        refBindings.remove(name);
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

    /** Subscripted local write. Also clears any stale ref-binding for {@code name} — see the bare {@link #set(String, String)} overload's doc for why. */
    public void set(String name, SubscriptPath path, String value) {
        refBindings.remove(name);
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
