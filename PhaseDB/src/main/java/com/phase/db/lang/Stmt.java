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

    /**
     * A synthetic sequence of statements executed in order — used where a
     * construct needs to embed what would otherwise be a multi-statement
     * expansion (e.g. {@code FOR EACH}'s lowering, see {@link
     * Parser#parseFor}) as a single {@link Statement} node, such as an
     * {@link Evaluate} {@link WhenClause}'s body. {@code postcondition} is
     * always null since each inner statement already carries its own.
     */
    public record Seq(List<Statement> statements) implements Statement {
        public Expr postcondition() {
            return null;
        }
    }

    // ---- SET ---------------------------------------------------------

    /** One `target=expr` pair within a SET statement (SET allows comma-separated multiple targets). */
    public record SetTarget(Expr target, Expr expecting, Expr value) {}

    public record Set(
        List<SetTarget> assignments,
        Expr postcondition
    ) implements Statement {}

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
    public record Kill(
        List<Expr> targets,
        Expr postcondition
    ) implements Statement {}

    /**
     * {@code JOIN name FROM globalRef [OUTER]} — binds {@code name} as a
     * transparent alias into {@code globalRef}'s storage for the remainder
     * of the current frame (design doc §12: cross-global joins). This is
     * NOT sugar over an existing construct the way bare {@code FOR EACH} is
     * (see {@code Parser#parseFor}'s doc) — it requires new interpreter
     * state ({@link Environment#bindGlobalRef}), so it has its own
     * {@link Statement} node and its own {@code Interpreter.execJoinBind}.
     *
     * <p>Only ever produced as part of {@code FOR EACH...JOIN...IN}'s
     * lowering (see {@code Parser#parseFor}'s {@code EACH} branch): one
     * {@code JoinBind} is re-executed at the top of every loop iteration,
     * re-resolving {@code globalRef} against that iteration's current
     * loop-variable value, so each row gets a fresh binding rather than
     * one binding computed once before the loop starts.
     *
     * <p>{@code outer} selects join semantics: {@code false} (inner, the
     * default — bare {@code JOIN}) skips the current iteration entirely
     * (via a paired {@link JoinGuard}) when {@code globalRef} has no data
     * at all ({@code $DATA} = 0); {@code true} ({@code JOIN ... OUTER})
     * binds {@code name} regardless, so a read through it on a missing row
     * behaves exactly like reading any other undefined global reference
     * (design doc §3: {@code <UNDEFINED VARIABLE>} on a bare read, {@code
     * $DATA}/{@code $GET} the normal way to check first) — OUTER doesn't
     * invent a sentinel value, it just doesn't pre-filter the loop.
     */
    public record JoinBind(
        String name,
        Expr.GlobalRef globalRef,
        boolean outer
    ) implements Statement {
        public Expr postcondition() {
            return null;
        }
    }

    /**
     * Inner-join row filter paired with a non-OUTER {@link JoinBind}:
     * {@code QUIT} the current loop iteration if {@code name} (already
     * bound by the preceding {@code JoinBind} in the same lowered sequence)
     * has no data in its target global at all. Kept as its own statement
     * rather than folded into {@code JoinBind} itself so the desugaring in
     * {@code Parser#parseFor} stays a flat list of ordinary statements —
     * consistent with how bare {@code FOR EACH}'s own {@code QUIT:var=""}
     * guard is already just another statement in its expansion, not a
     * special case of the {@code SET}/{@code IntrinsicCall} before it.
     */
    public record JoinGuard(String name) implements Statement {
        public Expr postcondition() {
            return null;
        }
    }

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

    /**
     * {@code WRITE TREE target} — MUMPS-ZWRITE-flavored dump of {@code target}
     * and every live descendant beneath it, one {@code name(subs...)=value}
     * line per node (design doc addendum). {@code target} is whatever
     * {@link Parser#parsePrimary} already produces for a bare/subscripted
     * reference — {@link Expr.LocalRef}, {@link Expr.LocalIndex}, or
     * {@link Expr.GlobalRef} (the last optionally carrying a non-null
     * {@code asOf()} for the {@code WRITE TREE ^[expr]GLOBAL(...)}
     * time-traveled form, resolved the same way any other time-traveled
     * global read is). Deliberately its own {@link WriteItem} variant rather
     * than overloading {@link WriteExpr} — a tree dump is a multi-line,
     * multi-value dump of a whole subtree, not a single interpolated
     * expression value, so it needs its own execution path in {@code
     * Interpreter.execWrite} while still composing with ordinary WRITE
     * items on the same statement (e.g. {@code WRITE !,TREE ^ORDERS(id),!}).
     */
    public record WriteTree(Expr target) implements WriteItem {}

    public record Write(
        List<WriteItem> items,
        Expr postcondition
    ) implements Statement {}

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
    public record If(
        List<Expr> conditions,
        Expr postcondition
    ) implements Statement {}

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
    public record For(
        Expr var,
        Expr start,
        Expr increment,
        Expr stop,
        Expr postcondition
    ) implements Statement {}

    // ---- DO / GOTO / QUIT -----------------------------------------------

    /**
     * {@code target} is null for bare {@code DO} (opens an implicit block
     * that runs to the next same-or-lower-indentation QUIT/end of routine —
     * NOT modeled as nesting here either; see {@link Line#doBlockDepth}),
     * or a {@link Ref} for {@code DO TAG}, {@code DO TAG^ROUTINE}, or
     * {@code DO ^ROUTINE}. {@code args} holds actual parameters for a
     * tag-call form, bound positionally against the target tag's formal
     * parameter list (design doc §4.3) by {@link Interpreter}'s call-
     * binding step; each is either an ordinary by-value expression or a
     * {@code &name} by-reference argument (§4.4) — the same {@link
     * Expr.CallArg} shape {@link Expr.Call} uses, since a formal parameter
     * list and its by-position/by-reference binding rules are identical for
     * {@code DO} and {@code CALL}; only what happens to any RETURNed value
     * differs (DO discards it, CALL yields it).
     */
    public record Do(
        Ref target,
        List<Expr.CallArg> args,
        Expr postcondition
    ) implements Statement {}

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

    /**
     * {@code RETURN expr, expr, ...} — design doc §4.2, the multi-value
     * alternative to bare {@code QUIT} for a tag invoked via {@code CALL}.
     * {@code values} is evaluated left to right at return time and made
     * available to the call site for destructuring against a {@code SET}
     * target list ({@link CallAssign}) or, for ordinary expression-position
     * {@code CALL} use, only the first value is taken — see {@link
     * Expr.Call}'s doc. Legal only inside a tag invoked via {@code CALL}
     * (or plain {@code DO}, tolerated the same way a value-carrying
     * {@code QUIT} already is), checked by {@link Interpreter} at
     * execution time rather than by the parser, consistent with {@link
     * Quit}'s own "which case is legal" note.
     */
    public record Return(
        List<Expr> values,
        Expr postcondition
    ) implements Statement {}

    /**
     * {@code SET target, target, ... = CALL tag(args...)} — design doc
     * §4.2's destructuring assignment form, a distinct node from {@link Set}
     * because its right-hand side is always exactly one {@link Expr.Call}
     * evaluated ONCE and fanned out positionally across every target,
     * rather than {@link Set}'s independent {@code target=value} pairs.
     * {@link Parser#parseSet} disambiguates the two forms with a
     * speculative parse (see that method's doc) since both share the
     * leading `target(,target)*` shape.
     */
    public record CallAssign(
        List<Expr> targets,
        Expr.Call call,
        Expr postcondition
    ) implements Statement {}

    // ---- NEW -----------------------------------------------------------

    /** {@code NEW X,Y,Z} — stack-scopes the named locals for the remainder of this DO/tag-call frame. */
    public record New(
        List<String> names,
        Expr postcondition
    ) implements Statement {}

    // ---- LOCK / UNLOCK -----------------------------------------------------

    /** One LOCK argument: `+ref`, `-ref`, or bare `ref` (see LockTable class doc for the three forms). */
    public enum LockMode {
        INCREMENT,
        DECREMENT,
        EXCLUSIVE,
    }

    public record LockTarget(LockMode mode, Expr.GlobalRef ref) {}

    /** Bare {@code LOCK} (no args) releases everything — represented as empty {@code targets}. */
    public record Lock(
        List<LockTarget> targets,
        Expr timeout,
        Expr postcondition
    ) implements Statement {}

    // ---- Expression-statement escape hatches ----------------------------

    /** Any statement kind not yet modeled (e.g. HALT, XECUTE) — parsed as a raw skip so the parser never chokes on a whole line. */
    public record Unsupported(
        String commandWord,
        String rawArgs
    ) implements Statement {}

    // ---- NAMESPACE -----------------------------------------------------

    public record Namespace(String name) implements Statement {
        public Expr postcondition() {
            return null;
        }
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

    /**
     * {@code TRANSACTION ... HANDLE/CATCH ... END TRANSACTION}, a
     * {@link Transaction} block carrying HANDLE/CATCH clauses (design doc
     * §5.2: "TRANSACTION is sugar for a HANDLE-capable block that also
     * opens a PhaseDB.Transaction ... not a second parallel mechanism").
     * Resolved from a plain {@link Transaction}/{@link EndTransaction} pair
     * by {@link RoutineBuilder} exactly the way {@link HandledBlock} is
     * resolved from a bare {@link Do}/{@link EndDo} pair — see that
     * record's class doc for the flat-routine rationale, which applies
     * identically here. A plain {@code TRANSACTION ... END TRANSACTION}
     * with no HANDLE/CATCH clauses inside it is left untouched as ordinary
     * {@link Transaction}/{@link EndTransaction} nodes.
     */
    public record HandledTransaction(
        int bodyEndLine,
        List<HandlerClauseRef> handleClauses,
        List<HandlerClauseRef> catchClauses,
        Expr postcondition
    ) implements Statement {}

    // ---- EVALUATE (design doc section 6) --------------------------------

    /**
     * One per-subject test within a WHEN clause (section 6.2). Every mode
     * (switch, condition-chain, ALSO tuple-matching) reduces to the same
     * three shapes: ValueTest (equality -- also how condition-chain mode's
     * {@code WHEN price > 1000} works uniformly, since the subject TRUE
     * evaluates to "1" and the comparison expression's own result is what
     * gets equality-tested against it, with no special-casing needed),
     * CompareTest (a bare leading relational operator applied directly
     * against the subject, e.g. ALSO mode's {@code > 500}), and AnyTest
     * (section 6.2's ANY wildcard, always matches).
     *
     * <p>Path-shape patterns (section 6.3) are explicitly deferred: they
     * would need a genuine "path value" concept flowing through eval(),
     * which nothing else in Phase's expression model has today (every
     * expression evaluates to a plain String per MValue's everything-is-a-
     * string invariant) -- a foundational question on the same level as
     * list/array literals (section 8.5), not something to resolve as a
     * side effect of this pass.
     */
    public sealed interface WhenTest {
        record ValueTest(Expr value) implements WhenTest {}

        record CompareTest(
            boolean negate,
            Token.Type op,
            Expr value
        ) implements WhenTest {}

        record AnyTest() implements WhenTest {}
    }

    /**
     * One {@code WHEN} clause (section 6.2/6.4): either the catch-all
     * {@code WHEN OTHER} (isOther=true, tests ignored), or exactly one
     * WhenTest per {@link Evaluate#subjects()} entry, ALSO-joined at parse
     * time. {@code guard} is the optional {@code WHERE expr} (section 6.3,
     * generalized here to every mode, not just path-shape clauses), ANDed
     * onto the test match. {@code body} is the single statement occupying
     * the rest of the WHEN line.
     *
     * <p>{@code lineIndex} is the clause's own physical position in {@code
     * routine.lines()} — {@code -1} as parsed (the {@link Parser} works one
     * line at a time and has no notion of its position in the whole
     * routine; see {@code Tokenizer}'s own class doc), filled in with the
     * real index by {@code RoutineBuilder.resolveEvaluateBlocks} once that
     * pass knows it. This exists specifically so {@code
     * Interpreter.execEvaluate} can reposition {@code pcLine} to the
     * clause's REAL source line before dispatching a bare-{@code DO} body:
     * {@code Stmt.Do} (bare, {@code target() == null}) has no body field
     * of its own and depends entirely on the interpreter's LIVE {@code
     * pcLine} matching where it's actually written, so it can correctly
     * push a Frame and advance into the dot-indented lines physically
     * following it (see {@code execDo}'s doc) — dispatching a bare-DO
     * clause body while {@code pcLine} was still sitting on the
     * EVALUATE header's own line (a real bug an earlier version of this
     * mechanism had) sent {@code execDo} looking for a body at completely
     * the wrong place.
     */
    public record WhenClause(
        boolean isOther,
        List<WhenTest> tests,
        Expr guard,
        Statement body,
        int lineIndex
    ) {}

    /**
     * {@code EVALUATE subject [ALSO subject...] ... END EVALUATE} (section
     * 6). Per section 6.4's own "Implementation shape": one node holding
     * subjects and clauses directly, evaluated and dispatched synchronously
     * by {@code execEvaluate} -- unlike {@link HandledBlock}/{@link
     * HandledTransaction}, EVALUATE's clause bodies are single statements
     * (the rest of their own WHEN line), not multi-line bodies needing a
     * line-index-reference scheme, so folding everything into one AST node
     * is both what section 6.4 asks for and the simpler choice here.
     * Resolved from the flat {@code EvaluateHeader}/{@code WhenClauseLine}/
     * {@code EndEvaluate} marker lines by {@code RoutineBuilder}, mirroring
     * {@link HandledBlock}'s own resolution pass.
     */
    public record Evaluate(
        List<Expr> subjects,
        List<WhenClause> clauses,
        Expr postcondition
    ) implements Statement {}

    /** {@code EVALUATE subject [ALSO subject...]} -- the opening marker line, resolved into an {@link Evaluate} by {@code RoutineBuilder}. */
    public record EvaluateHeader(
        List<Expr> subjects,
        Expr postcondition
    ) implements Statement {}

    /** One {@code WHEN ...} marker line, resolved into a {@link WhenClause} by {@code RoutineBuilder}. */
    public record WhenClauseLine(WhenClause clause) implements Statement {
        public Expr postcondition() {
            return null;
        }
    }

    /** {@code END EVALUATE} -- closes an {@link EvaluateHeader}/{@link WhenClauseLine} run. */
    public record EndEvaluate(Expr postcondition) implements Statement {}

    // ---- CONDITIONS / HANDLE / CATCH / SIGNAL / RETRY (design doc §3) --

    /**
     * {@code CONDITION <n>(field1, field2, ...)} — declares a condition
     * type's field list up front (§3.2/§3.4). Collected once per routine by
     * {@link RoutineBuilder#build}, into a {@link ConditionRegistry}, the
     * same way tags are collected into {@code Routine.tags} — a
     * compile-time declaration, not something {@link Interpreter} executes
     * as a runtime effect (mirrors {@link Namespace}'s no-op-at-runtime
     * treatment).
     */
    public record ConditionDecl(
        String name,
        List<String> fields
    ) implements Statement {
        public Expr postcondition() {
            return null;
        }
    }

    /**
     * {@code SIGNAL <n>(field: expr, ...)} — raises a condition (§3.2).
     * {@code fields} is evaluated left to right at signal time; each value
     * is coerced to its M string form before being bound onto the
     * resulting {@link Condition}, per {@code MValue}'s everything-is-a-
     * string invariant.
     */
    public record Signal(
        String name,
        List<FieldInit> fields,
        Expr postcondition
    ) implements Statement {}

    /** One {@code field: expr} pair inside a {@code SIGNAL}. */
    public record FieldInit(String field, Expr value) {}

    /**
     * {@code DO ... END DO}, an explicitly-closed block (§3.2), optionally
     * carrying {@code HANDLE}/{@code CATCH} clauses. This is a DIFFERENT
     * node from the bare {@link Do} statement (which still opens an
     * implicit, dot-depth-delimited block exactly as today) — a
     * handler-capable block needs an explicit, unambiguous closing line for
     * {@link Interpreter} to know where {@code RETRY} jumps back to and
     * where a {@code CATCH} body resumes after, which the dot-depth
     * convention alone does not give a clean line index for.
     *
     * <p>Per {@link Stmt}'s own class doc (flat-routine, no nested-block
     * AST), this node does NOT hold its body as a nested statement list.
     * {@code bodyEndLine} is the (0-based) line index of the matching
     * {@code END DO}, resolved once by {@link RoutineBuilder} the same way
     * {@code Routine.tags} resolves tag references — {@link Interpreter}
     * walks the flat line array from the statement right after this one
     * up to (not including) {@code bodyEndLine} exactly like a bare
     * {@code Do}'s implicit block, just with an explicit rather than
     * dot-depth-implied end point. {@code handleClauses}/{@code
     * catchClauses} are themselves indices into the same flat line array
     * (the line the {@code HANDLE <n> AS x} / {@code CATCH <n> AS x}
     * header occupies), resolved at the same build pass; each clause's
     * body runs from the statement after that header line up to the next
     * {@code HANDLE}/{@code CATCH} header or {@code END DO}, whichever
     * comes first.
     */
    public record HandledBlock(
        int bodyEndLine,
        List<HandlerClauseRef> handleClauses,
        List<HandlerClauseRef> catchClauses,
        Expr postcondition
    ) implements Statement {}

    /**
     * One {@code HANDLE}/{@code CATCH} clause header, as a line reference
     * rather than a nested body — see {@link HandledBlock} class doc for
     * why. {@code conditionName} is {@code null} for {@code <ANYTHING>}
     * (matches any signaled condition regardless of declared name).
     */
    public record HandlerClauseRef(
        String conditionName, // null == <ANYTHING>
        String binding, // the `AS x` local name conditions fields are exposed through
        int headerLine, // 0-based line index of this HANDLE/CATCH header
        boolean isHandle // true = HANDLE (retry-capable), false = CATCH (unwind-and-continue)
    ) {}

    /**
     * {@code HANDLE <n> AS binding} — a clause header line. Parsed as an
     * ordinary statement (so {@code RoutineBuilder} can locate it by line
     * index while building the enclosing {@link HandledBlock}'s clause
     * list), but never executed directly by {@link Interpreter}'s normal
     * fall-through dispatch — reaching one during ordinary top-to-bottom
     * execution (i.e. NOT via a signal being matched to it) means control
     * fell through the end of the previous clause/block body without a
     * {@code RETRY}, which is exactly the parse-time-rejected case from
     * §3.2 ("a HANDLE body that falls off its end without executing RETRY
     * is a parse-time-detectable error") for the retry-capable case, or,
     * for a {@code CATCH} header being reached by fall-through, is simply
     * unreachable in a well-formed routine (the enclosing body always
     * exits via {@code RETRY}, an unwinding {@code SIGNAL}, or normal
     * completion before reaching the next header) and is treated as an
     * ordinary jump-past-END-DO by {@link Interpreter}, consistent with
     * "falls through to whatever follows END DO."
     */
    public record HandleHeader(
        String conditionName,
        String binding
    ) implements Statement {
        public Expr postcondition() {
            return null;
        }
    }

    /** {@code CATCH <n> AS binding} — see {@link HandleHeader}'s doc; identical shape, unwind-only semantics. */
    public record CatchHeader(
        String conditionName,
        String binding
    ) implements Statement {
        public Expr postcondition() {
            return null;
        }
    }

    /**
     * {@code END DO} — closes a {@link HandledBlock}. Distinct from
     * {@link EndTransaction} (which {@code END TRANSACTION} still produces)
     * since they close different stack kinds in {@link Interpreter}; kept
     * as separate node types rather than one generic {@code EndBlock},
     * matching {@code Stmt.java}'s existing preference for one concrete
     * node per statement shape over a generic tagged-union node.
     */
    public record EndDo(Expr postcondition) implements Statement {}

    /**
     * {@code RETRY [WITH field=expr, ...]} — legal only inside a
     * {@code HANDLE} clause body (checked by {@link Interpreter} at
     * execution time, not by the parser, consistent with how {@code Stmt
     * .Quit}'s "which case is legal" note already defers a similar
     * context-dependent legality check to the interpreter rather than the
     * parser). {@code withFields} seeds the small per-block retry context
     * (§3.2's "fields passed via WITH are available to expressions inside
     * the block on the next pass") before jumping back to the enclosing
     * {@link HandledBlock}'s first statement.
     */
    public record Retry(
        List<FieldInit> withFields,
        Expr postcondition
    ) implements Statement {}

    // ---- SCHEMA --------------------------------------------------------

    /**
     * {@code SCHEMA name FIELD fieldName TYPE type [REQUIRED]} — declares
     * a schema and registers it in the global {@link com.phase.db.model.SchemaRegistry}.
     * One statement can declare one field; multiple SCHEMA statements share
     * the same schema name and accumulate fields at routine-build time.
     */
    public record SchemaDecl(
        String schemaName,
        String fieldName,
        com.phase.db.model.Schema.PhaseType fieldType,
        boolean required
    ) implements Statement {
        public Expr postcondition() {
            return null;
        }
    }

    // ---- GRAPH / EDGES -------------------------------------------------

    /**
     * {@code EDGE FROM ^GRAPH(graphName,src) TO dst [WEIGHT w]} — creates
     * or updates a directed edge in the named graph.
     */
    public record EdgeCreate(
        Expr.GlobalRef graphRef,
        Expr dst,
        Expr weight
    ) implements Statement {
        public Expr postcondition() {
            return null;
        }
    }

    /**
     * {@code EDGE DELETE graphName src dst} — removes a directed edge.
     */
    public record EdgeDelete(
        Expr.GlobalRef graphRef,
        Expr dst
    ) implements Statement {
        public Expr postcondition() {
            return null;
        }
    }

    // ---- SECONDARY INDEX -----------------------------------------------

    /**
     * {@code INDEX ON ^global(*,...) AS indexName} — declares a secondary
     * index on the wildcard-marked subscript position of {@code sourceRef},
     * and immediately backfills it against any existing data (design doc
     * §11.3/§11.4). {@code sourceRef} is a real {@link Expr.GlobalRef}
     * rather than a bare global-name string, so the thing being indexed
     * stays visible and checkable at the declaration site — the same
     * reasoning that decided {@code EDGE FROM ^GRAPH(...)} over a bare
     * graph-name string (§10.2). {@code wildcardPosition} is the zero-based
     * index, among {@code sourceRef.subscripts()}, of the subscript written
     * as {@code *} in the source text; the parser resolves this once at
     * parse time rather than leaving it to be re-derived at execution time.
     *
     * <p>Execution is NOT simply "register this index" — per §11.4/§11.5,
     * {@code INDEX ON} runs a chunked backfill against the source global's
     * existing entries, tracked via durable {@code ^_IDXMETA(indexName,...)}
     * status ({@code BUILDING}/{@code READY}/{@code CORRUPT}), and any
     * failure signals {@code <INDEX-BUILD-FAILED>} (§11.6) rather than
     * propagating a raw internal exception.
     */
    public record IndexDecl(
        Expr.GlobalRef sourceRef,
        int wildcardPosition,
        String indexName
    ) implements Statement {
        public Expr postcondition() {
            return null;
        }
    }

    /**
     * {@code INDEX DELETE indexName} — drops a previously declared index:
     * removes its {@code ^_IDX_<indexName>} entries, its
     * {@code ^_IDXMETA(indexName,...)} status record, and its in-memory
     * registration. Unlike {@code KILL}, this always targets the whole
     * index as one unit; there is no partial-index-delete form.
     */
    public record IndexDrop(String indexName) implements Statement {
        public Expr postcondition() {
            return null;
        }
    }

    /**
     * {@code REBUILD INDEX indexName} — design doc §11.5: re-enters the
     * identical chunked-backfill loop {@code IndexDecl} itself runs,
     * resuming from the persisted {@code LAST-PATH} rather than necessarily
     * rescanning from the source global's root. Safe to run against an
     * index already in {@code READY} state (re-backfills from the last
     * recorded position, which is a no-op in practice since every already-
     * indexed entry's write is idempotent — see §11.5's point 3) as well as
     * against one found {@code CORRUPT} on database open, which is this
     * statement's primary, intended use.
     */
    public record RebuildIndex(String indexName) implements Statement {
        public Expr postcondition() {
            return null;
        }
    }

    // ---- MACLIB (design doc §9.3) --------------------------------------

    /**
     * {@code DEFINE MACRO pattern-tokens... AS "body"} — declares (or
     * redefines) a runtime-mutable, data-stored macro in {@code ^MACLIB}.
     * {@code patternText} is the full pattern as written (e.g. {@code "MAX
     * BETWEEN &A AND &B"}), used both as {@code ^MACLIB}'s storage key and
     * as {@code MacroRegistry}'s lookup key; {@code paramNames} is every
     * {@code &NAME} token within it, in declaration order; {@code rawBody}
     * is the body text exactly as written, stored verbatim in {@code
     * ^MACLIB(pattern,"BODY")} for {@code LIST MACLIB}-style introspection,
     * while {@code body} is that same text already compiled once into an
     * ordinary {@code Expr} tree (§9.3: "a macro body compiles to an
     * ordinary Expr tree, not a second parallel expression language").
     */
    public record DefineMacro(
        String patternText,
        List<String> paramNames,
        String rawBody,
        Expr body
    ) implements Statement {
        public Expr postcondition() {
            return null;
        }
    }

    /** {@code DROP MACRO "pattern text"} — removes a previously defined macro; a tombstone, per §9.3, recoverable via ordinary global time-travel on {@code ^MACLIB}. */
    public record DropMacro(Expr pattern) implements Statement {
        public Expr postcondition() {
            return null;
        }
    }

    /**
     * A MACLIB macro invoked from STATEMENT position (§9.3's "both
     * statement and expression position"): the macro's body is evaluated
     * for its side effects and the result discarded, mirroring how {@code
     * execDo} already evaluates positional {@code DO} arguments purely for
     * side effects.
     */
    public record MacroStmt(Expr.MacroCall call) implements Statement {
        public Expr postcondition() {
            return null;
        }
    }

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
    public record Line(
        String tag,
        /**
         * Formal parameter names from a tag line's optional {@code (P1,P2)}
         * list (design doc §4.3), in declaration order; empty when this
         * line has no tag or the tag took no parameters. Bound positionally
         * to a {@code CALL}/{@code DO}'s arguments by {@link Interpreter}'s
         * call-binding step — see {@code Routine.tagParams}.
         */
        List<String> tagParams,
        List<Statement> statements,
        int doBlockDepth,
        int sourceLineNumber
    ) {}

    /** A fully parsed routine: name plus its flat, ordered line list, and a tag→line-index map. */
    public record Routine(
        String name,
        List<Line> lines,
        /** Tag name -> 0-based index in `lines` */
        java.util.Map<String, Integer> tags,
        /** Tag name -> formal parameter names (design doc §4.3), collected the same pass as `tags`. */
        java.util.Map<String, List<String>> tagParams,
        String namespace
    ) {}
}
