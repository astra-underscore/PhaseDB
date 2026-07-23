package com.phase.db.lang;

import java.util.List;

/**
 * Expression AST nodes.
 *
 * <h2>Why there's no precedence climbing here</h2>
 * M76 has no operator precedence at all — binary operators associate
 * strictly left-to-right, full stop. {@code 2+3*4} is {@code (2+3)*4 = 20},
 * not 14. This is a real, well-known M quirk, not a simplification on our
 * part; the parser reflects it directly (see {@code Parser#parseExpr}) by
 * building a left-associative chain with no precedence table at all. The
 * only nesting in the expression grammar comes from explicit parentheses
 * and from unary prefix operators.
 *
 * <h2>Shape, for a future bytecode pass</h2>
 * This tree is intentionally flat and side-effect-free to walk: every node
 * either holds literal data or references to child {@code Expr}s, with no
 * hidden environment capture. A bytecode compiler can walk this and emit a
 * stack-machine program in a single post-order pass with no additional
 * lowering step.
 */
public sealed interface Expr {
    /** Numeric literal. M has one numeric type; canonical form is handled at eval time. */
    record NumberLit(String text) implements Expr {}

    /** String literal (already unescaped by the tokenizer — no more {@code ""} pairs). */
    record StringLit(String text) implements Expr {}

    /** Bare local variable read, e.g. {@code X} or {@code %TEMP}. */
    record LocalRef(String name) implements Expr {}

    /**
     * Subscripted local read, e.g. {@code X(1,"A")}. Zero-subscript case
     * ({@code X()}) is not legal M and is rejected by the parser, which
     * emits {@link LocalRef} for the no-parens form instead.
     */
    record LocalIndex(String name, List<Expr> subscripts) implements Expr {}

    /**
     * Global reference, e.g. {@code ^ORDERS(id,"PRICE")} or bare {@code ^ORDERS}.
     * {@code asOf} is null for a live (non-time-traveled) reference; non-null
     * holds the bracket expression from {@code ^[expr]ORDERS(...)} (design
     * doc §2.1/§2.2) — the evaluator dispatches on asOf's runtime type
     * (numeric → tx id, string → timestamp) at evaluation time, per §2.2;
     * this node does not pre-classify it.
     */
    record GlobalRef(
        String name,
        List<Expr> subscripts,
        Expr asOf
    ) implements Expr {}

    /** {@code $INTRINSIC(args...)} function call, e.g. {@code $ORDER(^X(1))}, {@code $DATA(^X)}. */
    record IntrinsicCall(String name, List<Expr> args) implements Expr {}

    /** {@code $NAME} with no parens — special variables like {@code $TEST}, {@code $JOB}, {@code $HOROLOG}. */
    record IntrinsicVar(String name) implements Expr {}

    /** Unary prefix, e.g. {@code -X}, {@code +X}. */
    record Unary(Token.Type op, Expr operand) implements Expr {}

    /** {@code 'X} — logical NOT prefix. Kept distinct from {@link Unary} since it's truth-value, not arithmetic. */
    record Not(Expr operand) implements Expr {}

    /**
     * Left-associative binary chain: {@code left op right}, where {@code left}
     * may itself be a {@code Binary} from folding an earlier operator in the
     * same left-to-right scan — see class doc. Covers {@code + - * ** / \ _
     * = < > ' (via Not wrapping) [ ]] & !} and the M `?` pattern-match operator.
     */
    record Binary(Expr left, Token.Type op, Expr right) implements Expr {}

    /** Parenthesized sub-expression, kept as an explicit node so re-printing/formatting can round-trip. */
    record Group(Expr inner) implements Expr {}

    /**
     * {@code @indirection} — lexed as {@link Token.Type#AT} per the tokenizer,
     * not evaluated yet (design doc §1.3 / Tokenizer class doc). Parsed so
     * the grammar doesn't choke on it, but the interpreter throws on eval.
     */
    record Indirect(Expr target) implements Expr {}

    /**
     * A vector literal: {@code [1, 2, 3]}.  The components are stored as
     * pre-parsed {@link Expr} nodes (typically {@link NumberLit}s but may
     * be any expression).  The interpreter evaluates each component and
     * joins them with commas to form the canonical {@link com.phase.db.lang.VectorUtil}
     * comma-separated string.
     */
    record VectorLiteral(java.util.List<Expr> components) implements Expr {}

    /**
     * Graph traversal: {@code PATH FROM graphRef TO dst [UNDIRECTED] [LIMIT limit]}
     * or {@code SHORTEST FROM graphRef TO dst [UNDIRECTED] [LIMIT limit]}.
     * {@code undirected} widens neighbour discovery at each traversal step
     * to also follow edges pointing INTO the current vertex, not just ones
     * pointing out of it — there is no reverse-edge index (design doc §10:
     * only outbound {@code EDGES} children are ever stored), so this comes
     * at real cost: an undirected step scans every sibling vertex under the
     * same graph prefix rather than a single direct subscript lookup. See
     * {@code Interpreter.neighbours}'s doc for the exact mechanism and its
     * complexity.
     */
    record PathQuery(
        Expr.GlobalRef graphRef,
        Expr dst,
        boolean shortest,
        boolean undirected,
        Expr limit
    ) implements Expr {}

    /**
     * {@code CALL tag(args...)} / {@code CALL tag(&ref, args...)} — design
     * doc §4.2, the value-producing counterpart to statement-position
     * {@code DO}. {@code target} reuses {@link Stmt.Ref} (the same
     * tag/routine addressing {@code DO}/{@code GOTO} already use).
     * Evaluated in ordinary expression position, {@code eval()} yields only
     * the FIRST value the callee returned (via {@code RETURN}/{@code QUIT});
     * the full multi-value list is only destructured at a {@code SET}
     * target-list site (§4.2's own example), handled by {@link
     * Stmt.CallAssign} rather than by this node directly, since ordinary
     * expression contexts (a single arithmetic slot, a WRITE argument) have
     * nowhere to put more than one value.
     */
    record Call(Stmt.Ref target, List<CallArg> args) implements Expr {}

    /**
     * One {@code CALL} argument: {@code byRef} true for the {@code &name}
     * form (design doc §4.4), which requires {@code value} to be a bare
     * {@link LocalRef} — aliasing only makes sense for a nameable local
     * slot in the caller's own {@link Environment}, not an arbitrary
     * expression or a global.
     */
    record CallArg(boolean byRef, Expr value) {}

    /**
     * {@code REF(name, sub1, sub2, ...)} (design doc §9.2) — dynamic
     * reference construction without string-eval indirection. {@code name}
     * and every subscript are ordinary expressions, evaluated at the point
     * of use exactly like any other subscript already is; nothing here is
     * re-tokenized or re-parsed. {@code name}'s evaluated string decides
     * global vs. local: a leading {@code ^} (stripped) means the reference
     * resolves against {@link GlobalRef}'s storage, otherwise it resolves
     * against a local ({@link LocalRef} when {@code subscripts} is empty,
     * {@link LocalIndex} otherwise) — the same dispatch the rest of the
     * language already uses to distinguish the two. Legal both in
     * assignment position ({@code SET REF(gname, path) = value}) and in
     * ordinary read position, and resolved by the interpreter into the
     * exact same {@link GlobalRef}/{@link LocalRef}/{@link LocalIndex} node
     * shapes it already knows how to assign/read/kill, so no read, write,
     * or index-maintenance logic is duplicated for this indirection.
     */
    record RefTarget(Expr name, List<Expr> subscripts) implements Expr {}

    /**
     * {@code CLOSURE tag[(...)] CAPTURING name=expr, name=expr, ...}
     * (design doc §4.5) — a value-snapshot closure literal. Every capture's
     * expression is evaluated exactly once, when this literal itself is
     * evaluated (NOT re-evaluated on each later invocation), and the
     * result is encoded into an ordinary string value so it can be stored
     * in a plain local like any other Phase value, consistent with {@code
     * MValue}'s everything-is-a-string invariant — see {@code
     * Interpreter.evalClosureLit}/{@code Interpreter.closureIfAny} for the
     * encode/decode pair.
     */
    record ClosureLit(
        Stmt.Ref target,
        List<Stmt.FieldInit> captures
    ) implements Expr {}

    /**
     * {@code IF cond THEN thenExpr ELSE elseExpr END IF} (design doc §9.3)
     * — an expression-position conditional, revived from the pre-fork
     * design's {@code FormulaIf}. A sibling to {@link Group}: usable
     * anywhere an expression is legal (e.g. {@code SET x = IF ... THEN ...
     * ELSE ... END IF}), unlike statement-position {@code IF}, which gates
     * subsequent statements via {@code $TEST} rather than producing a
     * value.
     */
    record IfExpr(Expr cond, Expr thenExpr, Expr elseExpr) implements Expr {}

    /**
     * One resolved invocation of a MACLIB macro (design doc §9.3):
     * {@code pattern} is the macro's full declared pattern text (the exact
     * key it is registered under in {@code MacroRegistry}), and {@code args}
     * holds one already-parsed {@code Expr} per {@code &PARAM} slot in that
     * pattern, in declaration order — evaluated at macro-invocation time
     * and bound as fresh locals (named after each {@code &PARAM}) in a
     * scratch frame the macro's compiled body is evaluated against,
     * mirroring how {@code CALL}'s own arguments are bound into a callee's
     * frame (§4).
     */
    record MacroCall(String pattern, List<Expr> args) implements Expr {}
}
