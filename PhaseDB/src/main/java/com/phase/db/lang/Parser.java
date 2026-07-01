package com.phase.db.lang;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Recursive-descent parser from a flat {@link Token} list (one line's worth,
 * from {@link Tokenizer}) to the {@link Stmt}/{@link Expr} AST.
 *
 * <h2>Command abbreviation</h2>
 * Per the {@link Tokenizer} class doc, case-insensitive command-keyword
 * matching (including abbreviations like {@code S} for {@code SET}) is the
 * parser's job, not the lexer's. {@link #COMMANDS} is the single lookup
 * table for this — every command word the parser accepts, keyed by its
 * full uppercase name, with {@link #abbreviationsOf} generating the
 * standard M abbreviation (first letter, or first two/three for the
 * multi-word-colliding ones) at table-build time so there is exactly one
 * place that knows the mapping.
 *
 * <h2>Whitespace-driven argument boundaries</h2>
 * Per {@link Token.Type#SEP}'s class doc: one space starts a command's
 * argument list, two-or-more spaces (or a command that takes zero args
 * followed by one space) means "next command starts here." This parser
 * reads that directly off the SEP run length between statements.
 *
 * <h2>Expression grammar: conventional operator precedence</h2>
 * Phase design doc §2 retires M76's flat left-to-right, no-precedence rule.
 * {@link #parseExpr} is a thin entry point into a ladder of precedence
 * levels ({@link #parseOr} down through {@link #parseUnary}), each layer
 * left-associative (except {@link #parsePower}, right-associative, the
 * conventional choice for exponentiation) and calling down to the next
 * tighter-binding layer — see the block comment above that ladder for the
 * full ordering. {@code Expr.Binary} itself is unchanged; only how deeply
 * this parser nests calls to build one differs from a flat scan.
 */
public final class Parser {

    // -----------------------------------------------------------------------
    // Command table
    // -----------------------------------------------------------------------

    private enum Cmd {
        SET, KILL, WRITE, IF, ELSE, FOR, DO, GOTO, QUIT, NEW, LOCK, UNLOCK, TRANSACTION, END, NAMESPACE
    }

    /**
     * full name (uppercase) -> Cmd. Full words only — Phase design doc §1.2
     * retires mandatory/accepted terseness: "Abbreviated command forms (S
     * for SET) remain legal" was the M76-fidelity position; Phase's decision
     * (per project direction) is a clean cutover to full words only, no
     * abbreviated forms accepted at all. A future REPL convenience layer
     * could reintroduce abbreviation expansion at the input-editing level
     * without this table needing to know about it — kept out of the parser
     * itself so "what does this source mean" never depends on an expansion
     * table.
     */
    private static final Map<String, Cmd> COMMANDS = new LinkedHashMap<>();
    static {
        put(Cmd.SET,    "SET");
        put(Cmd.KILL,   "KILL");
        put(Cmd.WRITE,  "WRITE");
        put(Cmd.IF,     "IF");
        put(Cmd.ELSE,   "ELSE");
        put(Cmd.FOR,    "FOR");
        put(Cmd.DO,     "DO");
        put(Cmd.GOTO,   "GOTO");
        put(Cmd.QUIT,   "QUIT");
        put(Cmd.NEW,    "NEW");
        put(Cmd.LOCK,   "LOCK");
        put(Cmd.UNLOCK, "UNLOCK");
        put(Cmd.TRANSACTION, "TRANSACTION");
        put(Cmd.END,    "END");
        put(Cmd.NAMESPACE, "NAMESPACE");
    }
    private static void put(Cmd c, String full) {
        COMMANDS.put(full, c);
    }

    // -----------------------------------------------------------------------
    // State
    // -----------------------------------------------------------------------

    private final List<Token> toks;
    private int pos;
    /** Tracks the most recent bare-DO's leading-dot depth for this call (single line at a time). */
    public Parser(List<Token> tokens) {
        this.toks = tokens;
        this.pos = 0;
    }

    // -----------------------------------------------------------------------
    // Entry points
    // -----------------------------------------------------------------------

    /**
     * Parse one already-tokenized source line into a {@link Stmt.Line}.
     *
     * @param dotDepth   count of leading '.' dotted-block markers already
     *                   stripped by the caller (the routine loader owns
     *                   splitting "...." from the tag/command text since
     *                   that's a routine-source-layout concern, not a
     *                   per-line tokenization concern — see Tokenizer doc).
     * @param sourceLine 1-based line number, for diagnostics only.
     */
    public static Stmt.Line parseLine(List<Token> tokens, int dotDepth, int sourceLine) {
        Parser p = new Parser(tokens);
        return p.line(dotDepth, sourceLine);
    }

    /** Parse a single free-standing expression (e.g. for a REPL). */
    public static Expr parseExpression(List<Token> tokens) {
        Parser p = new Parser(tokens);
        Expr e = p.parseExpr();
        p.expectEof();
        return e;
    }

    // -----------------------------------------------------------------------
    // Line / tag
    // -----------------------------------------------------------------------

    private Stmt.Line line(int dotDepth, int sourceLine) {
        String tag = null;
        // A tag is a bare NAME at column 0 with no leading SEP (Tokenizer doc:
        // "a label is lexically just a NAME at column 0 with no leading space").
        // Ambiguity: a command word can ALSO legally start at column 0 (a line
        // with no leading space, e.g. "IF X WRITE Y" with no tag) — M
        // disambiguates this the same way real implementations do: if the
        // column-0 NAME is a recognized command keyword/abbreviation, it's
        // the command, not a tag (a valid M tag is never simultaneously a
        // valid command-word spelling in the same position a command could
        // start, since the parser always needs at least one unambiguous
        // interpretation). This mirrors real M76 parsers' tag-vs-command
        // resolution rule exactly.
        if (cur().is(Token.Type.NAME) && cur().start == 0
                && !COMMANDS.containsKey(cur().text.toUpperCase(java.util.Locale.ROOT))) {
            tag = cur().text;
            advance();
            // Optional tag argument list "TAG(P1,P2)" — 76 baseline: parsed but
            // parameter binding on DO TAG(...) call is a routine-loader/interpreter
            // concern; here we just don't choke on the parens if present.
            if (cur().is(Token.Type.LPAREN)) {
                while (!cur().is(Token.Type.RPAREN) && !cur().is(Token.Type.EOF)) advance();
                if (cur().is(Token.Type.RPAREN)) advance();
            }
        }
        skipSep();
        List<Stmt.Statement> statements = new ArrayList<>();
        while (!cur().is(Token.Type.EOF) && !cur().is(Token.Type.EOL) && !cur().is(Token.Type.COMMENT)) {
            statements.addAll(statement());
            // Between statements: a SEP of length >= 1 separates commands once
            // the previous command's argument list has ended. skipSep() below
            // consumes it; individual statement parsers stop at the SEP that
            // ends their own argument list (see argListEnd()).
            skipSep();
        }
        return new Stmt.Line(tag, statements, dotDepth, sourceLine);
    }

    // -----------------------------------------------------------------------
    // Statement dispatch
    // -----------------------------------------------------------------------

    private List<Stmt.Statement> statement() {
        Token word = expect(Token.Type.NAME, "command word");
        Cmd cmd = COMMANDS.get(word.text.toUpperCase(java.util.Locale.ROOT));
        if (cmd == null) {
            return List.of(unsupported(word.text));
        }
        // Command word may be immediately followed by SEP (arg list starts)
        // or immediately by ':' (postcondition, no args before it) or by
        // end-of-line/another SEP-run (zero-arg command).
        return switch (cmd) {
            case SET    -> parseSet();
            case KILL   -> parseKill();
            case WRITE  -> parseWrite();
            case IF     -> parseIf();
            case ELSE   -> parseElse();
            case FOR    -> parseFor();
            case DO     -> parseDo();
            case GOTO   -> parseGoto();
            case QUIT   -> parseQuit();
            case NEW    -> parseNew();
            case LOCK   -> parseLock(false);
            case UNLOCK -> parseLock(true);
            case TRANSACTION -> parseTransaction();
            case END    -> parseEnd();
            case NAMESPACE -> parseNamespace();
        };
    }

    private Stmt.Unsupported unsupported(String word) {
        StringBuilder raw = new StringBuilder();
        while (!atArgListEnd()) { raw.append(cur().text); advance(); }
        return new Stmt.Unsupported(word, raw.toString());
    }

    // -----------------------------------------------------------------------
    // Postcondition — ':' expr, appears right after the command word (before
    // any SEP) or right after the command's own colon-delimited syntax
    // (FOR/LOCK already use ':' internally, so postcondition placement for
    // those is handled inline in their own parse methods instead of here).
    // -----------------------------------------------------------------------

    /** Reads a `:expr` postcondition if present at the current position (no leading SEP). */
    private Expr maybePostcondition() {
        if (cur().is(Token.Type.COLON)) {
            advance();
            return parseExpr();
        }
        return null;
    }

    // -----------------------------------------------------------------------
    // SET
    // -----------------------------------------------------------------------

    private List<Stmt.Statement> parseSet() {
        Expr postcondition = maybePostcondition();
        skipOneArgSep();
        List<Stmt.SetTarget> assignments = new ArrayList<>();
        assignments.add(parseSetTarget());
        while (cur().is(Token.Type.COMMA)) {
            advance();
            assignments.add(parseSetTarget());
        }
        return List.of(new Stmt.Set(assignments, postcondition));
    }

    private Stmt.SetTarget parseSetTarget() {
        Expr target = parsePrimary(); // LocalRef/LocalIndex/GlobalRef only, but reuse primary parse
        Expr expecting = null;
        if (pos < toks.size() && cur().is(Token.Type.NAME) && cur().text.toUpperCase(java.util.Locale.ROOT).equals("EXPECTING")) {
            advance();
            expecting = parseExpr();
        }
        expect(Token.Type.EQUAL, "'=' in SET argument");
        Expr value = parseExpr();
        return new Stmt.SetTarget(target, expecting, value);
    }

    // -----------------------------------------------------------------------
    // KILL
    // -----------------------------------------------------------------------

    private List<Stmt.Statement> parseKill() {
        Expr postcondition = maybePostcondition();
        if (atArgListEnd()) {
            return List.of(new Stmt.Kill(List.of(), postcondition)); // bare KILL: kill all locals
        }
        skipOneArgSep();
        List<Expr> targets = new ArrayList<>();
        targets.add(parsePrimary());
        while (cur().is(Token.Type.COMMA)) {
            advance();
            targets.add(parsePrimary());
        }
        return List.of(new Stmt.Kill(targets, postcondition));
    }

    // -----------------------------------------------------------------------
    // WRITE
    // -----------------------------------------------------------------------

    private List<Stmt.Statement> parseWrite() {
        Expr postcondition = maybePostcondition();
        List<Stmt.WriteItem> items = new ArrayList<>();
        if (atArgListEnd()) return List.of(new Stmt.Write(items, postcondition));
        skipOneArgSep();
        items.add(parseWriteItem());
        while (cur().is(Token.Type.COMMA)) {
            advance();
            items.add(parseWriteItem());
        }
        return List.of(new Stmt.Write(items, postcondition));
    }

    private Stmt.WriteItem parseWriteItem() {
        if (cur().is(Token.Type.BANG)) { advance(); return new Stmt.WriteNewline(); }
        if (cur().is(Token.Type.HASH)) { advance(); return new Stmt.WriteFormFeed(); }
        if (cur().is(Token.Type.QUESTION)) { advance(); return new Stmt.WriteTab(parseExpr()); }
        return new Stmt.WriteExpr(parseExpr());
    }

    // -----------------------------------------------------------------------
    // IF / ELSE
    // -----------------------------------------------------------------------

    private List<Stmt.Statement> parseIf() {
        Expr postcondition = maybePostcondition();
        if (atArgListEnd()) {
            // Argumentless IF is not 76-standard on its own (that's the dotted-
            // block dialect extension) but tolerate zero conditions gracefully
            // by treating it as always-true, rather than throwing, since a
            // future dotted-IF extension can reinterpret this node.
            return List.of(new Stmt.If(List.of(), postcondition));
        }
        skipOneArgSep();
        List<Expr> conds = new ArrayList<>();
        conds.add(parseExpr());
        while (cur().is(Token.Type.COMMA)) {
            advance();
            conds.add(parseExpr());
        }
        return List.of(new Stmt.If(conds, postcondition));
    }

    private List<Stmt.Statement> parseElse() {
        Expr postcondition = maybePostcondition();
        return List.of(new Stmt.Else(postcondition));
    }

    // -----------------------------------------------------------------------
    // FOR
    // -----------------------------------------------------------------------

    private List<Stmt.Statement> parseFor() {
        Expr postcondition = maybePostcondition();
        if (atArgListEnd()) return List.of(new Stmt.For(null, null, null, null, postcondition));
        skipOneArgSep();
        if (cur().is(Token.Type.NAME) && cur().text.toUpperCase(java.util.Locale.ROOT).equals("EACH")) {
            advance();
            skipOneArgSep();
            Expr var = parsePrimary();
            skipOneArgSep();
            Token inTok = expect(Token.Type.NAME, "IN after FOR EACH var");
            if (!inTok.text.toUpperCase(java.util.Locale.ROOT).equals("IN")) throw err("Expected IN after FOR EACH var");
            skipOneArgSep();
            Expr collection = parsePrimary();

            // Lower FOR EACH to:
            // SET var = ""
            // FOR
            // SET var = $ORDER(collection(var))
            // QUIT:var=""
            List<Stmt.Statement> expanded = new ArrayList<>();
            expanded.add(new Stmt.Set(List.of(new Stmt.SetTarget(var, null, new Expr.StringLit(""))), postcondition));
            expanded.add(new Stmt.For(null, null, null, null, null));
            
            // build collection(var)
            Expr targetItem;
            if (collection instanceof Expr.LocalRef r) {
                targetItem = new Expr.LocalIndex(r.name(), List.of(var));
            } else if (collection instanceof Expr.LocalIndex idx) {
                List<Expr> newSubs = new ArrayList<>(idx.subscripts());
                newSubs.add(var);
                targetItem = new Expr.LocalIndex(idx.name(), newSubs);
            } else if (collection instanceof Expr.GlobalRef g) {
                List<Expr> newSubs = new ArrayList<>(g.subscripts());
                newSubs.add(var);
                targetItem = new Expr.GlobalRef(g.name(), newSubs, g.asOf());
            } else {
                throw err("Unsupported collection type for FOR EACH");
            }
            Expr orderCall = new Expr.IntrinsicCall("ORDER", List.of(targetItem));
            expanded.add(new Stmt.Set(List.of(new Stmt.SetTarget(var, null, orderCall)), null));
            Expr quitCond = new Expr.Binary(var, Token.Type.EQUAL, new Expr.StringLit(""));
            expanded.add(new Stmt.Quit(null, quitCond));
            return expanded;
        }

        Expr var = parsePrimary();
        expect(Token.Type.EQUAL, "'=' in FOR argument");
        Expr start = parseExprNoColon();
        Expr increment = null, stop = null;
        if (cur().is(Token.Type.COLON)) {
            advance();
            increment = parseExprNoColon();
            if (cur().is(Token.Type.COLON)) {
                advance();
                stop = parseExprNoColon();
            }
        }
        return List.of(new Stmt.For(var, start, increment, stop, postcondition));
    }

    // -----------------------------------------------------------------------
    // DO / GOTO
    // -----------------------------------------------------------------------

    private List<Stmt.Statement> parseDo() {
        Expr postcondition = maybePostcondition();
        if (atArgListEnd()) return List.of(new Stmt.Do(null, List.of(), postcondition));
        skipOneArgSep();
        Stmt.Ref target = parseRef();
        List<Expr> args = List.of();
        if (cur().is(Token.Type.LPAREN)) {
            advance();
            List<Expr> a = new ArrayList<>();
            if (!cur().is(Token.Type.RPAREN)) {
                a.add(parseExpr());
                while (cur().is(Token.Type.COMMA)) { advance(); a.add(parseExpr()); }
            }
            expect(Token.Type.RPAREN, "')' closing DO argument list");
            args = a;
        }
        return List.of(new Stmt.Do(target, args, postcondition));
    }

    private List<Stmt.Statement> parseGoto() {
        Expr postcondition = maybePostcondition();
        skipOneArgSep();
        Stmt.Ref target = parseRef();
        return List.of(new Stmt.Goto(target, postcondition));
    }

    /** `TAG`, `TAG^ROUTINE`, or bare `^ROUTINE`. */
    private Stmt.Ref parseRef() {
        String tag = null, routine = null;
        if (cur().is(Token.Type.NAME)) {
            tag = cur().text;
            advance();
        }
        if (cur().is(Token.Type.CARET)) {
            advance();
            Token r = expect(Token.Type.NAME, "routine name after '^'");
            routine = r.text;
        }
        if (tag == null && routine == null) {
            throw err("expected a DO/GOTO target (tag, TAG^ROUTINE, or ^ROUTINE)");
        }
        return new Stmt.Ref(tag, routine);
    }

    // -----------------------------------------------------------------------
    // QUIT
    // -----------------------------------------------------------------------

    private List<Stmt.Statement> parseQuit() {
        Expr postcondition = maybePostcondition();
        if (atArgListEnd()) return List.of(new Stmt.Quit(null, postcondition));
        skipOneArgSep();
        Expr value = parseExpr();
        return List.of(new Stmt.Quit(value, postcondition));
    }

    // -----------------------------------------------------------------------
    // NEW
    // -----------------------------------------------------------------------

    private List<Stmt.Statement> parseNew() {
        Expr postcondition = maybePostcondition();
        if (atArgListEnd()) return List.of(new Stmt.New(List.of(), postcondition)); // bare NEW: new all locals
        skipOneArgSep();
        List<String> names = new ArrayList<>();
        names.add(expect(Token.Type.NAME, "local name in NEW argument").text);
        while (cur().is(Token.Type.COMMA)) {
            advance();
            names.add(expect(Token.Type.NAME, "local name in NEW argument").text);
        }
        return List.of(new Stmt.New(names, postcondition));
    }

    // -----------------------------------------------------------------------
    // LOCK / UNLOCK
    // -----------------------------------------------------------------------

    private List<Stmt.Statement> parseLock(boolean isUnlockAlias) {
        Expr postcondition = maybePostcondition();
        if (atArgListEnd()) {
            // Bare LOCK (or UNLOCK with no args): release everything.
            return List.of(new Stmt.Lock(List.of(), null, postcondition));
        }
        skipOneArgSep();
        List<Stmt.LockTarget> targets = new ArrayList<>();
        targets.add(parseLockTarget(isUnlockAlias));
        while (cur().is(Token.Type.COMMA)) {
            advance();
            targets.add(parseLockTarget(isUnlockAlias));
        }
        Expr timeout = null;
        if (cur().is(Token.Type.COLON)) {
            advance();
            timeout = parseExpr();
        }
        return List.of(new Stmt.Lock(targets, timeout, postcondition));
    }

    private Stmt.LockTarget parseLockTarget(boolean isUnlockAlias) {
        Stmt.LockMode mode = isUnlockAlias ? Stmt.LockMode.DECREMENT : Stmt.LockMode.EXCLUSIVE;
        if (cur().is(Token.Type.PLUS)) { advance(); mode = Stmt.LockMode.INCREMENT; }
        else if (cur().is(Token.Type.MINUS)) { advance(); mode = Stmt.LockMode.DECREMENT; }
        Expr ref = parsePrimary();
        if (!(ref instanceof Expr.GlobalRef gref)) {
            throw err("LOCK target must be a global reference (e.g. ^ORDERS(id))");
        }
        return new Stmt.LockTarget(mode, gref);
    }

    // -----------------------------------------------------------------------
    // TRANSACTION
    // -----------------------------------------------------------------------

    private List<Stmt.Statement> parseTransaction() {
        Expr postcondition = maybePostcondition();
        return List.of(new Stmt.Transaction(postcondition));
    }

    private List<Stmt.Statement> parseEnd() {
        Expr postcondition = maybePostcondition();
        if (atArgListEnd()) {
            throw err("END must be followed by a block type (e.g. TRANSACTION)");
        }
        skipOneArgSep();
        Token type = expect(Token.Type.NAME, "block type after END");
        if (type.text.toUpperCase(java.util.Locale.ROOT).equals("TRANSACTION")) {
            return List.of(new Stmt.EndTransaction(postcondition));
        }
        throw err("Unsupported END block type: " + type.text);
    }

    // -----------------------------------------------------------------------
    // NAMESPACE
    // -----------------------------------------------------------------------

    private List<Stmt.Statement> parseNamespace() {
        if (cur().is(Token.Type.COLON)) throw err("NAMESPACE does not take a postcondition");
        skipOneArgSep();
        StringBuilder sb = new StringBuilder();
        sb.append(expect(Token.Type.NAME, "namespace prefix").text);
        
        while (pos < toks.size()) {
            if (toks.get(pos).text.equals(".")) {
                pos++;
                while (pos < toks.size() && toks.get(pos).is(Token.Type.SEP)) pos++;
                sb.append(".");
                sb.append(expect(Token.Type.NAME, "namespace part").text);
            } else {
                break;
            }
        }
        return List.of(new Stmt.Namespace(sb.toString()));
    }

    // -----------------------------------------------------------------------
    // Expression grammar — conventional operator precedence.
    //
    // Phase design doc §2: M76's flat left-to-right, no-precedence rule is
    // retired. Precedence, lowest to highest binding:
    //   1. &  !                (logical AND / OR)
    //   2. =  <  >  [  ]]  ?   (comparison / contains / sorts-after / pattern)
    //   3. _                   (string concatenation)
    //   4. +  -                (additive, binary)
    //   5. *  /  \  #          (multiplicative / int-div / modulo)
    //   6. **                  (exponentiation)
    //   7. unary -  +  '       (highest: prefix operators)
    //
    // Implemented as one recursive-descent layer per precedence level, each
    // calling down to the next — the conventional "precedence climbing via
    // explicit grammar layers" shape referenced in design doc §2.4.
    // Expr.Binary itself is unchanged; only how deeply Parser nests calls to
    // build it differs from the old flat loop.
    // -----------------------------------------------------------------------

    private Expr parseExpr() { return parseOr(); }

    /** Same as {@link #parseExpr} but stops before a top-level ':' — used inside FOR's colon-delimited slots. */
    private Expr parseExprNoColon() {
        // FOR's start/increment/stop expressions can't themselves contain a
        // bare top-level ':' (that would be ambiguous with FOR's own colon
        // separators) — parenthesize if you need one. This method is
        // identical to parseExpr(); the guard is structural (FOR calls this
        // instead of parseExpr at each colon-delimited slot) rather than a
        // different grammar, so it's just an alias kept for call-site clarity.
        return parseExpr();
    }

    // ---- Level 1: & ! (logical AND / OR, left-associative, not short-circuiting) ----

    private static final java.util.Set<Token.Type> LOGICAL_OPS =
        java.util.Set.of(Token.Type.AMP, Token.Type.BANG);

    private Expr parseOr() {
        Expr left = parseCompare();
        while (LOGICAL_OPS.contains(cur().type)) {
            Token.Type op = cur().type;
            advance();
            Expr right = parseCompare();
            left = new Expr.Binary(left, op, right);
        }
        return left;
    }

    // ---- Level 2: = < > [ ]] ? (comparison family, left-associative) ----
    // Apostrophe-negation (X'=Y, X'<Y, X'[Y, ...) belongs at exactly this
    // level: real M syntax puts the '\'' immediately before the operator it
    // negates, and every operator it can negate is a comparison-family
    // operator, so the check lives here rather than as a separate pass over
    // the whole expression grammar.

    private static final java.util.Set<Token.Type> COMPARE_OPS = java.util.Set.of(
        Token.Type.EQUAL, Token.Type.LT, Token.Type.GT,
        Token.Type.LBRACKET, Token.Type.RBRACKET2, Token.Type.QUESTION
    );

    private Expr parseCompare() {
        Expr left = parseConcat();
        while (true) {
            boolean negateThis = false;
            int savedPos = pos;
            if (cur().is(Token.Type.SQUOTE) && COMPARE_OPS.contains(peek(1).type)) {
                advance();
                negateThis = true;
            }
            if (!COMPARE_OPS.contains(cur().type)) {
                if (negateThis) pos = savedPos; // apostrophe wasn't followed by a comparison op after all
                break;
            }
            Token.Type op = cur().type;
            advance();
            Expr right = parseConcat();
            Expr bin = new Expr.Binary(left, op, right);
            left = negateThis ? new Expr.Not(bin) : bin;
        }
        return left;
    }

    // ---- Level 3: _ (string concatenation, left-associative) ----

    private Expr parseConcat() {
        Expr left = parseAdditive();
        while (cur().is(Token.Type.UNDERSCORE)) {
            advance();
            Expr right = parseAdditive();
            left = new Expr.Binary(left, Token.Type.UNDERSCORE, right);
        }
        return left;
    }

    // ---- Level 4: + - (additive, left-associative) ----

    private Expr parseAdditive() {
        Expr left = parseMultiplicative();
        while (cur().is(Token.Type.PLUS) || cur().is(Token.Type.MINUS)) {
            Token.Type op = cur().type;
            advance();
            Expr right = parseMultiplicative();
            left = new Expr.Binary(left, op, right);
        }
        return left;
    }

    // ---- Level 5: * / \ # (multiplicative / int-div / modulo, left-associative) ----

    private static final java.util.Set<Token.Type> MULT_OPS = java.util.Set.of(
        Token.Type.STAR, Token.Type.SLASH, Token.Type.BACKSLASH, Token.Type.HASH
    );

    private Expr parseMultiplicative() {
        Expr left = parsePower();
        while (MULT_OPS.contains(cur().type)) {
            Token.Type op = cur().type;
            advance();
            Expr right = parsePower();
            left = new Expr.Binary(left, op, right);
        }
        return left;
    }

    // ---- Level 6: ** (exponentiation, right-associative — conventional for power operators) ----

    private Expr parsePower() {
        Expr left = parseUnary();
        if (cur().is(Token.Type.STARSTAR)) {
            advance();
            Expr right = parsePower(); // right-recursive: right-associative, 2**3**2 = 2**(3**2)
            return new Expr.Binary(left, Token.Type.STARSTAR, right);
        }
        return left;
    }

    // ---- Level 7: unary - + ' (highest precedence, prefix) ----

    private Expr parseUnary() {
        if (cur().is(Token.Type.PLUS) || cur().is(Token.Type.MINUS)) {
            Token.Type op = cur().type;
            advance();
            return new Expr.Unary(op, parseUnary());
        }
        if (cur().is(Token.Type.SQUOTE)) {
            advance();
            return new Expr.Not(parseUnary());
        }
        if (cur().is(Token.Type.AT)) {
            advance();
            return new Expr.Indirect(parseUnary());
        }
        return parsePrimary();
    }

    private Expr parsePrimary() {
        Expr result = parsePrimaryBase();
        while (cur().is(Token.Type.LBRACKET) && isSliceSugarAhead()) {
            advance(); // consume '['
            Expr start = parseExprNoColon();
            Expr end = start; // if no colon, start == end
            if (cur().is(Token.Type.COLON)) {
                advance();
                end = parseExpr();
            }
            expect(Token.Type.RBRACKET, "']' closing slice sugar");
            result = new Expr.IntrinsicCall("EXTRACT", List.of(result, start, end));
        }
        return result;
    }

    private boolean isSliceSugarAhead() {
        if (!cur().is(Token.Type.LBRACKET)) return false;
        // Slice sugar is [ expr : expr ] or [ expr ]
        // A standard M operator is [ (contains).
        // To avoid ambiguity with A [ B ] C, we require NO space before the [, OR we require a colon inside.
        if (pos > 0 && !toks.get(pos - 1).is(Token.Type.SEP)) {
            // No space before '[' -> treat as slice (or syntax error if not matched)
            return true; 
        }
        // If there is space, we only treat as slice if there is a colon before the closing bracket
        int p = pos + 1;
        boolean foundColon = false;
        while (p < toks.size()) {
            Token.Type t = toks.get(p).type;
            if (t == Token.Type.COLON) foundColon = true;
            if (t == Token.Type.RBRACKET) return foundColon;
            if (t == Token.Type.LBRACKET) return false;
            if (t == Token.Type.EOF || t == Token.Type.EOL) return false;
            p++;
        }
        return false;
    }

    private Expr parsePrimaryBase() {
        Token t = cur();
        if (t.is(Token.Type.STRING) || t.is(Token.Type.STRING_PART)) {
            advance();
            Expr result = new Expr.StringLit(t.text);
            boolean isPart = t.is(Token.Type.STRING_PART);
            while (isPart) {
                Expr interp = parseExpr();
                Expr maskExpr = null;
                if (cur().is(Token.Type.COLON)) {
                    advance();
                    StringBuilder maskBuilder = new StringBuilder();
                    while (!cur().is(Token.Type.STRING) && !cur().is(Token.Type.STRING_PART) && !cur().is(Token.Type.EOF)) {
                        maskBuilder.append(cur().text);
                        // advance without skipping SEP
                        if (pos < toks.size() - 1) {
                            pos++;
                            while (pos < toks.size() - 1 && toks.get(pos).is(Token.Type.SEP)) pos++;
                        }
                    }
                    maskExpr = new Expr.StringLit(maskBuilder.toString());
                }

                if (!cur().is(Token.Type.STRING) && !cur().is(Token.Type.STRING_PART)) {
                    throw err("Expected end of interpolation part");
                }
                Token nextString = cur();
                advance();

                // Format if we had a mask
                if (maskExpr != null) {
                    interp = new Expr.IntrinsicCall("FMT", List.of(interp, maskExpr));
                }

                result = new Expr.Binary(result, Token.Type.UNDERSCORE, interp);
                if (!nextString.text.isEmpty()) {
                    result = new Expr.Binary(result, Token.Type.UNDERSCORE, new Expr.StringLit(nextString.text));
                }
                isPart = nextString.is(Token.Type.STRING_PART);
            }
            return result;
        }

        switch (t.type) {
            case NUMBER: advance(); return new Expr.NumberLit(t.text);
            case LPAREN: {
                advance();
                Expr inner = parseExpr();
                expect(Token.Type.RPAREN, "')' closing parenthesized expression");
                return new Expr.Group(inner);
            }
            case CARET: return parseGlobalRef();
            case INTRINSIC: return parseIntrinsic();
            case NAME: return parseLocalRef();
            default:
                throw err("unexpected token in expression: " + t);
        }
    }

    private Expr parseLocalRef() {
        Token name = expect(Token.Type.NAME, "local variable name");
        if (cur().is(Token.Type.LPAREN)) {
            advance();
            List<Expr> subs = new ArrayList<>();
            subs.add(parseExpr());
            while (cur().is(Token.Type.COMMA)) { advance(); subs.add(parseExpr()); }
            expect(Token.Type.RPAREN, "')' closing subscript list");
            return new Expr.LocalIndex(name.text, subs);
        }
        return new Expr.LocalRef(name.text);
    }

    /**
     * {@code ^NAME}, {@code ^NAME(subs...)}, or the time-travel bracket form
     * {@code ^[expr]NAME(subs...)}. Per {@link Token} class doc, the bracket
     * is only the time-travel form when it immediately follows the CARET
     * (zero-width gap, checked via source offsets) — otherwise a following
     * {@code [} is the ordinary "contains" operator and must NOT be consumed
     * here.
     */
    private Expr parseGlobalRef() {
        Token caret = expect(Token.Type.CARET, "'^'");
        Expr asOf = null;
        if (cur().is(Token.Type.LBRACKET) && cur().start == caret.end) {
            advance();
            asOf = parseExpr();
            expect(Token.Type.RBRACKET, "']' closing time-travel bracket");
        }
        Token name = expect(Token.Type.NAME, "global name after '^'");
        List<Expr> subs = new ArrayList<>();
        if (cur().is(Token.Type.LPAREN)) {
            advance();
            subs.add(parseExpr());
            while (cur().is(Token.Type.COMMA)) { advance(); subs.add(parseExpr()); }
            expect(Token.Type.RPAREN, "')' closing subscript list");
        }
        return new Expr.GlobalRef(name.text, subs, asOf);
    }

    /** {@code $NAME} (bare intrinsic variable) or {@code $NAME(args...)} (intrinsic function call). */
    private Expr parseIntrinsic() {
        Token t = expect(Token.Type.INTRINSIC, "intrinsic ($NAME)");
        String name = t.text.startsWith("$$") ? t.text.substring(2) : t.text.substring(1);
        if (t.text.startsWith("$$")) {
            throw err("$$ extrinsic functions are out of scope for the 76 baseline (design doc §1.3)");
        }
        if (cur().is(Token.Type.LPAREN)) {
            advance();
            List<Expr> args = new ArrayList<>();
            if (!cur().is(Token.Type.RPAREN)) {
                args.add(parseExpr());
                while (cur().is(Token.Type.COMMA)) { advance(); args.add(parseExpr()); }
            }
            expect(Token.Type.RPAREN, "')' closing intrinsic argument list");
            return new Expr.IntrinsicCall(name.toUpperCase(java.util.Locale.ROOT), args);
        }
        return new Expr.IntrinsicVar(name.toUpperCase(java.util.Locale.ROOT));
    }

    // -----------------------------------------------------------------------
    // Token stream helpers
    // -----------------------------------------------------------------------

    private Token cur() { return toks.get(pos); }
    private Token peek(int ahead) {
        int p = pos + ahead;
        return p < toks.size() ? toks.get(p) : toks.get(toks.size() - 1);
    }
    private void advance() { if (pos < toks.size() - 1) pos++; }

    private Token expect(Token.Type type, String what) {
        if (!cur().is(type)) throw err("expected " + what + " but found " + cur());
        Token t = cur();
        advance();
        return t;
    }

    private void expectEof() {
        if (!cur().is(Token.Type.EOF)) throw err("unexpected trailing input: " + cur());
    }

    /**
     * True when the command word we just consumed takes ZERO arguments at
     * this occurrence. Per {@link Token.Type#SEP}'s class doc, M's
     * whitespace grammar makes run-length load-bearing here: a single space
     * after a command word means "here comes the argument list" (so this
     * returns false, and the caller should go on to parse arguments); a run
     * of two-or-more spaces means "this command took zero arguments, and
     * the next command starts after (conceptually) one of those spaces."
     * EOF/EOL/COMMENT/COLON (postcondition) also end an arg list trivially
     * (COLON is consumed by {@link #maybePostcondition} before this check
     * ever runs, so seeing COLON here would only mean a colon appearing
     * where an argument was expected — treated as "no args" so the caller's
     * zero-arg path decides what to do, e.g. FOR's argumentless form).
     */
    private boolean atArgListEnd() {
        if (cur().is(Token.Type.EOF) || cur().is(Token.Type.EOL) || cur().is(Token.Type.COMMENT)) return true;
        if (cur().is(Token.Type.SEP)) return cur().text.length() >= 2;
        return false;
    }

    private void skipSep() { while (cur().is(Token.Type.SEP)) advance(); }

    /**
     * Consume exactly one SEP token beginning a command's argument list.
     * Per Tokenizer/Token doc this SEP's run length is what distinguishes
     * "here comes this command's arguments" (one space) from "here comes
     * the next command" (two+ spaces after a zero-arg command) — since we've
     * already dispatched into an arg-taking parse method, any SEP run here
     * unambiguously means "arguments start now," so the exact count beyond
     * "at least one" doesn't change parsing, only skipSep()'s job of
     * consuming it fully.
     */
    private void skipOneArgSep() {
        if (cur().is(Token.Type.SEP)) advance();
    }

    private RuntimeException err(String msg) {
        return new ParseException(msg + " at position " + cur().start);
    }

    public static final class ParseException extends RuntimeException {
        public ParseException(String msg) { super(msg); }
    }
}
