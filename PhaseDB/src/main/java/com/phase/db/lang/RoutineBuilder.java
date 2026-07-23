package com.phase.db.lang;

import java.util.*;

/**
 * Builds a {@link Stmt.Routine} from raw multi-line M source text: splits
 * into lines, strips/counts leading {@code '.'} dotted-block markers,
 * tokenizes and parses each line, and builds the tag → line-index map that
 * {@link Interpreter#resolveRef} depends on for {@code DO}/{@code GOTO}.
 *
 * <p>This is the seam described in {@link Tokenizer} class doc ("Multi-line
 * routine source is split into lines by the caller, the future
 * {@code Routine} loader, before reaching this class") and in
 * {@link Parser#parseLine} ("the routine loader owns splitting '....' from
 * the tag/command text"). Per design doc §1.2, routines are ultimately
 * stored as {@code PhaseDB} items keyed by routine name; this class only
 * handles the text→AST half; a thin caller (not yet written, flagged for
 * whoever wires up {@code DO TAG^ROUTINE} storage lookup) would fetch the
 * source text from {@code PhaseDB} and hand it to {@link #build}.
 */
public final class RoutineBuilder {

    private RoutineBuilder() {}

    public static Stmt.Routine build(String routineName, String sourceText) {
        String[] rawLines = (sourceText == null ? "" : sourceText).split(
            "\n",
            -1
        );
        List<Stmt.Line> lines = new ArrayList<>(rawLines.length);
        Map<String, Integer> tags = new LinkedHashMap<>();
        Map<String, List<String>> tagParams = new LinkedHashMap<>();
        String currentNamespace = null;

        for (int i = 0; i < rawLines.length; i++) {
            String raw = rawLines[i];
            int dotDepth = 0;
            int contentStart = 0;
            // Leading dots (and the single space that conventionally follows
            // them) mark bare-DO block nesting depth, see Stmt.Line.doBlockDepth.
            while (
                contentStart < raw.length() && raw.charAt(contentStart) == '.'
            ) {
                dotDepth++;
                contentStart++;
            }
            if (
                dotDepth > 0 &&
                contentStart < raw.length() &&
                raw.charAt(contentStart) == ' '
            ) {
                contentStart++; // conventional separator space after the dots, not part of SEP grammar proper
            }
            String content = raw.substring(contentStart);

            List<Token> toks = Tokenizer.tokenize(content);
            Stmt.Line line = Parser.parseLine(toks, dotDepth, i + 1);

            for (Stmt.Statement stmt : line.statements()) {
                if (stmt instanceof Stmt.Namespace ns) {
                    currentNamespace = ns.name();
                } else if (stmt instanceof Stmt.ConditionDecl cd) {
                    // §3.4: collected the same pass tags are, into the process-wide
                    // registry so SIGNAL can validate field names against it.
                    ConditionRegistry.GLOBAL.register(
                        cd.name(),
                        cd.fields().toArray(new String[0])
                    );
                }
            }

            if (line.tag() != null) {
                String fullTag = line.tag();
                if (currentNamespace != null) {
                    fullTag = currentNamespace + "." + fullTag;
                }
                if (tags.containsKey(fullTag)) {
                    throw new Parser.ParseException(
                        "duplicate tag '" +
                            fullTag +
                            "' at line " +
                            (i + 1) +
                            " (first defined at line " +
                            lines.get(tags.get(fullTag)).sourceLineNumber() +
                            ")"
                    );
                }
                tags.put(fullTag, i);
                tagParams.put(fullTag, line.tagParams());
            }
            lines.add(line);
        }
        resolveHandledBlocks(lines);
        resolveHandledTransactions(lines);
        resolveEvaluateBlocks(lines);
        return new Stmt.Routine(
            routineName,
            lines,
            tags,
            tagParams,
            currentNamespace
        );
    }

    // -----------------------------------------------------------------------
    // HANDLE / CATCH / END DO resolution (design doc §3.2/§3.3)
    // -----------------------------------------------------------------------

    /**
     * Second pass, after the flat {@code lines} list is fully built: finds
     * every bare {@code DO} statement (a {@code Stmt.Do} with a null
     * target, see {@code parseDo}) whose block is closed by an explicit
     * {@code END DO} rather than falling off by dot-depth, and rewrites
     * that opening line's statement list in place, replacing just the
     * {@code Stmt.Do} entry with a {@code Stmt.HandledBlock}, resolving
     * each {@code HANDLE <n> AS x} / {@code CATCH <n> AS x} header line
     * found between the {@code DO} and its {@code END DO} into a {@code
     * HandlerClauseRef} pointing at that header's line index.
     *
     * <p>Deliberately NOT gated on the bare DO being the sole statement on
     * its line: the classic {@code FOR I=1:1:N DO} (and a desugared {@code
     * FOR EACH ... DO}) always appends a trailing bare DO onto an
     * already multi-statement line, and that DO is just as entitled to
     * carry HANDLE/CATCH clauses as one that stands alone on its own line,
     * see {@link #indexOfBareDo}, used here (and by {@link
     * #findMatchingEndDo} below) to locate that DO wherever it falls in the
     * line's statement list. Every other statement already on the line
     * (the {@code FOR} header, most commonly) is left in place; only the
     * {@code Stmt.Do} entry itself is swapped for the resolved {@code
     * Stmt.HandledBlock}.
     *
     * <p>Per {@link Stmt.HandledBlock}'s class doc, this is exactly the same
     * kind of resolution {@link #build} already performs for tags (a
     * lexical marker collected into a lookup keyed by line index), nesting
     * is tracked with a simple counter rather than a real block-tree, since
     * the only thing this pass needs to know is "does this END DO close
     * THIS DO or some inner one," which a depth counter answers exactly:
     * every bare {@code Stmt.Do} increments depth, every {@code Stmt.EndDo}
     * decrements it, and a {@code HANDLE}/{@code CATCH} header at depth 1
     * relative to the DO being resolved belongs to that DO, not to some
     * more-deeply-nested one. Bare {@code DO} blocks that are NOT
     * subsequently closed by an {@code END DO} (today's ordinary dot-depth
     * blocks) are left completely untouched, this pass only ever rewrites
     * a {@code DO} line when it finds a matching {@code END DO} for it, so
     * existing routines with no {@code HANDLE}/{@code CATCH}/{@code END DO}
     * usage at all are byte-for-byte unaffected.
     */
    private static void resolveHandledBlocks(List<Stmt.Line> lines) {
        for (int i = 0; i < lines.size(); i++) {
            Stmt.Line line = lines.get(i);
            int doIdx = indexOfBareDo(line.statements());
            if (doIdx < 0) continue; // no bare DO anywhere on this line; ordinary tag-call DO is unaffected
            Stmt.Do doStmt = (Stmt.Do) line.statements().get(doIdx);

            Integer endLine = findMatchingEndDo(lines, i);
            if (endLine == null) continue; // ordinary dot-depth-delimited bare DO; leave as Stmt.Do

            List<Stmt.HandlerClauseRef> handleClauses = new ArrayList<>();
            List<Stmt.HandlerClauseRef> catchClauses = new ArrayList<>();
            int depth = 0;
            for (int j = i + 1; j < endLine; j++) {
                List<Stmt.Statement> stmts = lines.get(j).statements();
                if (indexOfBareDo(stmts) >= 0) {
                    depth++;
                    continue;
                }
                if (stmts.size() == 1 && stmts.get(0) instanceof Stmt.EndDo) {
                    depth--;
                    continue;
                }
                if (depth != 0) continue; // header belongs to a nested handled block, not this one
                if (stmts.size() != 1) continue; // HANDLE/CATCH headers are always sole-statement lines (parseHandleHeader/parseCatchHeader)
                Stmt.Statement s = stmts.get(0);
                if (s instanceof Stmt.HandleHeader h) {
                    handleClauses.add(
                        new Stmt.HandlerClauseRef(
                            h.conditionName(),
                            h.binding(),
                            j,
                            true
                        )
                    );
                } else if (s instanceof Stmt.CatchHeader c) {
                    catchClauses.add(
                        new Stmt.HandlerClauseRef(
                            c.conditionName(),
                            c.binding(),
                            j,
                            false
                        )
                    );
                }
            }

            if (handleClauses.isEmpty() && catchClauses.isEmpty()) continue; // plain DO...END DO, no handlers: leave as-is (§3.2, "an ordinary DO...END DO given an explicit closing keyword")

            Stmt.HandledBlock block = new Stmt.HandledBlock(
                endLine,
                handleClauses,
                catchClauses,
                doStmt.postcondition()
            );
            List<Stmt.Statement> newStmts = new ArrayList<>(line.statements());
            newStmts.set(doIdx, block);
            lines.set(
                i,
                new Stmt.Line(
                    line.tag(),
                    line.tagParams(),
                    newStmts,
                    line.doBlockDepth(),
                    line.sourceLineNumber()
                )
            );
        }
    }

    /**
     * Locates the bare {@code DO} (a {@code Stmt.Do} with a null target) in
     * {@code stmts}, if any, and returns its index, or {@code -1} if none
     * is present. A bare DO always consumes the rest of its line as its
     * block body (per M's line-oriented DO semantics), so it can only ever
     * be the LAST statement in a well-formed line; this scans the whole
     * list anyway rather than just checking the end, since that's a robust,
     * one-line way to also correctly return {@code -1} for lines with no
     * bare DO at all. Shared by {@link #resolveHandledBlocks} and {@link
     * #findMatchingEndDo} so both agree on exactly what counts as "this
     * line opens a bare DO block," regardless of what else shares the line
     * (e.g. a governing {@code FOR}).
     */
    private static int indexOfBareDo(List<Stmt.Statement> stmts) {
        for (int k = 0; k < stmts.size(); k++) {
            if (stmts.get(k) instanceof Stmt.Do d && d.target() == null) {
                return k;
            }
        }
        return -1;
    }

    /**
     * Scan forward from a bare-DO line, tracking nested bare-DO/END-DO
     * depth, and return the line index of the {@code END DO} that closes
     * IT specifically (depth returns to 0), or {@code null} if none is
     * found before the routine ends, meaning this DO is an ordinary
     * dot-depth-delimited block, not an explicitly-closed one.
     *
     * <p>Package-visible (not {@code private}) so {@link Interpreter#execDo}
     * can reuse this EXACT same forward scan at runtime to decide whether a
     * given bare DO is dot-depth-delimited (no matching {@code END DO}
     * anywhere ahead) or explicitly closed (one exists), the same
     * distinction this method already exists to make here, just consulted a
     * second time for a different purpose. Uses {@link #indexOfBareDo} (not
     * a sole-statement check) to spot nested bare DOs, exactly like {@link
     * #resolveHandledBlocks} now does: a bare DO sharing its line with
     * other statements (e.g. the classic {@code FOR I=1:1:N DO} or a
     * desugared {@code FOR EACH ... DO}, both of which append a trailing
     * bare DO onto an already multi-statement line) can still have a real,
     * explicit {@code END DO} ahead of it, and can itself be nested inside
     * an outer explicitly-closed block, so both methods need to see it
     * regardless of what else shares its line.
     */
    static Integer findMatchingEndDo(
        List<Stmt.Line> lines,
        int doLine
    ) {
        int depth = 1;
        for (int j = doLine + 1; j < lines.size(); j++) {
            List<Stmt.Statement> stmts = lines.get(j).statements();
            if (indexOfBareDo(stmts) >= 0) depth++;
            else if (stmts.size() == 1 && stmts.get(0) instanceof Stmt.EndDo) {
                depth--;
                if (depth == 0) return j;
            }
        }
        return null;
    }

    /**
     * Static mirror of {@code Interpreter.lineAfterTrailingDoBlock}'s dot-
     * depth walk, for {@link #resolveEvaluateBlocks} to reuse: given a line
     * that opens a bare DO (dot-depth-delimited, no explicit END DO), find
     * the first following line whose dot depth is NOT greater than that
     * line's own — i.e. one past the end of its dotted body. Deliberately
     * kept in lockstep with the Interpreter's own version rather than
     * reimplemented ad hoc: a WHEN clause's bare-DO body needs the EXACT
     * same "how far does this block extend" answer at resolve time that
     * execDo/closeFinishedBareBlocksThenAdvance will independently compute
     * at execution time, or the two could disagree about where a clause's
     * body ends.
     */
    static int lineAfterTrailingDoBlock(List<Stmt.Line> lines, int line) {
        List<Stmt.Statement> stmts = lines.get(line).statements();
        boolean opensBareDo = stmts.stream().anyMatch(
            st -> st instanceof Stmt.Do d && d.target() == null
        );
        if (opensBareDo) {
            Integer endDoLine = findMatchingEndDo(lines, line);
            if (endDoLine != null) return endDoLine + 1;
        }
        int ownDepth = lines.get(line).doBlockDepth();
        int next = line + 1;
        while (
            next < lines.size() &&
            lines.get(next).doBlockDepth() > ownDepth
        ) {
            next++;
        }
        return next;
    }

    // -----------------------------------------------------------------------
    // TRANSACTION / HANDLE / CATCH / END TRANSACTION resolution (design doc §5.2)
    // -----------------------------------------------------------------------

    /**
     * Mirrors {@link #resolveHandledBlocks} exactly, but for {@code
     * TRANSACTION}/{@code END TRANSACTION} pairs instead of bare {@code
     * DO}/{@code END DO} pairs, see {@link Stmt.HandledTransaction}'s class
     * doc. A plain {@code TRANSACTION ... END TRANSACTION} with no
     * HANDLE/CATCH clauses inside it is left completely untouched, exactly
     * like {@link #resolveHandledBlocks}'s treatment of a plain bare DO.
     */
    private static void resolveHandledTransactions(List<Stmt.Line> lines) {
        for (int i = 0; i < lines.size(); i++) {
            Stmt.Line line = lines.get(i);
            if (line.statements().size() != 1) continue;
            if (
                !(line.statements().get(0) instanceof Stmt.Transaction txStmt)
            ) continue;

            Integer endLine = findMatchingEndTransaction(lines, i);
            if (endLine == null) continue; // shouldn't normally happen (END TRANSACTION is mandatory), but tolerate an unclosed TRANSACTION rather than erroring here

            List<Stmt.HandlerClauseRef> handleClauses = new ArrayList<>();
            List<Stmt.HandlerClauseRef> catchClauses = new ArrayList<>();
            int depth = 0;
            for (int j = i + 1; j < endLine; j++) {
                List<Stmt.Statement> stmts = lines.get(j).statements();
                if (stmts.size() != 1) continue;
                Stmt.Statement s = stmts.get(0);
                if (s instanceof Stmt.Transaction) {
                    depth++;
                    continue;
                }
                if (s instanceof Stmt.EndTransaction) {
                    depth--;
                    continue;
                }
                if (depth != 0) continue; // header belongs to a nested TRANSACTION, not this one
                if (s instanceof Stmt.HandleHeader h) {
                    handleClauses.add(
                        new Stmt.HandlerClauseRef(
                            h.conditionName(),
                            h.binding(),
                            j,
                            true
                        )
                    );
                } else if (s instanceof Stmt.CatchHeader c) {
                    catchClauses.add(
                        new Stmt.HandlerClauseRef(
                            c.conditionName(),
                            c.binding(),
                            j,
                            false
                        )
                    );
                }
            }

            if (handleClauses.isEmpty() && catchClauses.isEmpty()) continue; // plain TRANSACTION...END TRANSACTION, no handlers: leave as-is

            Stmt.HandledTransaction block = new Stmt.HandledTransaction(
                endLine,
                handleClauses,
                catchClauses,
                txStmt.postcondition()
            );
            lines.set(
                i,
                new Stmt.Line(
                    line.tag(),
                    line.tagParams(),
                    List.of(block),
                    line.doBlockDepth(),
                    line.sourceLineNumber()
                )
            );
        }
    }

    /**
     * Scan forward from a {@code TRANSACTION} line, tracking nested
     * TRANSACTION/END TRANSACTION depth, and return the line index of the
     * {@code END TRANSACTION} that closes IT specifically, or {@code null}
     * if none is found before the routine ends.
     */
    private static Integer findMatchingEndTransaction(
        List<Stmt.Line> lines,
        int txLine
    ) {
        int depth = 1;
        for (int j = txLine + 1; j < lines.size(); j++) {
            List<Stmt.Statement> stmts = lines.get(j).statements();
            if (stmts.size() != 1) continue;
            Stmt.Statement s = stmts.get(0);
            if (s instanceof Stmt.Transaction) depth++;
            else if (s instanceof Stmt.EndTransaction) {
                depth--;
                if (depth == 0) return j;
            }
        }
        return null;
    }

    // -----------------------------------------------------------------------
    // EVALUATE / WHEN / END EVALUATE resolution (design doc §6)
    // -----------------------------------------------------------------------

    /**
     * Folds a flat {@code EvaluateHeader} / {@code WhenClauseLine}* /
     * {@code EndEvaluate} run into one {@link Stmt.Evaluate} node replacing
     * the header line, mirrors {@link #resolveHandledBlocks}'s shape, but
     * simpler: since a WHEN clause's body is always exactly the rest of its
     * own line (§6.4's "one Stmt.Evaluate node, holding ... a list of
     * WhenClause records"), there's no need for a line-index-reference
     * scheme here, every already-parsed {@code WhenClauseLine} between the
     * header and {@code EndEvaluate} is simply collected directly.
     *
     * <p><b>Bare-DO clause bodies are the one real exception to "a WHEN
     * body is always exactly the rest of its own line":</b> {@code WHEN
     * test DO} folds a {@link Stmt.Do} (bare, {@code target() == null})
     * into that clause's {@code body} — but {@code Stmt.Do} has NO body
     * field of its own (see its own record shape); a bare DO's body has
     * always been "whatever dot-indented lines physically follow,"
     * resolved only at EXECUTION time by {@code execDo}/
     * {@code closeFinishedBareBlocksThenAdvance} walking forward through
     * {@code routine.lines()}. An earlier version of this method erased
     * EVERY line from the header through {@code EndEvaluate} uninspected,
     * including a bare-DO clause's own trailing dotted body — leaving the
     * folded {@code Stmt.Do} with nothing left to execute into, so its
     * WHEN body silently did nothing regardless of whether the clause
     * matched. The fix: track which line ranges belong to a bare-DO
     * clause's own live body as the scan runs, and exclude exactly those
     * from the final erasure pass, using the SAME dot-depth/matching-
     * END-DO logic ({@link #lineAfterTrailingDoBlock}) that {@code
     * execDo} will independently use at execution time — the two must
     * agree on where such a block ends, or they'll disagree about which
     * lines are "still part of the body" the same way this bug already
     * demonstrated they could.
     */
    private static void resolveEvaluateBlocks(List<Stmt.Line> lines) {
        for (int i = 0; i < lines.size(); i++) {
            Stmt.Line line = lines.get(i);
            if (line.statements().size() != 1) continue;
            if (
                !(line.statements().get(0) instanceof
                    Stmt.EvaluateHeader header)
            ) continue;

            List<Stmt.WhenClause> clauses = new ArrayList<>();
            // Line indices that must NOT be erased below because they are
            // a bare-DO WHEN clause's own still-live body (see doc above).
            Set<Integer> preserved = new HashSet<>();
            int endLine = -1;
            for (int j = i + 1; j < lines.size(); j++) {
                List<Stmt.Statement> stmts = lines.get(j).statements();
                if (stmts.size() != 1) continue;
                Stmt.Statement s = stmts.get(0);
                if (s instanceof Stmt.WhenClauseLine w) {
                    // Fill in the clause's real physical line index (-1 as
                    // parsed — see WhenClause's own doc) now that this pass
                    // knows it; this is what lets execEvaluate correctly
                    // reposition pcLine before dispatching a bare-DO body.
                    Stmt.WhenClause resolvedClause = new Stmt.WhenClause(
                        w.clause().isOther(),
                        w.clause().tests(),
                        w.clause().guard(),
                        w.clause().body(),
                        j
                    );
                    clauses.add(resolvedClause);
                    boolean bodyIsBareDo =
                        resolvedClause.body() instanceof Stmt.Do d &&
                        d.target() == null;
                    if (bodyIsBareDo) {
                        int bodyEnd = lineAfterTrailingDoBlock(lines, j);
                        for (int k = j + 1; k < bodyEnd; k++) preserved.add(k);
                    }
                } else if (s instanceof Stmt.EndEvaluate) {
                    endLine = j;
                    break;
                }
            }
            if (endLine == -1) {
                throw new Parser.ParseException(
                    "EVALUATE at line " +
                        line.sourceLineNumber() +
                        " has no matching END EVALUATE"
                );
            }

            Stmt.Evaluate evaluate = new Stmt.Evaluate(
                header.subjects(),
                clauses,
                header.postcondition()
            );
            lines.set(
                i,
                new Stmt.Line(
                    line.tag(),
                    line.tagParams(),
                    List.of(evaluate),
                    line.doBlockDepth(),
                    line.sourceLineNumber()
                )
            );

            // Every WhenClauseLine/EndEvaluate marker from i+1 through
            // endLine has now been folded into the single Evaluate node
            // above, EXCEPT any line in `preserved` — a bare-DO clause's
            // own dotted body, which must stay live for execDo's normal
            // line-walking to find (see this method's class doc). Unlike
            // resolveHandledBlocks's HandleHeader/CatchHeader/EndDo markers
            // (which Interpreter deliberately jumps around via
            // HandledBlock.bodyEndLine and only ever reaches through an
            // explicit SIGNAL dispatch), nothing computes a jump target past
            // these lines, Stmt.Evaluate folds its whole clause list into
            // one node — so ordinary sequential execution WOULD walk
            // straight into a leftover WhenClauseLine/EndEvaluate
            // immediately after the resolved Evaluate line unless they're
            // neutralized here, in place, rather than left as dead markers.
            for (int j = i + 1; j <= endLine; j++) {
                if (preserved.contains(j)) continue;
                Stmt.Line markerLine = lines.get(j);
                lines.set(
                    j,
                    new Stmt.Line(
                        markerLine.tag(),
                        markerLine.tagParams(),
                        List.of(),
                        markerLine.doBlockDepth(),
                        markerLine.sourceLineNumber()
                    )
                );
            }
        }
    }
}
