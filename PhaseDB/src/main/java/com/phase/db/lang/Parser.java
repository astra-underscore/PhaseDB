package com.phase.db.lang;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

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
        SET,
        KILL,
        WRITE,
        IF,
        ELSE,
        FOR,
        DO,
        GOTO,
        QUIT,
        NEW,
        LOCK,
        UNLOCK,
        TRANSACTION,
        END,
        NAMESPACE,
        SCHEMA,
        EDGE,
        INDEX,
        CONDITION,
        SIGNAL,
        HANDLE,
        CATCH,
        RETRY,
        RETURN,
        EVALUATE,
        WHEN,
        REBUILD,
        DEFINE,
        DROP,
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
        put(Cmd.SET, "SET");
        put(Cmd.KILL, "KILL");
        put(Cmd.WRITE, "WRITE");
        put(Cmd.IF, "IF");
        put(Cmd.ELSE, "ELSE");
        put(Cmd.FOR, "FOR");
        put(Cmd.DO, "DO");
        put(Cmd.GOTO, "GOTO");
        put(Cmd.QUIT, "QUIT");
        put(Cmd.NEW, "NEW");
        put(Cmd.LOCK, "LOCK");
        put(Cmd.UNLOCK, "UNLOCK");
        put(Cmd.TRANSACTION, "TRANSACTION");
        put(Cmd.END, "END");
        put(Cmd.NAMESPACE, "NAMESPACE");
        put(Cmd.SCHEMA, "SCHEMA");
        put(Cmd.EDGE, "EDGE");
        put(Cmd.INDEX, "INDEX");
        put(Cmd.CONDITION, "CONDITION");
        put(Cmd.SIGNAL, "SIGNAL");
        put(Cmd.HANDLE, "HANDLE");
        put(Cmd.CATCH, "CATCH");
        put(Cmd.RETRY, "RETRY");
        put(Cmd.RETURN, "RETURN");
        put(Cmd.EVALUATE, "EVALUATE");
        put(Cmd.WHEN, "WHEN");
        put(Cmd.REBUILD, "REBUILD");
        put(Cmd.DEFINE, "DEFINE");
        put(Cmd.DROP, "DROP");
    }

    private static void put(Cmd c, String full) {
        COMMANDS.put(full, c);
    }

    /** Every recognized full command word (REPL tab-completion convenience). */
    public static Set<String> commandWords() {
        return Collections.unmodifiableSet(COMMANDS.keySet());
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
    public static Stmt.Line parseLine(
        List<Token> tokens,
        int dotDepth,
        int sourceLine
    ) {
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
        List<String> tagParams = List.of();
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
        if (
            cur().is(Token.Type.NAME) &&
            cur().start == 0 &&
            !COMMANDS.containsKey(cur().text.toUpperCase(java.util.Locale.ROOT))
        ) {
            tag = cur().text;
            advance();
            // Optional tag argument list "TAG(P1,P2)" (design doc §4.3):
            // formal parameter names, bound by position at the call site
            // (CALL/DO) but referred to by name inside the body — captured
            // here into Stmt.Line.tagParams, then collected by
            // RoutineBuilder.build into Routine.tagParams the same pass
            // `tags` itself is collected.
            if (cur().is(Token.Type.LPAREN)) {
                advance();
                List<String> params = new ArrayList<>();
                if (!cur().is(Token.Type.RPAREN)) {
                    params.add(
                        expect(Token.Type.NAME, "formal parameter name").text
                    );
                    while (cur().is(Token.Type.COMMA)) {
                        advance();
                        params.add(
                            expect(
                                Token.Type.NAME,
                                "formal parameter name"
                            ).text
                        );
                    }
                }
                expect(Token.Type.RPAREN, "')' closing formal parameter list");
                tagParams = params;
            }
        }
        skipSep();
        List<Stmt.Statement> statements = new ArrayList<>();
        while (
            !cur().is(Token.Type.EOF) &&
            !cur().is(Token.Type.EOL) &&
            !cur().is(Token.Type.COMMENT)
        ) {
            statements.addAll(statement());
            // Between statements: a SEP of length >= 1 separates commands once
            // the previous command's argument list has ended. skipSep() below
            // consumes it; individual statement parsers stop at the SEP that
            // ends their own argument list (see argListEnd()).
            skipSep();
        }
        return new Stmt.Line(tag, tagParams, statements, dotDepth, sourceLine);
    }

    // -----------------------------------------------------------------------
    // Statement dispatch
    // -----------------------------------------------------------------------

    private List<Stmt.Statement> statement() {
        Token word = expect(Token.Type.NAME, "command word");
        Cmd cmd = COMMANDS.get(word.text.toUpperCase(java.util.Locale.ROOT));
        if (cmd == null) {
            // MACLIB dispatch (design doc §9.3): a NAME that isn't a
            // recognized command word may still be the leading keyword of a
            // registered macro pattern, tried before falling through to
            // Stmt.Unsupported. `word` is already consumed, positioned right
            // after the pattern's first (literal, by construction) token.
            List<MacroRegistry.MacroDef> candidates =
                MacroRegistry.GLOBAL.candidatesStartingWith(word.text);
            if (!candidates.isEmpty()) {
                Expr.MacroCall call = tryMatchMacro(candidates);
                if (call != null) return List.of(new Stmt.MacroStmt(call));
            }
            return List.of(unsupported(word.text));
        }
        // Command word may be immediately followed by SEP (arg list starts)
        // or immediately by ':' (postcondition, no args before it) or by
        // end-of-line/another SEP-run (zero-arg command).
        return switch (cmd) {
            case SET -> parseSet();
            case KILL -> parseKill();
            case WRITE -> parseWrite();
            case IF -> parseIf();
            case ELSE -> parseElse();
            case FOR -> parseFor();
            case DO -> parseDo();
            case GOTO -> parseGoto();
            case QUIT -> parseQuit();
            case NEW -> parseNew();
            case LOCK -> parseLock(false);
            case UNLOCK -> parseLock(true);
            case TRANSACTION -> parseTransaction();
            case END -> parseEnd();
            case NAMESPACE -> parseNamespace();
            case SCHEMA -> parseSchema();
            case EDGE -> parseEdge();
            case INDEX -> parseIndex();
            case CONDITION -> parseConditionDecl();
            case SIGNAL -> parseSignal();
            case HANDLE -> parseHandleHeader();
            case CATCH -> parseCatchHeader();
            case RETRY -> parseRetry();
            case RETURN -> parseReturn();
            case EVALUATE -> parseEvaluateHeader();
            case WHEN -> parseWhenClause();
            case REBUILD -> parseRebuildIndex();
            case DEFINE -> parseDefineMacro();
            case DROP -> parseDropMacro();
        };
    }

    private Stmt.Unsupported unsupported(String word) {
        StringBuilder raw = new StringBuilder();
        while (!atArgListEnd()) {
            raw.append(cur().text);
            advance();
        }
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
        // Design doc §4.2: `SET target,target,... = CALL tag(args)` shares
        // its leading `target(,target)*` shape with ordinary `SET
        // target=value,target=value` — the two are only distinguishable once
        // we've read past every target and found either a lone trailing `=
        // CALL ...` (destructuring) or per-target `=value` pairs (ordinary).
        // Rather than a real unbounded-lookahead grammar, this speculatively
        // parses the destructuring shape first and rewinds `pos` on any
        // mismatch (structural OR outright parse failure) to retry as an
        // ordinary multi-assignment — safe because both branches are pure
        // reads until one is chosen and returned.
        int checkpoint = pos;
        List<Expr> callTargets = tryParseCallAssignTargets();
        if (callTargets != null) {
            Expr call = parseExpr();
            if (call instanceof Expr.Call c) {
                return List.of(
                    new Stmt.CallAssign(callTargets, c, postcondition)
                );
            }
            // Matched "target(,target)* =" but the RHS wasn't actually CALL
            // (e.g. plain `SET a,b=someExpr` never reaches here today since
            // ordinary SET has per-target '=', but kept as a safety net) —
            // rewind and fall through to the ordinary path below.
            pos = checkpoint;
        } else {
            pos = checkpoint;
        }
        List<Stmt.SetTarget> assignments = new ArrayList<>();
        assignments.add(parseSetTarget());
        while (cur().is(Token.Type.COMMA)) {
            advance();
            assignments.add(parseSetTarget());
        }
        return List.of(new Stmt.Set(assignments, postcondition));
    }

    /**
     * Speculatively parses the `target(,target)* =` prefix of a
     * destructuring {@code SET ... = CALL ...} (§4.2). Returns the parsed
     * target list with {@code pos} left right after the `=` (ready to parse
     * the {@code CALL} expression) on success; returns {@code null} with
     * {@code pos} unspecified (caller always rewinds) if this doesn't look
     * like the destructuring shape — either because a comma-separated
     * target list isn't followed by a bare `=`, or because parsing a target
     * outright fails (e.g. it's actually a `target=value` pair, which is
     * not a valid standalone primary expression once `=value` follows).
     */
    private List<Expr> tryParseCallAssignTargets() {
        try {
            List<Expr> targets = new ArrayList<>();
            targets.add(parsePrimary());
            while (cur().is(Token.Type.COMMA)) {
                advance();
                targets.add(parsePrimary());
            }
            skipOneArgSep();
            if (!cur().is(Token.Type.EQUAL)) return null;
            advance();
            skipOneArgSep();
            return targets;
        } catch (RuntimeException e) {
            return null;
        }
    }

    private Stmt.SetTarget parseSetTarget() {
        Expr target = parsePrimary(); // LocalRef/LocalIndex/GlobalRef only, but reuse primary parse
        Expr expecting = null;
        skipOneArgSep(); // skip optional whitespace between target and = or EXPECTING
        if (
            pos < toks.size() &&
            cur().is(Token.Type.NAME) &&
            cur().text.toUpperCase(java.util.Locale.ROOT).equals("EXPECTING")
        ) {
            advance();
            skipOneArgSep(); // mandatory: EXPECTING is a NAME token, so a following alphanumeric expr needs a separating SEP to tokenize distinctly
            expecting = parseExpr();
            skipOneArgSep(); // optional whitespace between the EXPECTING expr and '=' (design doc §5.2's own example has one)
        }
        expect(Token.Type.EQUAL, "'=' in SET argument");
        skipOneArgSep(); // skip optional whitespace between = and value expression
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
        if (atArgListEnd()) return List.of(
            new Stmt.Write(items, postcondition)
        );
        skipOneArgSep();
        items.add(parseWriteItem());
        while (cur().is(Token.Type.COMMA)) {
            advance();
            items.add(parseWriteItem());
        }
        return List.of(new Stmt.Write(items, postcondition));
    }

    private Stmt.WriteItem parseWriteItem() {
        if (cur().is(Token.Type.BANG)) {
            advance();
            return new Stmt.WriteNewline();
        }
        if (cur().is(Token.Type.HASH)) {
            advance();
            return new Stmt.WriteFormFeed();
        }
        if (cur().is(Token.Type.QUESTION)) {
            advance();
            return new Stmt.WriteTab(parseExpr());
        }
        // TREE is not a reserved command word — like EXPECTING in
        // parseSetTarget, it only means anything in this one contextual
        // position (immediately after WRITE/',' inside a WRITE argument
        // list), followed by mandatory whitespace before the reference it
        // governs, then a bare/subscripted local or global reference. A
        // routine that happens to have a local actually named TREE and
        // wants to WRITE it bare must still work, so this only commits to
        // the WRITE TREE reading when a NAME literally spelled "TREE" is
        // followed by a SEP and then something that parses as a valid
        // reference target — otherwise it falls through to the ordinary
        // WriteExpr path exactly like any other identifier would.
        if (
            cur().is(Token.Type.NAME) &&
            cur().text.equalsIgnoreCase("TREE") &&
            peekIsSep(1)
        ) {
            int checkpoint = pos;
            advance(); // consume TREE
            skipOneArgSep();
            Expr target = tryParseWriteTreeTarget();
            if (target != null) return new Stmt.WriteTree(target);
            pos = checkpoint; // not actually "TREE <ref>" — rewind and treat TREE as an ordinary expression
        }
        return new Stmt.WriteExpr(parseExpr());
    }

    /** True iff the token `ahead` positions from the current one is a SEP. Bounds-safe. */
    private boolean peekIsSep(int ahead) {
        int p = pos + ahead;
        return p < toks.size() && toks.get(p).is(Token.Type.SEP);
    }

    /**
     * Speculatively parses the reference target after {@code WRITE TREE}:
     * a bare/subscripted local ({@link Expr.LocalRef}/{@link
     * Expr.LocalIndex}) or a global reference ({@link Expr.GlobalRef},
     * optionally time-traveled via the {@code ^[expr]} bracket form) — the
     * same shapes {@link #parsePrimary} already produces for any other
     * variable reference. Returns {@code null} (caller rewinds) if what
     * follows isn't one of those three shapes, e.g. a numeric literal or a
     * parenthesized expression — {@code WRITE TREE} only makes sense
     * against something with a subtree to dump.
     *
     * <p>Critically, this also rejects the parse — not just the node shape
     * — unless {@code parsePrimary} left {@code pos} sitting exactly at a
     * {@link Token.Type#COMMA} or the write argument list's end. Without
     * that check, something like {@code WRITE TREE X+1} (a bare local
     * named TREE, being added to 1 — unusual but legal M) would silently
     * consume only the {@code X} primary as a "successful" TREE target and
     * strand the trailing {@code +1} for the caller's comma-loop to choke
     * on. Requiring a clean stop here is what lets this method fail closed
     * back to the ordinary {@link #parseExpr} path in every case except an
     * unambiguous {@code WRITE TREE <ref>}.
     */
    private Expr tryParseWriteTreeTarget() {
        try {
            Expr target = parsePrimary();
            if (
                !(target instanceof Expr.LocalRef ||
                    target instanceof Expr.LocalIndex ||
                    target instanceof Expr.GlobalRef)
            ) return null;
            if (!atArgListEnd() && !cur().is(Token.Type.COMMA)) return null;
            return target;
        } catch (RuntimeException e) {
            return null;
        }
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
        if (atArgListEnd()) return List.of(
            new Stmt.For(null, null, null, null, postcondition)
        );
        skipOneArgSep();
        if (
            cur().is(Token.Type.NAME) &&
            cur().text.toUpperCase(java.util.Locale.ROOT).equals("EACH")
        ) {
            advance();
            skipOneArgSep();
            Expr var = parsePrimary();
            skipOneArgSep();
            Token inTok = expect(Token.Type.NAME, "IN after FOR EACH var");
            if (
                !inTok.text.toUpperCase(java.util.Locale.ROOT).equals("IN")
            ) throw err("Expected IN after FOR EACH var");
            skipOneArgSep();
            Expr collection = parsePrimary();

            // Optional JOIN var FROM globalRef [OUTER] — design doc §12.
            // Zero or more join clauses can chain (each an independent bind
            // against the CURRENT loop variable's value, since they're
            // parsed and lowered before the loop variable's own value is
            // even known — they all resolve fresh every iteration, exactly
            // like the loop's own $ORDER call does).
            List<Stmt.Statement> joinStatements = new ArrayList<>();
            while (
                pos + 1 < toks.size() &&
                cur().is(Token.Type.SEP) &&
                toks.get(pos + 1).is(Token.Type.NAME) &&
                toks.get(pos + 1).text.equalsIgnoreCase("JOIN")
            ) {
                skipOneArgSep();
                advance(); // JOIN
                skipOneArgSep();
                Token joinNameTok = expect(Token.Type.NAME, "join variable name after JOIN");
                String joinName = joinNameTok.text;
                skipOneArgSep();
                Token fromTok = expect(Token.Type.NAME, "FROM after JOIN var");
                if (
                    !fromTok.text.equalsIgnoreCase("FROM")
                ) throw err("Expected FROM after JOIN " + joinName);
                skipOneArgSep();
                Expr joinTarget = parsePrimary();
                if (!(joinTarget instanceof Expr.GlobalRef joinRef)) {
                    throw err("JOIN " + joinName + " FROM requires a global reference, e.g. ^CUSTOMERS(key)");
                }
                boolean outer = false;
                if (
                    pos + 1 < toks.size() &&
                    cur().is(Token.Type.SEP) &&
                    toks.get(pos + 1).is(Token.Type.NAME) &&
                    toks.get(pos + 1).text.equalsIgnoreCase("OUTER")
                ) {
                    skipOneArgSep();
                    advance(); // OUTER
                    outer = true;
                }
                joinStatements.add(new Stmt.JoinBind(joinName, joinRef, outer));
                if (!outer) joinStatements.add(new Stmt.JoinGuard(joinName));
            }

            // Lower FOR EACH to:
            // SET var = ""
            // FOR
            // SET var = $ORDER(collection(var))
            // QUIT:var=""
            List<Stmt.Statement> expanded = new ArrayList<>();
            expanded.add(
                new Stmt.Set(
                    List.of(
                        new Stmt.SetTarget(var, null, new Expr.StringLit(""))
                    ),
                    postcondition
                )
            );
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
            Expr orderCall = new Expr.IntrinsicCall(
                "ORDER",
                List.of(targetItem)
            );
            expanded.add(
                new Stmt.Set(
                    List.of(new Stmt.SetTarget(var, null, orderCall)),
                    null
                )
            );
            Expr quitCond = new Expr.Binary(
                var,
                Token.Type.EQUAL,
                new Expr.StringLit("")
            );
            expanded.add(new Stmt.Quit(null, quitCond));
            expanded.addAll(joinStatements);
            return expanded;
        }

        Expr var = parsePrimary();
        expect(Token.Type.EQUAL, "'=' in FOR argument");
        Expr start = parseExprNoColon();
        Expr increment = null,
            stop = null;
        if (cur().is(Token.Type.COLON)) {
            advance();
            increment = parseExprNoColon();
            if (cur().is(Token.Type.COLON)) {
                advance();
                stop = parseExprNoColon();
            }
        }
        return List.of(
            new Stmt.For(var, start, increment, stop, postcondition)
        );
    }

    // -----------------------------------------------------------------------
    // DO / GOTO
    // -----------------------------------------------------------------------

    private List<Stmt.Statement> parseDo() {
        Expr postcondition = maybePostcondition();
        if (atArgListEnd()) return List.of(
            new Stmt.Do(null, List.of(), postcondition)
        );
        skipOneArgSep();
        Stmt.Ref target = parseRef();
        List<Expr.CallArg> args = List.of();
        if (cur().is(Token.Type.LPAREN)) {
            advance();
            List<Expr.CallArg> a = new ArrayList<>();
            if (!cur().is(Token.Type.RPAREN)) {
                a.add(parseCallArg());
                while (cur().is(Token.Type.COMMA)) {
                    advance();
                    a.add(parseCallArg());
                }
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
        String tag = null,
            routine = null;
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
            throw err(
                "expected a DO/GOTO target (tag, TAG^ROUTINE, or ^ROUTINE)"
            );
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
    // RETURN (design doc §4.2)
    // -----------------------------------------------------------------------

    private List<Stmt.Statement> parseReturn() {
        Expr postcondition = maybePostcondition();
        if (atArgListEnd()) return List.of(
            new Stmt.Return(List.of(), postcondition)
        );
        skipOneArgSep();
        List<Expr> values = new ArrayList<>();
        values.add(parseExpr());
        while (cur().is(Token.Type.COMMA)) {
            advance();
            values.add(parseExpr());
        }
        return List.of(new Stmt.Return(values, postcondition));
    }

    // -----------------------------------------------------------------------
    // NEW
    // -----------------------------------------------------------------------

    private List<Stmt.Statement> parseNew() {
        Expr postcondition = maybePostcondition();
        if (atArgListEnd()) return List.of(
            new Stmt.New(List.of(), postcondition)
        ); // bare NEW: new all locals
        skipOneArgSep();
        List<String> names = new ArrayList<>();
        names.add(expect(Token.Type.NAME, "local name in NEW argument").text);
        while (cur().is(Token.Type.COMMA)) {
            advance();
            names.add(
                expect(Token.Type.NAME, "local name in NEW argument").text
            );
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
        Stmt.LockMode mode = isUnlockAlias
            ? Stmt.LockMode.DECREMENT
            : Stmt.LockMode.EXCLUSIVE;
        if (cur().is(Token.Type.PLUS)) {
            advance();
            mode = Stmt.LockMode.INCREMENT;
        } else if (cur().is(Token.Type.MINUS)) {
            advance();
            mode = Stmt.LockMode.DECREMENT;
        }
        Expr ref = parsePrimary();
        if (!(ref instanceof Expr.GlobalRef gref)) {
            throw err(
                "LOCK target must be a global reference (e.g. ^ORDERS(id))"
            );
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

    // -----------------------------------------------------------------------
    // EVALUATE / WHEN (design doc §6)
    // -----------------------------------------------------------------------

    /** {@code EVALUATE subject [ALSO subject...]} — the opening line; see {@link Stmt.EvaluateHeader}'s doc. */
    private List<Stmt.Statement> parseEvaluateHeader() {
        Expr postcondition = maybePostcondition();
        skipOneArgSep();
        List<Expr> subjects = new ArrayList<>();
        subjects.add(parseExpr());
        skipOneArgSep();
        while (isKeyword("ALSO")) {
            advance();
            skipOneArgSep();
            subjects.add(parseExpr());
            skipOneArgSep();
        }
        return List.of(new Stmt.EvaluateHeader(subjects, postcondition));
    }

    /**
     * {@code WHEN test [ALSO test...] [WHERE guard] body} or
     * {@code WHEN OTHER body} — see {@link Stmt.WhenClauseLine}'s doc. The
     * body is the rest of this line, parsed by recursing into the ordinary
     * {@link #statement} dispatch — a command expanding to more than one
     * {@link Stmt.Statement} (e.g. {@code FOR EACH}) is wrapped in a
     * {@link Stmt.Seq} so a WHEN clause always holds exactly one body node.
     */
    private List<Stmt.Statement> parseWhenClause() {
        if (cur().is(Token.Type.COLON)) throw err(
            "WHEN does not take a postcondition"
        );
        skipOneArgSep();
        boolean isOther = false;
        List<Stmt.WhenTest> tests = new ArrayList<>();
        if (isKeyword("OTHER")) {
            advance();
            isOther = true;
            skipOneArgSep();
        } else {
            tests.add(parseWhenTest());
            skipOneArgSep();
            while (isKeyword("ALSO")) {
                advance();
                skipOneArgSep();
                tests.add(parseWhenTest());
                skipOneArgSep();
            }
        }
        Expr guard = null;
        if (isKeyword("WHERE")) {
            advance();
            skipOneArgSep();
            guard = parseExpr();
            skipOneArgSep();
        }
        List<Stmt.Statement> bodyStatements = statement();
        Stmt.Statement body =
            bodyStatements.size() == 1
                ? bodyStatements.get(0)
                : new Stmt.Seq(bodyStatements);
        return List.of(
            new Stmt.WhenClauseLine(
                // lineIndex is -1 here — the parser has no notion of its
                // position in the whole routine (see WhenClause's own doc);
                // RoutineBuilder.resolveEvaluateBlocks fills in the real
                // index once it knows it.
                new Stmt.WhenClause(isOther, tests, guard, body, -1)
            )
        );
    }

    /** One per-subject WHEN test: {@code ANY}, an optionally-negated leading comparator (e.g. {@code > 500}, {@code '=x}), or a plain value expression (equality). */
    private Stmt.WhenTest parseWhenTest() {
        if (isKeyword("ANY")) {
            advance();
            return new Stmt.WhenTest.AnyTest();
        }
        boolean negate = false;
        if (cur().is(Token.Type.SQUOTE)) {
            advance();
            negate = true;
        }
        if (
            cur().is(Token.Type.LT) ||
            cur().is(Token.Type.GT) ||
            cur().is(Token.Type.EQUAL)
        ) {
            Token.Type op = cur().type;
            advance();
            skipOneArgSep();
            return new Stmt.WhenTest.CompareTest(negate, op, parseExpr());
        }
        if (negate) throw err(
            "expected a comparison operator ('=, '<, or '>) after ' in WHEN test"
        );
        return new Stmt.WhenTest.ValueTest(parseExpr());
    }

    /** True when the current token is the bare keyword {@code kw} (case-insensitive), used for WHEN/EVALUATE's several in-line keywords (ALSO/OTHER/WHERE) which aren't reserved COMMANDS words. */
    private boolean isKeyword(String kw) {
        return cur().is(Token.Type.NAME) && cur().text.equalsIgnoreCase(kw);
    }

    private List<Stmt.Statement> parseEnd() {
        Expr postcondition = maybePostcondition();
        if (atArgListEnd()) {
            throw err(
                "END must be followed by a block type (e.g. TRANSACTION)"
            );
        }
        skipOneArgSep();
        Token type = expect(Token.Type.NAME, "block type after END");
        String typeName = type.text.toUpperCase(java.util.Locale.ROOT);
        if (typeName.equals("TRANSACTION")) {
            return List.of(new Stmt.EndTransaction(postcondition));
        }
        if (typeName.equals("DO")) {
            return List.of(new Stmt.EndDo(postcondition));
        }
        if (typeName.equals("EVALUATE")) {
            return List.of(new Stmt.EndEvaluate(postcondition));
        }
        throw err("Unsupported END block type: " + type.text);
    }

    // -----------------------------------------------------------------------
    // NAMESPACE
    // -----------------------------------------------------------------------

    private List<Stmt.Statement> parseNamespace() {
        if (cur().is(Token.Type.COLON)) throw err(
            "NAMESPACE does not take a postcondition"
        );
        skipOneArgSep();
        StringBuilder sb = new StringBuilder();
        sb.append(expect(Token.Type.NAME, "namespace prefix").text);

        while (pos < toks.size()) {
            if (toks.get(pos).text.equals(".")) {
                pos++;
                while (pos < toks.size() && toks.get(pos).is(Token.Type.SEP))
                    pos++;
                sb.append(".");
                sb.append(expect(Token.Type.NAME, "namespace part").text);
            } else {
                break;
            }
        }
        return List.of(new Stmt.Namespace(sb.toString()));
    }

    // -----------------------------------------------------------------------
    // CONDITION / SIGNAL / HANDLE / CATCH / RETRY (design doc §3)
    // -----------------------------------------------------------------------

    /**
     * Reads a bracket-delimited condition name, {@code <NAME>} or
     * {@code <MULTI-WORD-NAME>} (hyphens are legal inside, e.g.
     * {@code <DIVIDE-BY-ZERO>} — the tokenizer has no notion of this as one
     * token, so this reads NAME/MINUS runs between the angle brackets and
     * joins them). Returns {@code null} for the literal {@code <ANYTHING>}
     * spelling (§3.2's "CATCH <ANYTHING> AS e"), which every {@code
     * HandlerClauseRef}/{@code Signal} site treats as "condition name
     * unconstrained" rather than a real registrable name.
     */
    private String parseConditionName() {
        expect(Token.Type.LT, "'<' opening a condition name");
        StringBuilder sb = new StringBuilder();
        while (!cur().is(Token.Type.GT)) {
            if (cur().is(Token.Type.EOF) || cur().is(Token.Type.EOL)) {
                throw err("unterminated condition name, expected closing '>'");
            }
            if (cur().is(Token.Type.NAME)) {
                sb.append(cur().text);
                advance();
            } else if (cur().is(Token.Type.MINUS)) {
                sb.append('-');
                advance();
            } else throw err("unexpected token in condition name: " + cur());
        }
        advance(); // consume '>'
        String name = sb.toString();
        return name.equals("ANYTHING") ? null : name;
    }

    /** {@code CONDITION <n>(field1, field2, ...)} */
    private List<Stmt.Statement> parseConditionDecl() {
        if (cur().is(Token.Type.COLON)) throw err(
            "CONDITION does not take a postcondition"
        );
        skipOneArgSep();
        String name = parseConditionName();
        skipOneArgSep(); // tolerate `<NAME> (` spelling (design doc §3.2's own examples put a space here)
        expect(Token.Type.LPAREN, "'(' opening CONDITION field list");
        List<String> fields = new ArrayList<>();
        if (!cur().is(Token.Type.RPAREN)) {
            fields.add(expect(Token.Type.NAME, "condition field name").text);
            while (cur().is(Token.Type.COMMA)) {
                advance();
                skipOneArgSep(); // tolerate `, ` between fields
                fields.add(
                    expect(Token.Type.NAME, "condition field name").text
                );
            }
        }
        expect(Token.Type.RPAREN, "')' closing CONDITION field list");
        return List.of(new Stmt.ConditionDecl(name, fields));
    }

    /** {@code SIGNAL <n>(field: expr, ...)} */
    private List<Stmt.Statement> parseSignal() {
        Expr postcondition = maybePostcondition();
        skipOneArgSep();
        String name = parseConditionName();
        if (name == null) throw err(
            "SIGNAL cannot use <ANYTHING> — a signal must name a concrete condition"
        );
        skipOneArgSep(); // tolerate `<NAME> (` spelling
        expect(Token.Type.LPAREN, "'(' opening SIGNAL field list");
        List<Stmt.FieldInit> fields = new ArrayList<>();
        if (!cur().is(Token.Type.RPAREN)) {
            fields.add(parseFieldInit());
            while (cur().is(Token.Type.COMMA)) {
                advance();
                skipOneArgSep(); // tolerate `, ` between fields
                fields.add(parseFieldInit());
            }
        }
        expect(Token.Type.RPAREN, "')' closing SIGNAL field list");
        return List.of(new Stmt.Signal(name, fields, postcondition));
    }

    private Stmt.FieldInit parseFieldInit() {
        String field = expect(Token.Type.NAME, "condition field name").text;
        expect(Token.Type.COLON, "':' between condition field name and value");
        skipOneArgSep(); // tolerate `field: expr` spelling (design doc §3.2)
        Expr value = parseExpr();
        return new Stmt.FieldInit(field, value);
    }

    /**
     * {@code HANDLE <n> AS binding} — a clause header (§3.2). Parsed as an
     * ordinary statement; {@link RoutineBuilder} is what actually resolves
     * this into a {@code HandlerClauseRef} attached to the enclosing
     * {@link Stmt.HandledBlock} — see {@link Stmt.HandleHeader}'s class doc
     * for why this parses to a standalone marker statement rather than
     * something consumed inline while parsing the {@code DO}.
     */
    private List<Stmt.Statement> parseHandleHeader() {
        if (cur().is(Token.Type.COLON)) throw err(
            "HANDLE does not take a postcondition"
        );
        skipOneArgSep();
        String name = parseConditionName();
        String binding = parseAsBinding();
        return List.of(new Stmt.HandleHeader(name, binding));
    }

    /** {@code CATCH <n> AS binding} — see {@link #parseHandleHeader}. */
    private List<Stmt.Statement> parseCatchHeader() {
        if (cur().is(Token.Type.COLON)) throw err(
            "CATCH does not take a postcondition"
        );
        skipOneArgSep();
        String name = parseConditionName();
        String binding = parseAsBinding();
        return List.of(new Stmt.CatchHeader(name, binding));
    }

    private String parseAsBinding() {
        skipOneArgSep();
        Token as = expect(Token.Type.NAME, "'AS' after condition name");
        if (!as.text.toUpperCase(java.util.Locale.ROOT).equals("AS")) {
            throw err(
                "expected 'AS' after condition name, got '" + as.text + "'"
            );
        }
        skipOneArgSep();
        return expect(Token.Type.NAME, "binding name after AS").text;
    }

    /** {@code RETRY [WITH field=expr, ...]} */
    private List<Stmt.Statement> parseRetry() {
        Expr postcondition = maybePostcondition();
        if (atArgListEnd()) return List.of(
            new Stmt.Retry(List.of(), postcondition)
        );
        skipOneArgSep();
        Token with = expect(Token.Type.NAME, "'WITH' after RETRY");
        if (!with.text.toUpperCase(java.util.Locale.ROOT).equals("WITH")) {
            throw err("expected 'WITH' after RETRY, got '" + with.text + "'");
        }
        skipOneArgSep();
        List<Stmt.FieldInit> fields = new ArrayList<>();
        fields.add(parseRetryFieldAssign());
        while (cur().is(Token.Type.COMMA)) {
            advance();
            skipOneArgSep(); // tolerate `, ` between fields
            fields.add(parseRetryFieldAssign());
        }
        return List.of(new Stmt.Retry(fields, postcondition));
    }

    /** RETRY WITH uses `field=expr` (SET-style '='), not SIGNAL's `field:expr` — matches §3.2's literal syntax. */
    private Stmt.FieldInit parseRetryFieldAssign() {
        String field = expect(Token.Type.NAME, "retry field name").text;
        expect(Token.Type.EQUAL, "'=' in RETRY WITH assignment");
        skipOneArgSep(); // tolerate `field = expr` spelling (design doc §3.2's own RETRY WITH example)
        Expr value = parseExpr();
        return new Stmt.FieldInit(field, value);
    }

    // -----------------------------------------------------------------------
    // SCHEMA
    // -----------------------------------------------------------------------

    /**
     * Syntax: {@code SCHEMA name FIELD fieldName TYPE typeName [REQUIRED]}
     * <p>Each SCHEMA statement declares one field.  Multiple SCHEMA statements
     * with the same name accumulate fields into one schema at interpreter time.
     */
    private List<Stmt.Statement> parseSchema() {
        skipOneArgSep();
        String schemaName = expect(Token.Type.NAME, "schema name").text;
        skipOneArgSep();
        Token fieldKw = expect(Token.Type.NAME, "FIELD keyword");
        if (!fieldKw.text.equalsIgnoreCase("FIELD")) throw err(
            "expected FIELD after schema name, got: " + fieldKw.text
        );
        skipOneArgSep();
        String fieldName = expect(Token.Type.NAME, "field name").text;
        skipOneArgSep();
        Token typeKw = expect(Token.Type.NAME, "TYPE keyword");
        if (!typeKw.text.equalsIgnoreCase("TYPE")) throw err(
            "expected TYPE after field name, got: " + typeKw.text
        );
        skipOneArgSep();
        Token typeName = expect(
            Token.Type.NAME,
            "type name (STRING|NUMERIC|INTEGER|BOOLEAN|DATE)"
        );
        com.phase.db.model.Schema.PhaseType phaseType;
        try {
            phaseType = com.phase.db.model.Schema.PhaseType.valueOf(
                typeName.text.toUpperCase(java.util.Locale.ROOT)
            );
        } catch (IllegalArgumentException e) {
            throw err("Unknown Phase type: " + typeName.text);
        }
        boolean required = false;
        if (!atArgListEnd()) {
            skipOneArgSep();
            if (
                !atArgListEnd() &&
                cur().is(Token.Type.NAME) &&
                cur().text.equalsIgnoreCase("REQUIRED")
            ) {
                required = true;
                advance();
            }
        }
        return List.of(
            new Stmt.SchemaDecl(schemaName, fieldName, phaseType, required)
        );
    }

    // -----------------------------------------------------------------------
    // EDGE
    // -----------------------------------------------------------------------

    /**
     * Two forms:
     * <ul>
     *   <li>{@code EDGE FROM graphName src TO dst [WEIGHT w]} — create/update</li>
     *   <li>{@code EDGE DELETE graphName src dst} — remove</li>
     * </ul>
     */
    private List<Stmt.Statement> parseEdge() {
        skipOneArgSep();
        Token subCmd = expect(Token.Type.NAME, "FROM or DELETE after EDGE");
        return switch (subCmd.text.toUpperCase(java.util.Locale.ROOT)) {
            case "FROM" -> parseEdgeFrom();
            case "DELETE" -> parseEdgeDelete();
            default -> throw err(
                "expected FROM or DELETE after EDGE, got: " + subCmd.text
            );
        };
    }

    private List<Stmt.Statement> parseEdgeFrom() {
        skipOneArgSep();
        Expr graphRef = parseExpr();
        if (!(graphRef instanceof Expr.GlobalRef)) throw err(
            "expected global reference"
        );
        skipOneArgSep();
        Token toKw = expect(Token.Type.NAME, "TO keyword");
        if (!toKw.text.equalsIgnoreCase("TO")) throw err(
            "expected TO after graphRef in EDGE FROM, got: " + toKw.text
        );
        skipOneArgSep();
        Expr dst = parseExpr();
        Expr weight = null;
        if (
            pos + 1 < toks.size() &&
            cur().is(Token.Type.SEP) &&
            toks.get(pos + 1).is(Token.Type.NAME) &&
            toks.get(pos + 1).text.equalsIgnoreCase("WEIGHT")
        ) {
            skipOneArgSep();
            advance(); // WEIGHT
            skipOneArgSep();
            weight = parseExpr();
        }
        return List.of(
            new Stmt.EdgeCreate((Expr.GlobalRef) graphRef, dst, weight)
        );
    }

    private List<Stmt.Statement> parseEdgeDelete() {
        skipOneArgSep();
        Expr graphRef = parseExpr();
        if (!(graphRef instanceof Expr.GlobalRef)) throw err(
            "expected global reference"
        );
        skipOneArgSep();
        Token toKw = expect(Token.Type.NAME, "TO keyword");
        if (!toKw.text.equalsIgnoreCase("TO")) throw err(
            "expected TO after graphRef in EDGE DELETE, got: " + toKw.text
        );
        skipOneArgSep();
        Expr dst = parseExpr();
        return List.of(new Stmt.EdgeDelete((Expr.GlobalRef) graphRef, dst));
    }

    // -----------------------------------------------------------------------

    // -----------------------------------------------------------------------
    // INDEX
    // -----------------------------------------------------------------------

    /**
     * Two forms:
     * <ul>
     *   <li>{@code INDEX ON ^globalName(sub1, *, sub3, ...) AS indexName}
     *       (design doc §11.3): the wildcard subscript being indexed is
     *       marked with a bare {@code *} among an otherwise ordinary global
     *       reference, so the thing being indexed stays visible and
     *       checkable at the declaration site rather than being a bare
     *       integer position disconnected from the global's actual
     *       shape.</li>
     *   <li>{@code INDEX DELETE indexName} (§11.3): drops a previously
     *       declared index.</li>
     * </ul>
     */
    private List<Stmt.Statement> parseIndex() {
        skipOneArgSep();
        Token subCmd = expect(Token.Type.NAME, "ON or DELETE after INDEX");
        if (subCmd.text.equalsIgnoreCase("DELETE")) {
            skipOneArgSep();
            String indexName = expect(Token.Type.NAME, "index name").text;
            return List.of(new Stmt.IndexDrop(indexName));
        }
        Token onKw = subCmd;
        if (!onKw.text.equalsIgnoreCase("ON")) throw err(
            "expected ON or DELETE after INDEX, got: " + onKw.text
        );
        skipOneArgSep();
        expect(Token.Type.CARET, "'^' before global name in INDEX ON");
        String globalName = expect(Token.Type.NAME, "global name").text;
        List<Expr> subs = new ArrayList<>();
        int wildcardPosition = -1;
        if (cur().is(Token.Type.LPAREN)) {
            advance();
            if (!cur().is(Token.Type.RPAREN)) {
                while (true) {
                    if (cur().is(Token.Type.STAR)) {
                        if (wildcardPosition != -1) throw err(
                            "INDEX ON allows exactly one '*' wildcard subscript"
                        );
                        wildcardPosition = subs.size();
                        advance();
                        subs.add(new Expr.StringLit("*")); // placeholder; never evaluated (wildcard position is skipped)
                    } else {
                        subs.add(parseExpr());
                    }
                    if (cur().is(Token.Type.COMMA)) {
                        advance();
                        continue;
                    }
                    break;
                }
            }
            expect(Token.Type.RPAREN, "')' closing INDEX ON subscript list");
        }
        if (wildcardPosition == -1) throw err(
            "INDEX ON requires exactly one '*' wildcard subscript, e.g. ^ORDERS(*,\"STATUS\")"
        );
        Expr.GlobalRef sourceRef = new Expr.GlobalRef(globalName, subs, null);
        skipOneArgSep();
        Token asKw = expect(Token.Type.NAME, "AS");
        if (!asKw.text.equalsIgnoreCase("AS")) throw err(
            "expected AS after INDEX ON specification, got: " + asKw.text
        );
        skipOneArgSep();
        String indexName = expect(Token.Type.NAME, "index name").text;
        return List.of(
            new Stmt.IndexDecl(sourceRef, wildcardPosition, indexName)
        );
    }

    /** {@code REBUILD INDEX indexName} (design doc §11.5). */
    private List<Stmt.Statement> parseRebuildIndex() {
        skipOneArgSep();
        Token indexKw = expect(Token.Type.NAME, "INDEX after REBUILD");
        if (!indexKw.text.equalsIgnoreCase("INDEX")) throw err(
            "expected INDEX after REBUILD, got: " + indexKw.text
        );
        skipOneArgSep();
        String indexName = expect(Token.Type.NAME, "index name").text;
        return List.of(new Stmt.RebuildIndex(indexName));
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

    private Expr parseExpr() {
        return parseOr();
    }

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

    private static final java.util.Set<Token.Type> COMPARE_OPS =
        java.util.Set.of(
            Token.Type.EQUAL,
            Token.Type.LT,
            Token.Type.GT,
            Token.Type.LBRACKET,
            Token.Type.RBRACKET2,
            Token.Type.QUESTION
        );

    private Expr parseCompare() {
        Expr left = parseConcat();
        while (true) {
            boolean negateThis = false;
            int savedPos = pos;
            if (
                cur().is(Token.Type.SQUOTE) &&
                COMPARE_OPS.contains(peek(1).type)
            ) {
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
        Token.Type.STAR,
        Token.Type.SLASH,
        Token.Type.BACKSLASH,
        Token.Type.HASH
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
            result = new Expr.IntrinsicCall(
                "EXTRACT",
                List.of(result, start, end)
            );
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
                    while (
                        !cur().is(Token.Type.STRING) &&
                        !cur().is(Token.Type.STRING_PART) &&
                        !cur().is(Token.Type.EOF)
                    ) {
                        maskBuilder.append(cur().text);
                        // advance without skipping SEP
                        if (pos < toks.size() - 1) {
                            pos++;
                            while (
                                    pos < toks.size() - 1 &&
                                    toks.get(pos).is(Token.Type.SEP)
                                )
                                pos++;
                        }
                    }
                    maskExpr = new Expr.StringLit(maskBuilder.toString());
                }

                if (
                    !cur().is(Token.Type.STRING) &&
                    !cur().is(Token.Type.STRING_PART)
                ) {
                    throw err("Expected end of interpolation part");
                }
                Token nextString = cur();
                advance();

                // Format if we had a mask
                if (maskExpr != null) {
                    interp = new Expr.IntrinsicCall(
                        "FMT",
                        List.of(interp, maskExpr)
                    );
                }

                result = new Expr.Binary(result, Token.Type.UNDERSCORE, interp);
                if (!nextString.text.isEmpty()) {
                    result = new Expr.Binary(
                        result,
                        Token.Type.UNDERSCORE,
                        new Expr.StringLit(nextString.text)
                    );
                }
                isPart = nextString.is(Token.Type.STRING_PART);
            }
            return result;
        }

        switch (t.type) {
            case NUMBER:
                advance();
                return new Expr.NumberLit(t.text);
            case LPAREN: {
                advance();
                Expr inner = parseExpr();
                expect(
                    Token.Type.RPAREN,
                    "')' closing parenthesized expression"
                );
                return new Expr.Group(inner);
            }
            case LBRACKET: {
                // Vector literal [expr, expr, ...]
                advance(); // consume '['
                List<Expr> components = new ArrayList<>();
                if (!cur().is(Token.Type.RBRACKET)) {
                    components.add(parseExpr());
                    while (cur().is(Token.Type.COMMA)) {
                        advance();
                        components.add(parseExpr());
                    }
                }
                expect(Token.Type.RBRACKET, "']' closing vector literal");
                return new Expr.VectorLiteral(components);
            }
            case CARET:
                return parseGlobalRef();
            case INTRINSIC:
                return parseIntrinsic();
            case AMP: {
                // &NAME as a primary expression (design doc §9.3): a MACLIB
                // macro parameter reference inside a compiled macro body,
                // e.g. "IF &A > &B THEN &A ELSE &B END IF". '&' as a BINARY
                // operator (logical AND) is consumed one level up, in
                // parseOr; reaching here means '&' was found where an
                // OPERAND was expected instead.
                advance();
                Token name = expect(
                    Token.Type.NAME,
                    "parameter name after '&'"
                );
                return new Expr.LocalRef("&" + name.text);
            }
            case NAME: {
                if (
                    t.text.equalsIgnoreCase("PATH") &&
                    pos + 2 < toks.size() &&
                    toks.get(pos + 1).is(Token.Type.SEP) &&
                    toks.get(pos + 2).is(Token.Type.NAME) &&
                    toks.get(pos + 2).text.equalsIgnoreCase("FROM")
                ) {
                    advance(); // PATH
                    return parsePathQuery(false);
                }
                if (
                    t.text.equalsIgnoreCase("SHORTEST") &&
                    pos + 2 < toks.size() &&
                    toks.get(pos + 1).is(Token.Type.SEP) &&
                    toks.get(pos + 2).is(Token.Type.NAME) &&
                    toks.get(pos + 2).text.equalsIgnoreCase("FROM")
                ) {
                    advance(); // SHORTEST
                    return parsePathQuery(true);
                }
                if (
                    t.text.equalsIgnoreCase("CALL") &&
                    pos + 1 < toks.size() &&
                    toks.get(pos + 1).is(Token.Type.SEP)
                ) {
                    advance(); // CALL
                    return parseCall();
                }
                // REF(name, sub1, sub2, ...) — design doc §9.2. Recognized
                // here (rather than left to fall into parseLocalRef, which
                // would otherwise just build an ordinary LocalIndex named
                // "REF") so REF's first argument is the dynamic reference
                // NAME itself, not a subscript.
                if (
                    t.text.equalsIgnoreCase("REF") &&
                    peek(1).is(Token.Type.LPAREN)
                ) {
                    return parseRefTarget();
                }
                // CLOSURE tag[(...)] CAPTURING name=expr, ... — design doc
                // §4.5.
                if (
                    t.text.equalsIgnoreCase("CLOSURE") &&
                    pos + 1 < toks.size() &&
                    toks.get(pos + 1).is(Token.Type.SEP)
                ) {
                    advance(); // CLOSURE
                    return parseClosureLit();
                }
                // IF cond THEN expr ELSE expr END IF (design doc §9.3) —
                // an expression-position conditional, distinct from
                // statement-position IF (dispatched separately by
                // statement()'s own command table; this is only reached
                // while parsing an EXPRESSION, e.g. a SET's right-hand
                // side).
                if (
                    t.text.equalsIgnoreCase("IF") &&
                    pos + 1 < toks.size() &&
                    toks.get(pos + 1).is(Token.Type.SEP)
                ) {
                    advance(); // IF
                    return parseIfExpr();
                }
                // MACLIB dispatch (design doc §9.3), expression position:
                // tried before TRUE/FALSE and the plain local-ref fallback,
                // since a macro pattern's leading keyword could otherwise
                // shadow a local of the same name — but only if some macro
                // actually IS registered starting with this word (cheap
                // no-op lookup otherwise).
                {
                    List<MacroRegistry.MacroDef> macroCandidates =
                        MacroRegistry.GLOBAL.candidatesStartingWith(t.text);
                    if (!macroCandidates.isEmpty()) {
                        int savedPos = pos;
                        advance(); // consume the lead keyword
                        Expr.MacroCall call = tryMatchMacro(macroCandidates);
                        if (call != null) return call;
                        pos = savedPos; // not actually a macro invocation here — fall through
                    }
                }
                // TRUE/FALSE (design doc §6.2's own "EVALUATE TRUE" condition-
                // chain example): M has no boolean type, so these are pure
                // sugar for the "1"/"0" string literals every truthy/falsy
                // check in this codebase already treats as true/false — not
                // a new value kind, just two more spellings for the ones
                // already used everywhere ($TEST, comparison results, ...).
                // Only the BARE form is special-cased (no subscript list
                // following), so a local actually named TRUE/FALSE used
                // with subscripts, e.g. TRUE(1), is unaffected.
                if (
                    t.text.equalsIgnoreCase("TRUE") &&
                    !peek(1).is(Token.Type.LPAREN)
                ) {
                    advance();
                    return new Expr.StringLit("1");
                }
                if (
                    t.text.equalsIgnoreCase("FALSE") &&
                    !peek(1).is(Token.Type.LPAREN)
                ) {
                    advance();
                    return new Expr.StringLit("0");
                }
                return parseLocalRef();
            }
            default:
                throw err("unexpected token in expression: " + t);
        }
    }

    /**
     * {@code REF(name, sub1, sub2, ...)} (design doc §9.2). {@code name} is
     * itself an ordinary expression (evaluated at eval/assign time by
     * {@code Interpreter.resolveRefTarget}, not here) — at parse time this
     * only needs to capture the expression list, exactly like an ordinary
     * call's argument list.
     */
    private Expr parseRefTarget() {
        expect(Token.Type.NAME, "'REF'"); // the 'REF' token itself
        expect(Token.Type.LPAREN, "'(' after REF");
        Expr name = parseExpr();
        List<Expr> subs = new ArrayList<>();
        while (cur().is(Token.Type.COMMA)) {
            advance();
            subs.add(parseExpr());
        }
        expect(Token.Type.RPAREN, "')' closing REF(...)");
        return new Expr.RefTarget(name, subs);
    }

    /**
     * {@code CLOSURE tag[(...)] CAPTURING name=expr, name=expr, ...}
     * (design doc §4.5). Any parenthesized args right after {@code tag} are
     * skipped, not bound — they'd be the tag's own by-value/by-reference
     * call arguments, which a closure literal doesn't supply; those come
     * from the eventual {@code CALL} of the closure value itself.
     */
    private Expr parseClosureLit() {
        skipOneArgSep();
        Stmt.Ref target = parseRef();
        if (cur().is(Token.Type.LPAREN)) {
            advance();
            while (!cur().is(Token.Type.RPAREN)) advance();
            advance(); // ')'
        }
        skipOneArgSep();
        Token capturingKw = expect(Token.Type.NAME, "CAPTURING after CLOSURE");
        if (!capturingKw.text.equalsIgnoreCase("CAPTURING")) throw err(
            "expected CAPTURING after CLOSURE target, got: " + capturingKw.text
        );
        skipOneArgSep();
        List<Stmt.FieldInit> captures = new ArrayList<>();
        captures.add(parseClosureCapture());
        while (cur().is(Token.Type.COMMA)) {
            advance();
            skipOneArgSep();
            captures.add(parseClosureCapture());
        }
        return new Expr.ClosureLit(target, captures);
    }

    private Stmt.FieldInit parseClosureCapture() {
        Token name = expect(Token.Type.NAME, "captured field name");
        skipOneArgSep();
        expect(Token.Type.EQUAL, "'=' in CLOSURE ... CAPTURING clause");
        skipOneArgSep();
        Expr value = parseExpr();
        return new Stmt.FieldInit(name.text, value);
    }

    /** {@code IF cond THEN thenExpr ELSE elseExpr END IF} (design doc §9.3). */
    private Expr parseIfExpr() {
        skipOneArgSep();
        Expr cond = parseExpr();
        skipOneArgSep();
        expectKeyword("THEN", "IF expression");
        skipOneArgSep();
        Expr thenExpr = parseExpr();
        skipOneArgSep();
        expectKeyword("ELSE", "IF expression");
        skipOneArgSep();
        Expr elseExpr = parseExpr();
        skipOneArgSep();
        expectKeyword("END", "IF expression");
        skipOneArgSep();
        expectKeyword("IF", "END in IF expression");
        return new Expr.IfExpr(cond, thenExpr, elseExpr);
    }

    /** Expects the next token to be a NAME matching {@code word} (case-insensitive); throws a labeled error otherwise. */
    private void expectKeyword(String word, String context) {
        Token t = expect(Token.Type.NAME, word + " in " + context);
        if (!t.text.equalsIgnoreCase(word)) throw err(
            "expected " + word + " in " + context + ", got: " + t.text
        );
    }

    /**
     * {@code DEFINE MACRO pattern-tokens... AS "body"} (design doc §9.3).
     * The pattern runs up to (not including) a bare {@code AS} keyword;
     * {@code AS} is therefore reserved and cannot itself be a literal
     * pattern word, the same way {@code AS} is already a small reserved
     * connector word elsewhere (e.g. {@code INDEX ON ... AS name}).
     */
    private List<Stmt.Statement> parseDefineMacro() {
        skipOneArgSep();
        expectKeyword("MACRO", "DEFINE MACRO");
        skipOneArgSep();
        StringBuilder patternText = new StringBuilder();
        while (true) {
            if (cur().is(Token.Type.AMP)) {
                advance();
                Token name = expect(
                    Token.Type.NAME,
                    "parameter name after '&' in macro pattern"
                );
                if (patternText.length() > 0) patternText.append(' ');
                patternText.append('&').append(name.text);
            } else if (cur().is(Token.Type.NAME)) {
                if (cur().text.equalsIgnoreCase("AS")) {
                    advance();
                    break;
                }
                if (patternText.length() > 0) patternText.append(' ');
                patternText.append(cur().text);
                advance();
            } else {
                throw err("unexpected token in macro pattern: " + cur());
            }
            skipOneArgSep();
        }
        skipOneArgSep();
        Token bodyTok = expect(
            Token.Type.STRING,
            "macro body string literal after AS"
        );
        String rawBody = bodyTok.text;
        List<MacroRegistry.Token> patTokens = MacroRegistry.tokenizePattern(
            patternText.toString()
        );
        if (patTokens.isEmpty() || patTokens.get(0).isParam()) throw err(
            "a macro pattern must start with a literal keyword, not a &parameter"
        );
        List<String> paramNames = MacroRegistry.paramNamesOf(patTokens);
        Expr body = compileMacroBody(rawBody);
        return List.of(
            new Stmt.DefineMacro(
                patternText.toString(),
                paramNames,
                rawBody,
                body
            )
        );
    }

    /** {@code DROP MACRO "pattern text"} (design doc §9.3). */
    private List<Stmt.Statement> parseDropMacro() {
        skipOneArgSep();
        expectKeyword("MACRO", "DROP MACRO");
        skipOneArgSep();
        Expr pattern = parseExpr();
        return List.of(new Stmt.DropMacro(pattern));
    }

    /**
     * Compiles a macro body's raw text into an ordinary {@code Expr} tree,
     * per §9.3: "no separate evaluator of its own." Package-private (not
     * {@code private}) so {@code Interpreter.loadMacrosFromMaclib} can reuse
     * it to recompile bodies read back from {@code ^MACLIB} at startup,
     * rather than duplicating this one-line tokenize+parse call.
     */
    static Expr compileMacroBody(String rawBody) {
        return parseExpression(Tokenizer.tokenize(rawBody));
    }

    /**
     * Shared macro-pattern matcher, used both by statement-position dispatch
     * ({@link #statement()}) and expression-position dispatch ({@link
     * #parsePrimaryBase()}'s {@code NAME} case). Both callers have already
     * consumed the pattern's leading (literal, by construction — see
     * {@link #parseDefineMacro}'s guard) token themselves, matched via
     * {@code MacroRegistry.candidatesStartingWith}; this matches everything
     * from the SECOND pattern token onward against the current parse
     * position, restoring {@code pos} to its own entry point on total
     * failure so the caller can fall back to its own default handling.
     * Candidates are tried longest-pattern-first (per {@link
     * MacroRegistry#register}'s own ordering), so a more specific overload
     * wins over a shorter, more general one.
     */
    private Expr.MacroCall tryMatchMacro(
        List<MacroRegistry.MacroDef> candidates
    ) {
        int entryPos = pos;
        for (MacroRegistry.MacroDef def : candidates) {
            pos = entryPos;
            List<Expr> args = new ArrayList<>();
            boolean ok = true;
            List<MacroRegistry.Token> patTokens = def.patternTokens();
            for (int i = 1; i < patTokens.size(); i++) {
                MacroRegistry.Token pt = patTokens.get(i);
                skipOneArgSep();
                if (pt.isParam()) {
                    try {
                        args.add(parseExpr());
                    } catch (ParseException ex) {
                        ok = false;
                        break;
                    }
                } else {
                    if (
                        !cur().is(Token.Type.NAME) ||
                        !cur().text.equalsIgnoreCase(pt.text())
                    ) {
                        ok = false;
                        break;
                    }
                    advance();
                }
            }
            if (ok) return new Expr.MacroCall(def.patternText(), args);
        }
        pos = entryPos;
        return null;
    }

    private Expr parseLocalRef() {
        Token name = expect(Token.Type.NAME, "local variable name");
        if (cur().is(Token.Type.LPAREN)) {
            advance();
            List<Expr> subs = new ArrayList<>();
            subs.add(parseExpr());
            while (cur().is(Token.Type.COMMA)) {
                advance();
                subs.add(parseExpr());
            }
            expect(Token.Type.RPAREN, "')' closing subscript list");
            return new Expr.LocalIndex(name.text, subs);
        }
        return new Expr.LocalRef(name.text);
    }

    /**
     * {@code CALL tag(args...)} — design doc §4.2/§4.4. Each arg is either
     * an ordinary expression (by-value) or {@code &name} (by-reference,
     * §4.4), which requires {@code name} to be a bare local — aliasing a
     * global or a subscripted local isn't supported (see {@link
     * Expr.CallArg}'s doc).
     */
    private Expr parseCall() {
        skipOneArgSep(); // skips the space after CALL
        Stmt.Ref target = parseRef();
        List<Expr.CallArg> args = new ArrayList<>();
        if (cur().is(Token.Type.LPAREN)) {
            advance();
            if (!cur().is(Token.Type.RPAREN)) {
                args.add(parseCallArg());
                while (cur().is(Token.Type.COMMA)) {
                    advance();
                    args.add(parseCallArg());
                }
            }
            expect(Token.Type.RPAREN, "')' closing CALL argument list");
        }
        return new Expr.Call(target, args);
    }

    private Expr.CallArg parseCallArg() {
        if (cur().is(Token.Type.AMP)) {
            advance();
            Token name = expect(
                Token.Type.NAME,
                "local variable name after '&' in CALL argument"
            );
            return new Expr.CallArg(true, new Expr.LocalRef(name.text));
        }
        return new Expr.CallArg(false, parseExpr());
    }

    private Expr parsePathQuery(boolean shortest) {
        skipOneArgSep(); // skips the space after PATH/SHORTEST
        Token fromKw = expect(Token.Type.NAME, "FROM");
        if (!fromKw.text.equalsIgnoreCase("FROM")) throw err("expected FROM");
        skipOneArgSep();
        Expr graphRef = parseExpr();
        if (!(graphRef instanceof Expr.GlobalRef)) throw err(
            "expected global reference for graph"
        );
        skipOneArgSep();
        Token toKw = expect(Token.Type.NAME, "TO");
        if (!toKw.text.equalsIgnoreCase("TO")) throw err("expected TO");
        skipOneArgSep();
        Expr dst = parseExpr();
        boolean undirected = false;
        if (
            pos + 1 < toks.size() &&
            cur().is(Token.Type.SEP) &&
            toks.get(pos + 1).is(Token.Type.NAME) &&
            toks.get(pos + 1).text.equalsIgnoreCase("UNDIRECTED")
        ) {
            skipOneArgSep();
            advance(); // UNDIRECTED
            undirected = true;
        }
        Expr limit = null;
        if (
            pos + 1 < toks.size() &&
            cur().is(Token.Type.SEP) &&
            toks.get(pos + 1).is(Token.Type.NAME) &&
            toks.get(pos + 1).text.equalsIgnoreCase("LIMIT")
        ) {
            skipOneArgSep();
            advance(); // LIMIT
            skipOneArgSep();
            limit = parseExpr();
        }
        return new Expr.PathQuery(
            (Expr.GlobalRef) graphRef,
            dst,
            shortest,
            undirected,
            limit
        );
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
            while (cur().is(Token.Type.COMMA)) {
                advance();
                subs.add(parseExpr());
            }
            expect(Token.Type.RPAREN, "')' closing subscript list");
        }
        return new Expr.GlobalRef(name.text, subs, asOf);
    }

    /** {@code $NAME} (bare intrinsic variable) or {@code $NAME(args...)} (intrinsic function call). */
    private Expr parseIntrinsic() {
        Token t = expect(Token.Type.INTRINSIC, "intrinsic ($NAME)");
        String name = t.text.startsWith("$$")
            ? t.text.substring(2)
            : t.text.substring(1);
        if (t.text.startsWith("$$")) {
            throw err(
                "$$ extrinsic functions are out of scope for the 76 baseline (design doc §1.3)"
            );
        }
        if (cur().is(Token.Type.LPAREN)) {
            advance();
            List<Expr> args = new ArrayList<>();
            if (!cur().is(Token.Type.RPAREN)) {
                args.add(parseExpr());
                while (cur().is(Token.Type.COMMA)) {
                    advance();
                    args.add(parseExpr());
                }
            }
            expect(Token.Type.RPAREN, "')' closing intrinsic argument list");
            return new Expr.IntrinsicCall(
                name.toUpperCase(java.util.Locale.ROOT),
                args
            );
        }
        return new Expr.IntrinsicVar(name.toUpperCase(java.util.Locale.ROOT));
    }

    // -----------------------------------------------------------------------
    // Token stream helpers
    // -----------------------------------------------------------------------

    private Token cur() {
        return toks.get(pos);
    }

    private Token peek(int ahead) {
        int p = pos + ahead;
        return p < toks.size() ? toks.get(p) : toks.get(toks.size() - 1);
    }

    private void advance() {
        if (pos < toks.size() - 1) pos++;
    }

    private Token expect(Token.Type type, String what) {
        if (!cur().is(type)) throw err(
            "expected " + what + " but found " + cur()
        );
        Token t = cur();
        advance();
        return t;
    }

    private void expectEof() {
        if (!cur().is(Token.Type.EOF)) throw err(
            "unexpected trailing input: " + cur()
        );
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
        if (
            cur().is(Token.Type.EOF) ||
            cur().is(Token.Type.EOL) ||
            cur().is(Token.Type.COMMENT)
        ) return true;
        if (cur().is(Token.Type.SEP)) return cur().text.length() >= 2;
        return false;
    }

    private void skipSep() {
        while (cur().is(Token.Type.SEP)) advance();
    }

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

        public ParseException(String msg) {
            super(msg);
        }
    }
}
