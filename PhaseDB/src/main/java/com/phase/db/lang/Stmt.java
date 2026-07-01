package com.phase.db.lang;

import java.util.List;

/**
 * Statement AST nodes, plus the flat {@link Line}/{@link Routine} structure
 * that holds them.
 *
 * <h2>Why routines are a flat line list, not a nested block tree</h2>
 * M's control flow is fundamentally line-oriented, not block-structured
 * (design doc §1.2, Tokenizer class doc): {@code IF}/{@code FOR} scope to
 * "rest of the current line" (or, for the argumentless {@code IF}/{@code FOR}
 * "dotted block" style some M dialects use — not part of 76 baseline and not
 * modeled here), {@code GOTO}/{@code DO TAG^ROUTINE} targets are resolved as
 * a tag → line-index lookup, not a nested-scope lookup. Modeling this as a
 * Java-shaped nested-block AST (the way an {@code if}/{@code for} in a
 * C-like language would be a tree of blocks) would force an "un-flattening"
 * step before any future bytecode/VM pass could consume it, since a real VM
 * for M needs exactly this shape already: a flat, indexable instruction/line
 * array with a program counter, jump targets resolved to indices. So this
 * AST is deliberately already in that shape — a tree-walking interpreter
 * executes it by maintaining a line cursor (a PC in miniature) rather than
 * by recursing into nested block statements.
 *
 * <p>Within one line, statements still execute left to right as an ordered
 * list — that part <em>is</em> a simple sequence, faithfully represented by
 * {@code List<Statement>} on {@link Line}. What's flattened is only the
 * cross-line structure (no nested {@code Line} inside a {@code Line}).
 */
public final class Stmt {
    private Stmt() {}

    /**
     * One M76 command occurrence, e.g. {@code S X=1}, {@code W !,X},
     * {@code I X>0 W "pos"}. {@code postcondition} is the {@code :expr}
     * qualifier per design doc / M76 grammar (Token.Type.COLON) — null if
     * absent. Evaluated before {@code kind}-specific effects; a false
     * postcondition skips the rest of the arguments AND the command's
     * effect entirely, per standard M postconditional semantics.
     */
    public sealed interface Statement {}

    // ---- SET ---------------------------------------------------------

    /** One `target=expr` pair within a SET statement (SET allows comma-separated multiple targets). */
    public record SetTarget(Expr target, Expr expecting, Expr value) {}

    public record Set(List<SetTarget> assignments, Expr postcondition) implements Statement {}

    // ---- KILL ----------------------------------------------------------

    /**
     * {@code KILL target[,target...]} — each target is a {@link Expr.LocalIndex},
     * {@link Expr.LocalRef}, or {@link Expr.GlobalRef} (bare {@code KILL} with
     * zero targets, which M defines as "kill all locals," is represented by
     * an empty {@code targets} list). Subtree vs. point kill is not decided
     * here — a target with subscripts against a global always means "that
     * exact node AND its live descendants" per design doc §3 (M's KILL has
     * no separate "just this node" form for globals with children; that
     * distinction is {@code PhaseDB.pointKill} vs {@code killSubtree}, chosen
     * by the interpreter based on whether descendants exist at eval time,
     * not something the parser can know).
     */
    public record Kill(List<Expr> targets, Expr postcondition) implements Statement {}

    // ---- WRITE -----------------------------------------------------------

    /** One WRITE argument: an expression to print, or a control item (!, #, ?N). */
    public sealed interface WriteItem {}
    public record WriteExpr(Expr expr) implements WriteItem {}
    /** {@code !} — new line. */
    public record WriteNewline() implements WriteItem {}
    /** {@code #} — form feed / clear screen (76-level: treated as a line-break-and-page marker). */
    public record WriteFormFeed() implements WriteItem {}
    /** {@code ?N} — tab to column N. */
    public record WriteTab(Expr column) implements WriteItem {}

    public record Write(List<WriteItem> items, Expr postcondition) implements Statement {}

    // ---- IF / ELSE ---------------------------------------------------------

    /**
     * {@code IF expr1,expr2,...} — M ANDs comma-separated IF arguments
     * together. Sets {@code $TEST} and, in the argument-taking form,
     * governs the REST OF THE LINE's subsequent statements (design doc
     * §1.2/Tokenizer notes: line-oriented scope) rather than a nested
     * block — so this node does NOT hold a body; the interpreter checks
     * {@code $TEST} and skips remaining statements on the current line
     * when false. This matches 76 semantics exactly and is why {@link Line}
     * holds a flat statement list rather than {@code If} wrapping a sublist.
     */
    public record If(List<Expr> conditions, Expr postcondition) implements Statement {}

    /** {@code ELSE} — executes remaining statements on the line iff the last IF's $TEST was false. */
    public record Else(Expr postcondition) implements Statement {}

    // ---- FOR -----------------------------------------------------------

    /**
     * The three 76 {@code FOR} forms, all governing "rest of the line" like
     * {@link If} (M76 has no dotted-block FOR):
     * <pre>
     *   FOR                              -- infinite loop (control must GOTO/QUIT out)
     *   FOR X=start                      -- assign once, loop forever (control var still updated? -- no,
     *                                       this form runs the body exactly using that one value,
     *                                       once, unless combined with :increment)
     *   FOR X=start:increment            -- assign, run body, add increment, repeat forever
     *   FOR X=start:increment:stop       -- as above, terminate when X passes stop
     * </pre>
     * {@code var} is null for the argumentless form. {@code start} is null
     * only when {@code var} is also null. {@code increment}/{@code stop} are
     * null when not specified by that FOR occurrence.
     */
    public record For(Expr var, Expr start, Expr increment, Expr stop, Expr postcondition) implements Statement {}

    // ---- DO / GOTO / QUIT -----------------------------------------------

    /**
     * {@code target} is null for bare {@code DO} (opens an implicit block
     * that runs to the next same-or-lower-indentation QUIT/end of routine —
     * NOT modeled as nesting here either; see {@link Line#doBlockDepth}),
     * or a {@link Ref} for {@code DO TAG}, {@code DO TAG^ROUTINE}, or
     * {@code DO ^ROUTINE}. {@code args} holds actual parameters for a
     * tag-call form (76 baseline: positional, by value — M76 has no
     * pass-by-reference parameter syntax; that's a later-dialect extension).
     */
    public record Do(Ref target, List<Expr> args, Expr postcondition) implements Statement {}

    /** A DO/GOTO target: `TAG`, `TAG^ROUTINE`, or bare `^ROUTINE` (entry at routine's first line). */
    public record Ref(String tag, String routine) {}

    public record Goto(Ref target, Expr postcondition) implements Statement {}

    /**
     * {@code QUIT} / {@code QUIT expr}. {@code value} is null for a bare
     * QUIT (valid inside a DO-block or FOR loop, meaning "stop here, no
     * value"); non-null when quitting a tag-call context that expects a
     * return value. Which case is legal is a static/runtime check the
     * interpreter makes based on the calling context, not something the
     * parser enforces (76 grammar allows both syntactically).
     */
    public record Quit(Expr value, Expr postcondition) implements Statement {}

    // ---- NEW -----------------------------------------------------------

    /** {@code NEW X,Y,Z} — stack-scopes the named locals for the remainder of this DO/tag-call frame. */
    public record New(List<String> names, Expr postcondition) implements Statement {}

    // ---- LOCK / UNLOCK -----------------------------------------------------

    /** One LOCK argument: `+ref`, `-ref`, or bare `ref` (see LockTable class doc for the three forms). */
    public enum LockMode { INCREMENT, DECREMENT, EXCLUSIVE }
    public record LockTarget(LockMode mode, Expr.GlobalRef ref) {}

    /** Bare {@code LOCK} (no args) releases everything — represented as empty {@code targets}. */
    public record Lock(List<LockTarget> targets, Expr timeout, Expr postcondition) implements Statement {}

    // ---- Expression-statement escape hatches ----------------------------

    /** Any statement kind not yet modeled (e.g. HALT, XECUTE) — parsed as a raw skip so the parser never chokes on a whole line. */
    public record Unsupported(String commandWord, String rawArgs) implements Statement {}

    // ---- NAMESPACE -----------------------------------------------------

    public record Namespace(String name) implements Statement {
        public Expr postcondition() { return null; }
    }

    // ---- TRANSACTION ---------------------------------------------------

    /**
     * {@code TRANSACTION} — begins a multi-statement database transaction.
     */
    public record Transaction(Expr postcondition) implements Statement {}

    /**
     * {@code END TRANSACTION} — commits the currently active transaction.
     */
    public record EndTransaction(Expr postcondition) implements Statement {}

    // -----------------------------------------------------------------------
    // Line / Routine
    // -----------------------------------------------------------------------

    /**
     * One source line: an optional leading tag (label), and the ordered
     * statement list. {@code doBlockDepth} tracks bare-DO block nesting via
     * leading-dot count (the classic M "dotted block" convention some 76
     * implementations already used informally for multi-line DO) — kept as
     * a plain int on the line rather than a nested structure, consistent
     * with the flat-routine design; the interpreter uses it to find where a
     * bare DO's implicit block ends (next line at depth &lt;= the DO line's
     * depth) without needing a tree.
     */
    public record Line(String tag, List<Statement> statements, int doBlockDepth, int sourceLineNumber) {}

    /** A fully parsed routine: name plus its flat, ordered line list, and a tag→line-index map. */
    public record Routine(
        String name,
        List<Line> lines,
        /** Tag name -> 0-based index in `lines` */
        java.util.Map<String, Integer> tags,
        String namespace
    ) {}
}
