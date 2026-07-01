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
    record GlobalRef(String name, List<Expr> subscripts, Expr asOf) implements Expr {}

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
}
