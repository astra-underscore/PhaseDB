package com.phase.db.lang;

import com.phase.db.PhaseDB;
import com.phase.db.model.ChildInfo;
import com.phase.db.model.Subscript;
import com.phase.db.model.SubscriptPath;
import java.io.IOException;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.*;

/**
 * Tree-walking interpreter over the flat {@link Stmt.Routine}/{@link
 * Stmt.Line} AST (see {@link Stmt} class doc for why routines are flat
 * rather than nested blocks).
 *
 * <h2>Execution model: a PC over a flat line array</h2>
 * Per the flat-routine design, "execution" is a {@code (lineIndex,
 * statementIndex)} cursor that walks {@code routine.lines()} in order,
 * jumping directly to a resolved line index for {@code GOTO}/{@code DO
 * TAG}. {@code IF}/{@code FOR}/{@code ELSE} govern "rest of the current
 * line" by manipulating {@code statementIndex} (skip to end-of-line) rather
 * than by recursing into a nested body — there is no nested body to recurse
 * into. This is what makes the interpreter a reasonably direct stand-in for
 * a future bytecode VM's fetch-execute loop: the state it threads through
 * ({@code pc}, a value stack for expression eval, a call stack for
 * {@code DO}) is already shaped like a VM's, just walked by re-interpreting
 * AST nodes each time instead of pre-compiled opcodes.
 *
 * <h2>Call stack</h2>
 * Each {@link Frame} records where to resume after a {@code QUIT}
 * (returning-line index) and whether this frame expects a {@code QUIT
 * value} (tag-call form) or not (bare {@code DO} block). {@code NEW}'s
 * stack-scoping is delegated to {@link Environment}, which tracks its own
 * parallel frame stack pushed/popped in lockstep with this one (see
 * {@link Environment} class doc) — kept as two coordinated stacks rather
 * than merging them, since call-frame bookkeeping (return PC) and
 * variable-scope bookkeeping (NEW restores) are genuinely different
 * concerns that happen to share a lifetime, not the same concern.
 *
 * <h2>Single-routine scope, for now</h2>
 * This interpreter runs one already-parsed {@link Stmt.Routine} at a time.
 * Cross-routine {@code DO TAG^OTHERROUTINE} / {@code GOTO TAG^OTHERROUTINE}
 * needs a routine loader (design doc §1.2 — routines stored as
 * {@code PhaseDB} items, tag-addressed) that this class doesn't yet own; a
 * {@link RoutineLoader} seam is provided (nullable) precisely so that
 * capability can be plugged in without reworking this class later — with it
 * unset, any {@code ^ROUTINE}-qualified reference throws a clear
 * not-yet-wired error rather than silently misbehaving.
 */
public final class Interpreter {

    /** Seam for resolving `TAG^ROUTINE` references to another parsed Routine. Unset in the minimal wiring. */
    public interface RoutineLoader {
        Stmt.Routine load(String routineName);
    }

    /**
     * What kind of retry-capable block (if any) a {@link Frame} belongs to
     * (design doc §3/§5). {@code HANDLED_TRANSACTION} vs {@code HANDLED_DO}
     * matters because closing one commits a {@code PhaseDB.Transaction} and
     * closing the other doesn't — see {@link #execEndDo} / {@link
     * #execEndTransaction}, which each only act on their own kind and defer
     * to the plain fallback otherwise.
     */
    private enum BlockKind {
        NONE,
        HANDLED_DO,
        HANDLED_TRANSACTION,
    }

    private static final class Frame {

        final int returnLine; // line index to resume at after QUIT
        final int returnStmt; // statement index within that line to resume at
        final boolean expectsValue; // true for tag-call DO(...)/future extrinsic-style entry
        final BlockKind blockKind; // NONE unless pushed by execHandledBlock/execHandledTransaction — lets execRetry validate legality without consulting handlerStack (see execRetry's doc: dispatchToClause already discharges/pops the owning HandlerFrame before a HANDLE body runs, so handlerStack alone can't answer "am I inside a retry-legal block")
        /**
         * True only for the Frame pushed by an ordinary bare {@code DO}
         * (target == null) that is NOT one of {@code Stmt.HandledBlock}'s
         * explicit {@code END DO} forms — i.e. the classic dot-depth
         * implicit block (Stmt.Line.doBlockDepth). Unlike the other Frame
         * flavors, nothing in the source ever explicitly marks where this
         * kind of block ends, so {@link #closeFinishedBareBlocks} has to
         * infer it structurally, purely from indentation dropping back
         * down — see that method's doc.
         */
        final boolean bareBlock;

        Frame(int returnLine, int returnStmt, boolean expectsValue) {
            this(returnLine, returnStmt, expectsValue, BlockKind.NONE, false);
        }

        Frame(
            int returnLine,
            int returnStmt,
            boolean expectsValue,
            BlockKind blockKind
        ) {
            this(returnLine, returnStmt, expectsValue, blockKind, false);
        }

        Frame(
            int returnLine,
            int returnStmt,
            boolean expectsValue,
            boolean bareBlock
        ) {
            this(returnLine, returnStmt, expectsValue, BlockKind.NONE, bareBlock);
        }

        private Frame(
            int returnLine,
            int returnStmt,
            boolean expectsValue,
            BlockKind blockKind,
            boolean bareBlock
        ) {
            this.returnLine = returnLine;
            this.returnStmt = returnStmt;
            this.expectsValue = expectsValue;
            this.blockKind = blockKind;
            this.bareBlock = bareBlock;
        }
    }

    /** Thrown internally to unwind to the enclosing FOR/frame boundary on QUIT; never escapes {@link #run}. */
    private static final class QuitSignal extends RuntimeException {

        final String value; // null for a valueless QUIT

        QuitSignal(String value) {
            super(null, null, false, false);
            this.value = value;
        }
    }

    /** Marks the interpreter halted (natural fall-off-end-of-routine, or explicit top-level QUIT). */
    private static final class HaltSignal extends RuntimeException {

        HaltSignal() {
            super(null, null, false, false);
        }
    }

    /**
     * One active {@code DO ... HANDLE/CATCH ... END DO} block (design doc
     * §3.3). Mirrors {@link ForState}'s shape deliberately: "retry the
     * block" is mechanically the same jump-back {@code stepForOrFallThrough}
     * already performs for {@code FOR}, just against a fixed start point
     * instead of an incrementing control variable. Pushed by {@link
     * #execHandledBlock} on entry, consulted by {@link #signal} when
     * walking outward for a matching clause, and popped either by {@link
     * #execEndDo} (normal fall-through completion) or by whichever handler
     * body it is that actually handles a signal (both {@code HANDLE}'s
     * retry path and {@code CATCH}'s unwind path resolve through the same
     * frame, since both mean "this block's handling responsibility is now
     * discharged").
     */
    private static final class HandlerFrame {

        final int blockStartLine; // first statement's line, i.e. the line right after the DO
        final int endDoLine; // Stmt.HandledBlock.bodyEndLine
        final List<Stmt.HandlerClauseRef> handleClauses;
        final List<Stmt.HandlerClauseRef> catchClauses;
        final int envFrameDepth; // callStack depth this block's DO pushed, for popping stray frames on retry (§3.3)

        HandlerFrame(
            int blockStartLine,
            int endDoLine,
            List<Stmt.HandlerClauseRef> handleClauses,
            List<Stmt.HandlerClauseRef> catchClauses,
            int envFrameDepth
        ) {
            this.blockStartLine = blockStartLine;
            this.endDoLine = endDoLine;
            this.handleClauses = handleClauses;
            this.catchClauses = catchClauses;
            this.envFrameDepth = envFrameDepth;
        }

        Stmt.HandlerClauseRef findClause(
            String conditionName,
            List<Stmt.HandlerClauseRef> clauses
        ) {
            // An exact-name match wins over an <ANYTHING> (conditionName == null) clause in the
            // same list, so a routine can have both a specific and a catch-all clause on one block
            // without the catch-all always winning by declaration order.
            Stmt.HandlerClauseRef anything = null;
            for (Stmt.HandlerClauseRef c : clauses) {
                if (c.conditionName() == null) {
                    anything = c;
                    continue;
                }
                if (c.conditionName().equals(conditionName)) return c;
            }
            return anything;
        }
    }

    private final PhaseDB db;
    private final Environment env = new Environment();
    private final Deque<Frame> callStack = new ArrayDeque<>();
    private final Deque<PhaseDB.Transaction> txStack = new ArrayDeque<>();
    /** Active DO...HANDLE/CATCH...END DO blocks (design doc §3.3), innermost first. */
    private final Deque<HandlerFrame> handlerStack = new ArrayDeque<>();
    /**
     * Set by {@link #execRetry} just before it jumps back to a {@link
     * Stmt.HandledBlock}'s own line, and consumed (and cleared) by the very
     * next {@link #execHandledBlock} call — the one re-dispatch triggers.
     * Carries §3.2's {@code RETRY WITH field=expr} values across that
     * re-dispatch, since the {@link HandlerFrame} that held
     * {@code retryContext} during the handler body's execution was already
     * popped by {@link #dispatchToClause} before {@code execRetry} even
     * ran, and a fresh one is what {@code execHandledBlock} is about to
     * push. {@code null} when no retry is in flight — the ordinary,
     * overwhelmingly common case of a block executing for the first time.
     */
    private Map<String, String> pendingRetryContext;
    /**
     * Set by {@link #doReturn} (both the plain-QUIT and {@link #execReturn}
     * paths) on every frame-popping return, and read (once, immediately)
     * by {@link #invokeCall} right after its own bounded {@link #loop(int)}
     * call returns — design doc §4.2's multi-value {@code RETURN}/{@code
     * CALL} mechanism. Harmless for an ordinary QUIT/RETURN that nothing
     * ever reads back: it is simply overwritten by whichever return
     * happens next.
     */
    private List<String> pendingReturnValues;
    private final StringBuilder output; // WRITE sink; see Interpreter(PhaseDB, StringBuilder)

    private Stmt.Routine routine;
    private int pcLine;
    private int pcStmt;
    private String lastTest = MValue.FALSE; // $TEST

    /**
     * FOR-loop control record, pushed when a FOR statement is first
     * encountered and consulted by QUIT/end-of-line-reached logic to decide
     * "loop back" vs "fall through." Kept as a small side-stack rather than
     * folded into {@link Frame} because a FOR's scope is the rest of the
     * *line*, not the call frame — a DO inside a FOR body pushes a Frame
     * without disturbing the FOR stack, matching real M scoping exactly.
     */
    private final Deque<ForState> forStack = new ArrayDeque<>();

    private static final class ForState {

        final int line, stmtAfterFor; // where the loop body begins (statement right after the FOR)
        final String var; // control variable name, or null for argumentless FOR
        final java.math.BigDecimal increment, stop; // null if not specified

        ForState(
            int line,
            int stmtAfterFor,
            String var,
            java.math.BigDecimal increment,
            java.math.BigDecimal stop
        ) {
            this.line = line;
            this.stmtAfterFor = stmtAfterFor;
            this.var = var;
            this.increment = increment;
            this.stop = stop;
        }
    }

    public RoutineLoader routineLoader; // settable seam; null means cross-routine refs are unsupported for now

    public Interpreter(PhaseDB db) {
        this(db, new StringBuilder());
    }

    /** @param output WRITE output accumulates here (tests/embedding can inspect it; a REPL would flush it instead). */
    public Interpreter(PhaseDB db, StringBuilder output) {
        this.db = db;
        this.output = output;
        loadIndexesFromMetadata();
        loadMacrosFromMaclib();
    }

    public String output() {
        return output.toString();
    }

    public Environment environment() {
        return env;
    }

    // -----------------------------------------------------------------------
    // Entry point
    // -----------------------------------------------------------------------

    /** Run an entire routine from its first line. */
    public void run(Stmt.Routine routine) {
        run(routine, 0, 0);
    }

    /** Run starting at a given tag (design doc §1.2's `DO TAG^ROUTINE` entry point, exposed for direct use too). */
    public void runFromTag(Stmt.Routine routine, String tag) {
        Integer idx = routine.tags().get(tag);
        if (idx == null) throw new MRuntimeException(
            "<UNDEFINED LABEL> " + tag
        );
        run(routine, idx, 0);
    }

    /**
     * Run starting at an arbitrary line index, statement 0. Exposed
     * primarily for a REPL/direct-mode caller that accumulates one
     * continuously-growing {@code Stmt.Routine} across a session (so tags
     * defined on an earlier line stay {@code DO}/{@code GOTO}-callable from
     * later lines) and needs to execute only the newly-appended tail on
     * each new line, rather than re-running the whole routine — and
     * therefore re-running every earlier line's side effects — from the top
     * each time.
     */
    public void runFromLine(Stmt.Routine routine, int startLine) {
        run(routine, startLine, 0);
    }

    private void run(Stmt.Routine routine, int startLine, int startStmt) {
        this.routine = routine;
        this.pcLine = startLine;
        this.pcStmt = startStmt;
        // Every run() is a fresh top-level execution: forStack/callStack must
        // not carry state across separate run() invocations on the same
        // Interpreter (e.g. a REPL reusing one Interpreter so locals persist
        // across lines — env is deliberately NOT touched here, only the
        // control-flow stacks). Without this, any path that leaves a FOR or
        // DO frame un-popped (an uncaught MRuntimeException mid-loop, for
        // instance) leaks a stale entry into the NEXT, otherwise-unrelated
        // run() call — see execQuit's loop-break fix for the specific case
        // that used to trigger this via the common
        // `FOR  SET I=$ORDER(...) QUIT:I=""  ...` idiom.
        forStack.clear();
        callStack.clear();
        txStack.clear();
        handlerStack.clear();
        pendingRetryContext = null;
        try {
            loop();
        } catch (HaltSignal halt) {
            // normal termination
        } catch (Condition c) {
            // §3.5: escaped every enclosing HANDLE/CATCH — promote to the
            // ordinary unwind-and-halt fallback, exactly as an uncaught
            // MRuntimeException would terminate the routine today.
            throw c.toRuntimeException();
        }
    }

    // -----------------------------------------------------------------------
    // Fetch-execute loop
    // -----------------------------------------------------------------------

    private void loop() {
        loop(0);
    }

    /**
     * @param minCallStackDepth 0 for the ordinary top-level run: {@code
     *     callStack.size()} is never negative, so the early-exit check
     *     below never fires and this behaves exactly as the unparameterized
     *     {@link #loop()} always has. {@link #invokeCall} (design doc
     *     §4.2) passes {@code callStack.size()} as captured right after
     *     pushing its own call frame, so this returns control to {@code
     *     invokeCall} the moment that specific frame is popped — by a
     *     QUIT/RETURN inside the callee, or by the callee falling off the
     *     end of the routine with no explicit return at all — rather than
     *     running the WHOLE remaining routine to completion.
     */
    private void loop(int minCallStackDepth) {
        while (true) {
            if (callStack.size() < minCallStackDepth) return; // invokeCall's own frame already popped; hand control back to it
            if (pcLine >= routine.lines().size()) {
                // Fell off the end of the routine. If we're inside a DO frame,
                if (callStack.isEmpty()) break;
                Frame f = callStack.pop();
                env.popFrame();
                pcLine = f.returnLine;
                pcStmt = f.returnStmt;
                continue;
            }
            if (Thread.currentThread().isInterrupted()) {
                throw new HaltSignal();
            }
            Stmt.Line line = routine.lines().get(pcLine);
            List<Stmt.Statement> stmts = line.statements();
            if (pcStmt >= stmts.size()) {
                advanceToNextLine();
                continue;
            }
            Stmt.Statement stmt = stmts.get(pcStmt);
            boolean fellThroughToNextStatement;
            try {
                fellThroughToNextStatement = execute(stmt, line);
            } catch (HandlerJump jump) {
                // dispatchToClause already repositioned pcLine/pcStmt to the
                // matched clause's body (or execRetry already repositioned
                // them to the retried block's DO line) before throwing this;
                // this catch exists purely to unwind whatever Java call
                // frames execute()/eval() had built up beneath the point the
                // signal originated from, mirroring how QuitSignal unwinds
                // eval()'s own recursive descent today.
                //
                // Nested-call subtlety (§4.2): if the matched clause belongs
                // to a block OUTSIDE this loop(minCallStackDepth) invocation's
                // own scope — dispatchToClause already popped callStack below
                // our minimum — this HandlerJump must keep propagating up
                // through Java's own call stack to whichever OUTER loop()
                // invocation (the top-level one, or an enclosing invokeCall)
                // actually owns that shallower depth, exactly the same way
                // an uncaught exception would keep unwinding past a nested
                // call. Continuing here instead would silently strand that
                // outer repositioning inside this inner loop.
                if (callStack.size() < minCallStackDepth) throw jump;
                continue;
            }
            if (fellThroughToNextStatement) pcStmt++;
            // else: execute() already repositioned pc* itself (GOTO/DO/QUIT/loop-back)
        }
    }

    private void advanceToNextLine() {
        // Reaching end-of-line while inside a FOR's governed scope means
        // "loop back" if the current line is still within that FOR's line
        // (76-baseline FOR governs only the rest of the SAME line it's on,
        // so in practice this fires when the FOR and its body statements
        // share one line — the common case — and simply falls through
        // otherwise, matching real M).
        if (!forStack.isEmpty() && forStack.peek().line == pcLine) {
            if (stepForOrFallThrough(forStack.peek())) return; // looped back, pc already repositioned
            forStack.pop();
        }
        closeFinishedBareBlocksThenAdvance();
    }

    /**
     * Falls through from the just-finished {@code pcLine} to whatever comes
     * next — but first closes any bare (dot-depth-delimited, no explicit
     * {@code END DO}) implicit {@code DO} block(s) whose body has just run
     * out, exactly the role {@link #execEndDo} plays for the explicit-
     * {@code END DO} style.
     *
     * <p>Per {@code RoutineBuilder}'s own rule, such a block's body is
     * "every following line whose dot depth is greater than the DO line's
     * own depth"; nothing in the source ever marks its end explicitly (see
     * {@code Frame.bareBlock}'s doc), so this has to notice the SAME way
     * {@code RoutineBuilder} would: once the line right after the one we're
     * leaving has a dot depth no greater than the bare DO's own line, the
     * block is over and control must return to right after that original
     * {@code DO} statement — otherwise it would simply fall through to
     * whatever line happens to follow, silently abandoning the Frame execDo
     * pushed. That matters beyond tidiness: an enclosing {@code FOR}
     * governing the {@code DO}'s own line (the {@code FOR EACH ... DO}
     * idiom, Part IV §4) can only ever loop back once execution genuinely
     * returns to that line — see {@code advanceToNextLine}'s FOR check
     * above, which matches purely on {@code pcLine}. Without this method,
     * that governing line is never revisited at all: execution instead
     * free-falls past the end of the loop's line into whatever comes next
     * in the routine while the loop's own control variable is silently
     * abandoned mid-iteration (see the {@code <UNDEFINED VARIABLE>} symptom
     * this was written to fix).
     */
    private void closeFinishedBareBlocksThenAdvance() {
        // The line we'd fall through to if no bare block needed closing at
        // all — computed ONCE, up front, from the line we're actually
        // leaving. Using lineAfterTrailingDoBlock (not a plain pcLine + 1)
        // matters for NESTED dotted blocks: if the line we're leaving is
        // itself a bare-DO opener with its own now-finished trailing dotted body
        // (e.g. a "FOR EACH J ... DO" line one level inside an outer "FOR
        // EACH I ... DO"), pcLine + 1 would step INTO that inner body rather
        // than past it, and the outer-frame check just below would then
        // (wrongly) compare the outer DO's depth against a line that isn't
        // actually its true successor. This is also why the DO's own "home"
        // line can't be used either: the home line's immediate successor is
        // the dotted body itself, already fully executed, so re-deriving
        // "next line" from there would walk straight back into it.
        int fallThroughLine = lineAfterTrailingDoBlock(pcLine);
        while (!callStack.isEmpty() && callStack.peek().bareBlock) {
            Frame top = callStack.peek();
            int ownDepth = routine.lines().get(top.returnLine).doBlockDepth();
            int nextDepth = fallThroughLine < routine.lines().size()
                ? routine.lines().get(fallThroughLine).doBlockDepth()
                : -1; // no next line at all: the routine (and therefore every open block) ends here
            if (nextDepth > ownDepth) break; // fallThroughLine is still part of this block's body

            callStack.pop();
            env.popFrame();

            if (forStack.isEmpty() || forStack.peek().line != top.returnLine) {
                // Nothing governs the DO's own line; this Frame was only ever
                // needed to give a FOR that place to detect "my line again" —
                // with none present, it had nothing left to do. fallThroughLine
                // is unaffected; keep checking whether an OUTER bare block
                // (nested dotted blocks) also just ended at this same point.
                continue;
            }
            pcLine = top.returnLine;
            pcStmt = top.returnStmt;
            if (stepForOrFallThrough(forStack.peek())) return; // looped back into another iteration, pc already repositioned
            forStack.pop(); // the loop is genuinely done now
            // Skip past the ENTIRE block this DO owned, dotted or explicit
            // (mirrors execQuit's own loop-break path, which needs the
            // identical skip for the same reason — see
            // lineAfterTrailingDoBlock's doc). top.bareBlock is true here (the
            // while loop's own condition guarantees it), so this specific
            // call will always fall into the dot-depth branch — an explicit-
            // style DO never gets a bareBlock=true Frame in the first place
            // (see execDo) — but going through the combined helper anyway
            // keeps this one call site correct even if that invariant ever
            // changes.
            fallThroughLine = lineAfterTrailingDoBlock(top.returnLine);
        }
        pcLine = fallThroughLine;
        pcStmt = 0;
    }

    /**
     * The first line index after whatever block {@code line}'s own trailing
     * bare {@code DO} (if any) owns — {@code routine.lines().size()} if that
     * block's body runs to the end of the routine. Used wherever control
     * needs to skip PAST a line that may open such a block without actually
     * (re-)executing it: {@link #closeFinishedBareBlocksThenAdvance} uses it
     * once a FOR governing that line has genuinely finished looping, and a
     * valueless loop-breaking {@code QUIT} (see {@code execQuit}, which
     * delegates to that same method) needs the identical skip for the same
     * reason — otherwise breaking out of a FOR whose body is a bare DO block
     * would fall straight into that block's first body line and re-run it
     * once more with a stale/exhausted control variable.
     *
     * <p>Bare DO blocks close two different ways (see {@code execDo}'s own
     * doc), and this has to know about both:
     * <ul>
     *   <li>An explicit {@code END DO} ahead (Part III §1's "DO...END DO",
     *       with or without HANDLE/CATCH): skip straight past it, to the
     *       line right after that {@code END DO}. This is the case a plain
     *       {@code pcLine+1}-based skip cannot see at all — by the time a
     *       FOR governing this line has exhausted, the literal {@code END
     *       DO} statement has already run (once per iteration, via {@code
     *       execEndDo}'s ordinary fallback pop), so there is no Frame left
     *       on the call stack to consult; the routine's fixed structure
     *       (via {@code RoutineBuilder.findMatchingEndDo}, or directly via
     *       {@code Stmt.HandledBlock.bodyEndLine} once HANDLE/CATCH usage
     *       has rewritten the line's {@code Stmt.Do} into a {@code
     *       Stmt.HandledBlock} — see {@code RoutineBuilder.resolveHandledBlocks})
     *       is the only remaining source of truth for where that block
     *       actually ends.</li>
     *   <li>No explicit {@code END DO}: the classic dot-depth convention —
     *       skip forward past every following line whose dot depth is
     *       greater than {@code line}'s own, i.e. RoutineBuilder's own rule
     *       for what a dotted block's body consists of.</li>
     * </ul>
     */
    private int lineAfterTrailingDoBlock(int line) {
        List<Stmt.Statement> stmts = routine.lines().get(line).statements();
        for (Stmt.Statement st : stmts) {
            // Already resolved by RoutineBuilder (this line's bare DO had
            // HANDLE/CATCH clauses): bodyEndLine is exactly the matching
            // END DO's line index, no re-scan needed.
            if (st instanceof Stmt.HandledBlock hb) return hb.bodyEndLine() + 1;
        }
        boolean opensBareDo = stmts.stream().anyMatch(
            st -> st instanceof Stmt.Do d && d.target() == null
        );
        if (opensBareDo) {
            Integer endDoLine = RoutineBuilder.findMatchingEndDo(
                routine.lines(),
                line
            );
            if (endDoLine != null) return endDoLine + 1;
        }
        int ownDepth = routine.lines().get(line).doBlockDepth();
        int next = line + 1;
        while (
            next < routine.lines().size() &&
            routine.lines().get(next).doBlockDepth() > ownDepth
        ) {
            next++;
        }
        return next;
    }

    // -----------------------------------------------------------------------
    // Statement execution. Returns true if the PC should simply advance to
    // the next statement in sequence; false if this statement already
    // repositioned pcLine/pcStmt itself (GOTO, DO-call, QUIT, loop control).
    // -----------------------------------------------------------------------

    private boolean execute(Stmt.Statement stmt, Stmt.Line line) {
        if (stmt instanceof Stmt.Set s) return execSet(s);
        if (stmt instanceof Stmt.Kill s) return execKill(s);
        if (stmt instanceof Stmt.Write s) return execWrite(s);
        if (stmt instanceof Stmt.If s) return execIf(s, line);
        if (stmt instanceof Stmt.Else s) return execElse(s, line);
        if (stmt instanceof Stmt.For s) return execFor(s, line);
        if (stmt instanceof Stmt.Do s) return execDo(s);
        if (stmt instanceof Stmt.Goto s) return execGoto(s);
        if (stmt instanceof Stmt.Quit s) return execQuit(s);
        if (stmt instanceof Stmt.Return s) return execReturn(s);
        if (stmt instanceof Stmt.CallAssign s) return execCallAssign(s);
        if (stmt instanceof Stmt.Seq s) return execSeq(s, line);
        if (stmt instanceof Stmt.Evaluate s) return execEvaluate(s, line);
        if (stmt instanceof Stmt.New s) return execNew(s);
        if (stmt instanceof Stmt.Lock s) return execLock(s);
        if (stmt instanceof Stmt.Transaction s) return execTransaction(s);
        if (stmt instanceof Stmt.EndTransaction s) return execEndTransaction(s);
        if (
            stmt instanceof Stmt.HandledTransaction s
        ) return execHandledTransaction(s);
        if (stmt instanceof Stmt.Namespace) return true; // compile-time directive, no-op at runtime
        if (stmt instanceof Stmt.EdgeCreate s) return execEdgeCreate(s);
        if (stmt instanceof Stmt.EdgeDelete s) return execEdgeDelete(s);
        if (stmt instanceof Stmt.IndexDecl s) return execIndexDecl(s);
        if (stmt instanceof Stmt.IndexDrop s) return execIndexDrop(s);
        if (stmt instanceof Stmt.RebuildIndex s) return execRebuildIndex(s);
        if (stmt instanceof Stmt.DefineMacro s) return execDefineMacro(s);
        if (stmt instanceof Stmt.DropMacro s) return execDropMacro(s);
        if (stmt instanceof Stmt.MacroStmt s) return execMacroStmt(s);
        if (stmt instanceof Stmt.JoinBind s) return execJoinBind(s);
        if (stmt instanceof Stmt.JoinGuard s) return execJoinGuard(s);
        if (stmt instanceof Stmt.ConditionDecl) return true; // compile-time directive (registered by RoutineBuilder), no-op at runtime
        if (stmt instanceof Stmt.Signal s) return execSignal(s);
        if (stmt instanceof Stmt.HandledBlock s) return execHandledBlock(s);
        if (stmt instanceof Stmt.EndDo s) return execEndDo(s);
        if (stmt instanceof Stmt.Retry s) return execRetry(s);
        if (
            stmt instanceof Stmt.HandleHeader ||
            stmt instanceof Stmt.CatchHeader
        ) {
            // Reached by ordinary fall-through, not via a signal match — see
            // Stmt.HandleHeader's class doc: this means control fell off the
            // end of the previous clause/block body. Treat it as "skip to
            // whatever follows END DO," matching a normally-completed block.
            return jumpPastEnclosingEndDo();
        }
        if (stmt instanceof Stmt.Unsupported s) {
            throw new MRuntimeException(
                "<NOTIMPL> command not yet supported: " + s.commandWord()
            );
        }
        throw new MRuntimeException(
            "<INTERNAL> unknown statement node: " + stmt
        );
    }

    private boolean skippedByPostcondition(Expr pc) {
        if (pc == null) return false;
        return !MValue.truthy(eval(pc));
    }

    // ---- SET ---------------------------------------------------------------

    private boolean execSet(Stmt.Set s) {
        if (skippedByPostcondition(s.postcondition())) return true;
        for (Stmt.SetTarget t : s.assignments()) {
            String value = eval(t.value());
            Long expecting =
                t.expecting() != null
                    ? classifyAsOf(eval(t.expecting())).tx()
                    : null;
            assign(t.target(), value, expecting);
        }
        return true;
    }

    private void assign(Expr target, String value, Long expectedTx) {
        if (target instanceof Expr.RefTarget rt) {
            assign(resolveRefTarget(rt), value, expectedTx);
        } else if (target instanceof Expr.LocalRef r) {
            JoinRef rb = refBindingOf(r.name());
            if (rb != null) {
                assignGlobalPath(rb.globalName(), rb.path(), value, expectedTx);
                return;
            }
            env.set(r.name(), value);
        } else if (target instanceof Expr.LocalIndex idx) {
            JoinRef rb = refBindingOf(idx.name(), idx.subscripts());
            if (rb != null) {
                assignGlobalPath(rb.globalName(), rb.path(), value, expectedTx);
                return;
            }
            env.set(idx.name(), pathOf(idx.subscripts()), value);
        } else if (target instanceof Expr.GlobalRef g) {
            if (g.asOf() != null) throw new MRuntimeException(
                "<SET ON READONLY> time-traveled global reference is read-only (design doc §2.3)"
            );
            assignGlobalPath(g.name(), pathOf(g.subscripts()), value, expectedTx);
        } else {
            throw new MRuntimeException("<SYNTAX> invalid SET target");
        }
    }

    /**
     * The actual global-write effect (index maintenance, transaction-aware
     * staging), factored out of {@code assign}'s {@code GlobalRef} branch
     * so a SET through a JOIN-bound name goes through the exact same path
     * a literal global reference already does — same index bookkeeping,
     * same optimistic-concurrency {@code expectedTx} handling — rather
     * than a simplified duplicate that would silently skip index upkeep
     * for writes made through an aliased name.
     */
    private void assignGlobalPath(String globalName, SubscriptPath gPath, String value, Long expectedTx) {
        rejectReservedGlobal(globalName);
        // §11.2: an overwriting SET must retire the OLD index entry (if
        // any index covers this path and the value is actually
        // changing) before staging the new one, or a stale primary key
        // would keep answering $INDEXLOOKUP under its previous value
        // forever. Reading the pre-write value is only attempted when
        // some index actually covers this exact path, so an ordinary
        // unindexed SET pays nothing extra.
        String oldValueForIndex = indexedValueBeforeWrite(globalName, gPath);
        try {
            if (!txStack.isEmpty()) {
                if (expectedTx != null) txStack
                    .peek()
                    .set(globalName, gPath, value, expectedTx);
                else txStack.peek().set(globalName, gPath, value);
            } else {
                if (expectedTx != null) db.set(
                    globalName,
                    gPath,
                    value,
                    expectedTx
                );
                else db.set(globalName, gPath, value);
            }
        } catch (IOException e) {
            throw new MRuntimeException("<IO ERROR> " + e.getMessage(), e);
        }
        if (
            oldValueForIndex != null && !oldValueForIndex.equals(value)
        ) removeIndexes(globalName, gPath, oldValueForIndex);
        // Phase 2: secondary index maintenance
        maintainIndexes(globalName, gPath, value);
    }

    // ---- KILL ----------------------------------------------------------

    private boolean execKill(Stmt.Kill s) {
        if (skippedByPostcondition(s.postcondition())) return true;
        if (s.targets().isEmpty()) {
            // Bare KILL: M spec says "kill all locals." We model this as
            // killing every currently-visible local in the environment.
            killAllLocals();
            return true;
        }
        for (Expr target : s.targets()) killOne(target);
        return true;
    }

    private void killAllLocals() {
        // Environment doesn't expose a name enumeration by design (locals
        // are otherwise only touched by name), so bare KILL is implemented
        // via NEW-all's snapshot-and-clear trick: newAll() saves everything
        // and clears visibility, which for KILL's purposes (never restored)
        // is exactly "gone." We intentionally do NOT push a restoring frame
        // for this — bare KILL is permanent, not frame-scoped.
        env.newAll();
    }

    private void killOne(Expr target) {
        if (target instanceof Expr.RefTarget rt) {
            killOne(resolveRefTarget(rt));
        } else if (target instanceof Expr.LocalRef r) {
            JoinRef rb = refBindingOf(r.name());
            if (rb != null) {
                killGlobalPath(rb.globalName(), rb.path());
                return;
            }
            env.kill(r.name());
        } else if (target instanceof Expr.LocalIndex idx) {
            JoinRef rb = refBindingOf(idx.name(), idx.subscripts());
            if (rb != null) {
                killGlobalPath(rb.globalName(), rb.path());
                return;
            }
            env.killSubtree(idx.name(), pathOf(idx.subscripts()));
        } else if (target instanceof Expr.GlobalRef g) {
            killGlobalPath(g.name(), pathOf(g.subscripts()));
        } else {
            throw new MRuntimeException("<SYNTAX> invalid KILL target");
        }
    }

    /**
     * The actual global-kill effect, factored out of {@code killOne}'s
     * {@code GlobalRef} branch so a KILL through a JOIN-bound name (a
     * transparent alias — see {@code Stmt.JoinBind}'s doc) has the exact
     * same real effect as KILLing the equivalent literal global reference
     * would, rather than merely un-binding the local name and leaving the
     * actual data untouched.
     */
    private void killGlobalPath(String globalName, SubscriptPath path) {
        rejectReservedGlobal(globalName);
        try {
            String oldValue = db.get(globalName, path);
            if (!txStack.isEmpty()) {
                txStack.peek().killSubtree(globalName, path);
            } else {
                db.killSubtree(globalName, path); // KILL always takes node+descendants for globals (Stmt.Kill doc)
            }
            if (oldValue != null) removeIndexes(globalName, path, oldValue);
        } catch (IOException e) {
            throw new MRuntimeException("<IO ERROR> " + e.getMessage(), e);
        }
    }

    // ---- JOIN (cross-global binding, design doc §12) ---------------------

    /**
     * {@code JOIN name FROM globalRef [OUTER]} — re-resolves {@code
     * globalRef}'s subscripts fresh (this runs once per loop iteration, per
     * {@code Stmt.JoinBind}'s doc) and binds {@code name} to that exact
     * (globalName, path) pair via {@link Environment#bindGlobalRef}. Does
     * NOT check {@code $DATA} itself — that's {@link #execJoinGuard}'s job
     * for the non-OUTER case, kept separate so OUTER can skip the check
     * entirely rather than this method branching on a flag it would
     * otherwise need to carry through to the guard anyway.
     */
    private boolean execJoinBind(Stmt.JoinBind s) {
        SubscriptPath path = pathOf(s.globalRef().subscripts());
        env.bindGlobalRef(s.name(), s.globalRef().name(), path);
        return true;
    }

    /**
     * Inner-join row filter: {@code QUIT} the current loop iteration if
     * {@code name} (just bound by the preceding {@link Stmt.JoinBind} in
     * the same lowered sequence) has no data at all in its target global.
     * Mirrors bare {@code FOR EACH}'s own {@code QUIT:var=""} guard
     * immediately preceding this in the expansion — same mechanism
     * (returning {@code false} after repositioning control via {@code
     * QUIT}'s existing signal), just a different condition.
     */
    private boolean execJoinGuard(Stmt.JoinGuard s) {
        if (!env.isRefBound(s.name())) {
            throw new MRuntimeException(
                "<INTERNAL> JoinGuard on '" + s.name() + "' which is not ref-bound"
            );
        }
        String globalName = env.refBoundGlobal(s.name());
        SubscriptPath path = env.refBoundPrefix(s.name());
        if (db.data(globalName, path) == 0) {
            return execQuit(new Stmt.Quit(null, null));
        }
        return true;
    }

    // ---- WRITE -----------------------------------------------------------

    private boolean execWrite(Stmt.Write s) {
        if (skippedByPostcondition(s.postcondition())) return true;
        for (Stmt.WriteItem item : s.items()) {
            if (item instanceof Stmt.WriteExpr e) output.append(eval(e.expr()));
            else if (item instanceof Stmt.WriteNewline) output.append('\n');
            else if (item instanceof Stmt.WriteFormFeed) output.append('\f');
            else if (item instanceof Stmt.WriteTab t) {
                int col = MValue.toBigDecimal(eval(t.column())).intValue();
                output.append(" ".repeat(Math.max(0, col)));
            } else if (item instanceof Stmt.WriteTree wt) execWriteTree(wt);
        }
        return true;
    }

    /**
     * {@code WRITE TREE target} — dumps {@code target} and every live
     * descendant, ZWRITE-style: one {@code name(subs...)=value} line per
     * live node, in {@link SubscriptPath} order (which is exactly the
     * "node before its descendants, siblings in collation order" walk a
     * human reading a ZWRITE dump expects). Reuses whichever storage-layer
     * primitive already implements a whole-subtree read for the target's
     * shape — {@link Environment#subtreeValues} for a local, {@link
     * PhaseDB#dumpSubtree}/{@link PhaseDB#dumpSubtreeAsOf} for a global —
     * rather than re-deriving a tree walk here; this method is purely
     * about *formatting* what those already return.
     *
     * <p>A target with no live value and no live descendants at all prints
     * nothing (not even the bare name) — consistent with {@code $DATA}
     * reporting 0 for such a node: there is nothing to show, and printing
     * an empty line would misleadingly suggest the node itself is live
     * with an empty-string value.
     */
    private void execWriteTree(Stmt.WriteTree wt) {
        Expr target = wt.target();
        try {
            if (target instanceof Expr.LocalRef r) {
                JoinRef rb = refBindingOf(r.name());
                if (rb != null) {
                    List<Map.Entry<SubscriptPath, String>> entries = db.dumpSubtree(rb.globalName(), rb.path());
                    writeTreeLines("^" + rb.globalName(), entries);
                } else {
                    writeTreeLines(
                        r.name(),
                        env.subtreeValues(r.name(), SubscriptPath.ROOT).entrySet()
                    );
                }
            } else if (target instanceof Expr.LocalIndex idx) {
                JoinRef rb = refBindingOf(idx.name(), idx.subscripts());
                if (rb != null) {
                    List<Map.Entry<SubscriptPath, String>> entries = db.dumpSubtree(rb.globalName(), rb.path());
                    writeTreeLines("^" + rb.globalName(), entries);
                } else {
                    SubscriptPath base = pathOf(idx.subscripts());
                    writeTreeLines(idx.name(), env.subtreeValues(idx.name(), base).entrySet());
                }
            } else if (target instanceof Expr.GlobalRef g) {
                SubscriptPath base = pathOf(g.subscripts());
                List<Map.Entry<SubscriptPath, String>> entries;
                if (g.asOf() == null) {
                    entries = db.dumpSubtree(g.name(), base);
                } else {
                    AsOf asOf = classifyAsOf(eval(g.asOf()));
                    entries = db.dumpSubtreeAsOf(g.name(), base, asOf.tx(), asOf.ts());
                }
                writeTreeLines("^" + g.name(), entries);
            } else {
                throw new MRuntimeException(
                    "<SYNTAX> WRITE TREE target must be a local or global reference"
                );
            }
        } catch (IOException e) {
            throw new MRuntimeException("<IO ERROR> " + e.getMessage(), e);
        }
    }

    /** Shared line-emission for both the local (NavigableMap) and global (List<Entry>) subtree shapes. */
    private void writeTreeLines(
        String displayName,
        Iterable<Map.Entry<SubscriptPath, String>> entries
    ) {
        for (Map.Entry<SubscriptPath, String> e : entries) {
            output.append(zwriteLine(displayName, e.getKey(), e.getValue())).append('\n');
        }
    }

    /** Renders one {@code name(sub1,"sub2",...)=value} ZWRITE-style line. Bare (zero-depth) path omits the parens entirely, matching plain {@code X=value}/{@code ^G=value}. */
    private String zwriteLine(String displayName, SubscriptPath path, String value) {
        StringBuilder sb = new StringBuilder(displayName);
        if (path.depth() > 0) {
            sb.append('(');
            List<Subscript> segs = path.segments();
            for (int i = 0; i < segs.size(); i++) {
                if (i > 0) sb.append(',');
                Subscript sub = segs.get(i);
                if (sub instanceof com.phase.db.model.StringSub) {
                    sb.append('"')
                        .append(sub.asString().replace("\"", "\"\""))
                        .append('"');
                } else {
                    sb.append(sub.asString());
                }
            }
            sb.append(')');
        }
        sb.append('=').append('"').append(value.replace("\"", "\"\"")).append('"');
        return sb.toString();
    }

    // ---- IF / ELSE -------------------------------------------------------

    private boolean execIf(Stmt.If s, Stmt.Line line) {
        if (skippedByPostcondition(s.postcondition())) return true;
        boolean result = true;
        for (Expr c : s.conditions()) {
            if (!MValue.truthy(eval(c))) {
                result = false;
                break;
            }
        }
        lastTest = MValue.bool(result);
        if (!result) {
            // Skip the rest of THIS line's statements — but ONLY up to the
            // next ELSE, not past it. Design doc / Stmt.If doc: IF governs
            // "rest of the current line," which for a false IF specifically
            // means "everything up to (not including) a following ELSE," since
            // ELSE's whole job is to run exactly when the preceding IF was
            // false. Jumping straight to line.statements().size() would skip
            // past ELSE too, and since the loop() dispatcher never revisits a
            // line once pcStmt reaches its size, ELSE would never execute at
            // all — leaving neither branch to run. Stop at the next Else
            // instead; if there isn't one, that IS end-of-line, so size()
            // is still the correct fallback.
            int next = pcStmt + 1;
            while (
                next < line.statements().size() &&
                !(line.statements().get(next) instanceof Stmt.Else)
            ) {
                next++;
            }
            pcStmt = next;
            return false;
        }
        return true;
    }

    private boolean execElse(Stmt.Else s, Stmt.Line line) {
        if (skippedByPostcondition(s.postcondition())) return true;
        if (MValue.truthy(lastTest)) {
            // Prior IF was true — ELSE's own condition is "not $TEST," so skip rest of line.
            pcStmt = line.statements().size();
            return false;
        }
        return true;
    }

    // ---- EVALUATE (design doc §6) ---------------------------------------

    /**
     * A synthetic {@link Stmt.Seq} — executes each inner statement in
     * order via the ordinary {@link #execute} dispatch. Known limitation,
     * flagged rather than silently mishandled: this does NOT give inner
     * statements real line/statement-index positions the way the main
     * fetch-execute loop does, so a construct that relies on {@code pcLine}/
     * {@code pcStmt} to loop back to itself (only {@code FOR} does this
     * today) will not behave correctly if it ends up inside a Seq — e.g. a
     * bare {@code EVALUATE ... WHEN x DO FOR EACH k IN items DO ...}. This
     * is an accepted gap for now: no design doc example nests a multi-
     * statement expansion inside a WHEN clause body, and every ordinary
     * statement kind (SET, WRITE, DO, GOTO, QUIT, SIGNAL, ...) works
     * correctly here since none of them depend on their own line position.
     */
    private boolean execSeq(Stmt.Seq s, Stmt.Line line) {
        boolean result = true;
        for (Stmt.Statement inner : s.statements()) {
            result = execute(inner, line);
        }
        return result;
    }

    /**
     * {@code EVALUATE subject [ALSO subject...] ... END EVALUATE} (design
     * doc §6.4): evaluate every subject once, test each {@code WHEN} clause
     * in order, and run the first match's body directly — exactly like
     * {@code execIf} directly running the rest of its own line, not via a
     * pc-jump, since {@link Stmt.Evaluate} already holds each clause's body
     * as a real {@link Stmt.Statement} rather than a line reference (see
     * that record's class doc). Falls through with no effect if nothing
     * matches and there is no {@code OTHER} clause, matching "COBOL's own
     * permissive behavior here rather than erroring" per §6.4.
     */
    private boolean execEvaluate(Stmt.Evaluate s, Stmt.Line line) {
        if (skippedByPostcondition(s.postcondition())) return true;
        List<String> subjectValues = new ArrayList<>();
        for (Expr subject : s.subjects()) subjectValues.add(eval(subject));
        for (Stmt.WhenClause clause : s.clauses()) {
            if (evaluateClauseMatches(clause, subjectValues)) {
                // A bare-DO body (WHEN test DO, opening a dot-indented
                // block) is the one case that depends on the interpreter's
                // LIVE pcLine matching where it's actually written in
                // source — Stmt.Do has no body field of its own; execDo
                // reads pcLine directly, pushes a Frame anchored there, and
                // advances pcLine+1 expecting the real dotted body to
                // follow (see execDo's doc and WhenClause.lineIndex's doc
                // for the full story of why this repositioning is
                // required). Every OTHER body kind (a plain statement, a
                // same-line Seq) doesn't care what pcLine is — it only
                // reads its own already-parsed fields — so this is
                // deliberately scoped to just the bare-DO case rather than
                // repositioning unconditionally, which would risk
                // disturbing any of this interpreter's other ~39 direct
                // pcLine touch points in ways not audited here.
                if (
                    clause.body() instanceof Stmt.Do d &&
                    d.target() == null &&
                    clause.lineIndex() >= 0
                ) {
                    pcLine = clause.lineIndex();
                    pcStmt = 0;
                }
                return execute(clause.body(), line);
            }
        }
        return true; // no match, no OTHER: fall through with no effect (§6.4)
    }

    private boolean evaluateClauseMatches(
        Stmt.WhenClause clause,
        List<String> subjectValues
    ) {
        if (!clause.isOther()) {
            if (clause.tests().size() != subjectValues.size()) {
                throw new MRuntimeException(
                    "<SYNTAX> WHEN clause has " +
                        clause.tests().size() +
                        " test(s), EVALUATE has " +
                        subjectValues.size() +
                        " subject(s)"
                );
            }
            for (int i = 0; i < subjectValues.size(); i++) {
                if (
                    !evaluateTestMatches(
                        clause.tests().get(i),
                        subjectValues.get(i)
                    )
                ) return false;
            }
        }
        return clause.guard() == null || MValue.truthy(eval(clause.guard()));
    }

    private boolean evaluateTestMatches(Stmt.WhenTest test, String subject) {
        if (test instanceof Stmt.WhenTest.AnyTest) return true;
        if (test instanceof Stmt.WhenTest.ValueTest v) {
            return MValue.truthy(
                MValue.numEqualsOrStringEquals(subject, eval(v.value()))
            );
        }
        if (test instanceof Stmt.WhenTest.CompareTest c) {
            String rhs = eval(c.value());
            boolean result = switch (c.op()) {
                case LT -> MValue.truthy(MValue.lessThan(subject, rhs));
                case GT -> MValue.truthy(MValue.greaterThan(subject, rhs));
                case EQUAL -> MValue.truthy(
                    MValue.numEqualsOrStringEquals(subject, rhs)
                );
                default -> throw new MRuntimeException(
                    "<INTERNAL> bad WHEN comparator " + c.op()
                );
            };
            return c.negate() ? !result : result;
        }
        throw new MRuntimeException("<INTERNAL> unknown WhenTest: " + test);
    }

    // ---- FOR -----------------------------------------------------------

    private boolean execFor(Stmt.For s, Stmt.Line line) {
        if (skippedByPostcondition(s.postcondition())) return true;
        String varName =
            s.var() instanceof Expr.LocalRef r
                ? r.name()
                : s.var() instanceof Expr.LocalIndex li
                  ? li.name()
                  : null;

        if (s.var() == null) {
            // Argumentless FOR: infinite loop, no control variable.
            forStack.push(new ForState(pcLine, pcStmt + 1, null, null, null));
            return true;
        }

        java.math.BigDecimal start = MValue.toBigDecimal(eval(s.start()));
        assign(s.var(), MValue.canonical(start), null);

        java.math.BigDecimal increment =
            s.increment() != null
                ? MValue.toBigDecimal(eval(s.increment()))
                : null;
        java.math.BigDecimal stop =
            s.stop() != null ? MValue.toBigDecimal(eval(s.stop())) : null;

        if (increment == null) {
            // FOR X=start with no ':increment' — runs the body exactly once at
            // this value (Stmt.For class doc). No ForState pushed: nothing to loop back to.
            return true;
        }
        forStack.push(
            new ForState(pcLine, pcStmt + 1, varName, increment, stop)
        );
        return true;
    }

    /** Called from {@link #advanceToNextLine} when end-of-line is reached inside a FOR's own line. */
    private boolean stepForOrFallThrough(ForState fs) {
        if (fs.var == null) {
            // Argumentless infinite FOR: just loop back, no variable to bump.
            pcLine = fs.line;
            pcStmt = fs.stmtAfterFor;
            return true;
        }
        JoinRef rb = refBindingOf(fs.var);
        String cur;
        if (rb != null) {
            try {
                String v = db.get(rb.globalName(), rb.path());
                cur = v != null ? v : "0";
            } catch (IOException e) {
                throw new MRuntimeException("<IO ERROR> " + e.getMessage(), e);
            }
        } else {
            cur = env.isDefined(fs.var) ? env.get(fs.var) : "0";
        }
        java.math.BigDecimal next = MValue.toBigDecimal(cur).add(fs.increment);
        if (fs.stop != null) {
            boolean continueLoop =
                fs.increment.signum() >= 0
                    ? next.compareTo(fs.stop) <= 0
                    : next.compareTo(fs.stop) >= 0;
            if (!continueLoop) return false; // terminate: pop and fall through
        }
        if (rb != null) {
            assignGlobalPath(rb.globalName(), rb.path(), MValue.canonical(next), null);
        } else {
            env.set(fs.var, MValue.canonical(next));
        }
        pcLine = fs.line;
        pcStmt = fs.stmtAfterFor;
        return true;
    }

    // ---- DO / GOTO -----------------------------------------------------

    private boolean execDo(Stmt.Do s) {
        if (skippedByPostcondition(s.postcondition())) return true;
        if (s.target() == null) {
            // Bare DO: open an implicit block. Whether this Frame gets
            // bareBlock=true (opting it into closeFinishedBareBlocksThenAdvance's
            // dot-depth-based auto-close) depends on which of the two closing
            // styles this specific DO actually uses:
            //   - No matching END DO anywhere ahead: a genuine dot-depth block
            //     (the classic FOR EACH ... DO / "." body idiom). Nothing else
            //     in the source will ever pop this Frame, so bareBlock=true is
            //     required — see that method's doc.
            //   - A matching END DO exists: this is the OTHER, plain explicit
            //     style (Part III §1's "DO...END DO", with or without
            //     HANDLE/CATCH — a HandledBlock-rewritten one never reaches
            //     execDo at all, but a plain unrewritten one, e.g. because it
            //     shares its line with other statements like FOR I=1:1:N DO
            //     does, still does). bareBlock MUST stay false here: the
            //     literal END DO statement (execEndDo's fallback branch) is
            //     what closes this Frame, and it does so correctly on its
            //     own by simply being reached through ordinary sequential
            //     execution. Depth-comparison-based auto-close doesn't apply
            //     at all to this style (there's no indentation convention
            //     backing it), so leaving bareBlock=true here would
            //     (incorrectly) auto-close the block the moment indentation
            //     fails to increase — i.e. immediately, well before the real
            //     END DO is ever reached — a regression this exact comment
            //     is here to warn against re-introducing.
            boolean hasExplicitEnd =
                RoutineBuilder.findMatchingEndDo(routine.lines(), pcLine) != null;
            callStack.push(new Frame(pcLine, pcStmt + 1, false, !hasExplicitEnd));
            env.pushFrame();
            pcLine = pcLine + 1;
            pcStmt = 0;
            return false;
        }
        ResolvedRef resolved = resolveRefFull(s.target());
        callStack.push(new Frame(pcLine, pcStmt + 1, false));
        env.pushFrame();
        // Bind AFTER pushFrame (design doc §4.3): each formal parameter is
        // auto-NEWed into THIS call's own frame, not the caller's, so it is
        // restored to whatever it was before when this frame pops.
        bindFormalParams(resolved.tagKey(), s.args());
        pcLine = resolved.line();
        pcStmt = 0;
        return false;
    }

    private boolean execGoto(Stmt.Goto s) {
        if (skippedByPostcondition(s.postcondition())) return true;
        pcLine = resolveRef(s.target());
        pcStmt = 0;
        return false;
    }

    private int resolveRef(Stmt.Ref ref) {
        return resolveRefFull(ref).line();
    }

    /**
     * Design doc §4.3: {@code DO}/{@code CALL}'s call-binding step needs not
     * just the resolved line index ({@link #resolveRef}'s original job) but
     * also the exact tag-map key that resolved (namespace-qualified or
     * bare), since that's the key {@code Routine.tagParams} is indexed
     * under — see {@code RoutineBuilder.build}, which collects both maps
     * with identical keys in the same pass. {@code tagKey} is {@code null}
     * for a bare {@code ^ROUTINE} entry point (no tag, so no formal
     * parameter list to look up).
     */
    private record ResolvedRef(int line, String tagKey) {}

    private ResolvedRef resolveRefFull(Stmt.Ref ref) {
        Stmt.Routine target = routine;
        if (ref.routine() != null && !ref.routine().equals(routine.name())) {
            if (routineLoader == null) {
                throw new MRuntimeException(
                    "<UNDEFINED ROUTINE> cross-routine reference to " +
                        ref.routine() +
                        " but no RoutineLoader is configured"
                );
            }
            target = routineLoader.load(ref.routine());
            if (target == null) throw new MRuntimeException(
                "<UNDEFINED ROUTINE> " + ref.routine()
            );
            // Cross-routine jump: swap the active routine. (Return via QUIT
            // still works because Frame stores a line/stmt index, not a
            // routine reference — a real implementation would need to store
            // the routine too for correctness on return; flagged as a
            // simplification since this interpreter is currently single-
            // routine-primary, per class doc.)
            this.routine = target;
        }
        if (ref.tag() == null) return new ResolvedRef(0, null); // bare ^ROUTINE: entry at first line
        Integer idx = null;
        String resolvedKey = null;
        if (target.namespace() != null && !ref.tag().contains(".")) {
            String namespaced = target.namespace() + "." + ref.tag();
            idx = target.tags().get(namespaced);
            if (idx != null) resolvedKey = namespaced;
        }
        if (idx == null) {
            idx = target.tags().get(ref.tag());
            if (idx != null) resolvedKey = ref.tag();
        }
        if (idx == null) throw new MRuntimeException(
            "<UNDEFINED LABEL> " +
                ref.tag() +
                (ref.routine() != null ? "^" + ref.routine() : "")
        );
        return new ResolvedRef(idx, resolvedKey);
    }

    /**
     * Design doc §4.3/§4.4: bind {@code args} positionally against {@code
     * tagKey}'s formal parameter list (if any — {@code tagKey == null} for
     * a bare {@code ^ROUTINE} entry point, which has no parameter list to
     * bind against). Each formal parameter name is auto-NEWed first (§4.3:
     * "assign each argument's evaluated value into a correspondingly-named
     * local in the callee's fresh NEW-scoped frame"), so the caller's own
     * same-named variable, if any, is restored when this call's frame pops
     * — must be called AFTER {@link Environment#pushFrame}, so that restore
     * is scoped to THIS call, not the caller's own frame. An argument with
     * no corresponding formal parameter (extra positional arg, or a bare
     * {@code ^ROUTINE} target with no tag at all) is still evaluated for
     * its side effects and otherwise discarded, matching {@code execDo}'s
     * long-standing behavior for un-bindable arguments.
     */
    private void bindFormalParams(String tagKey, List<Expr.CallArg> args) {
        List<String> params =
            tagKey == null
                ? List.of()
                : routine.tagParams().getOrDefault(tagKey, List.of());
        // Phase 1: evaluate every by-value argument BEFORE any newVar() call
        // touches the callee's fresh parameter bindings below — otherwise a
        // later argument expression that happens to reference an EARLIER
        // formal parameter's name (e.g. CALL foo(x, x+1) where foo's own
        // signature is (x,y)) would see the callee's own partially-bound
        // `x` instead of the caller's original value, which is not what
        // "positional, evaluated left to right at the call site" should
        // mean. By-ref args need no evaluation here, only their (already
        // validated) target name, used in phase 2.
        String[] evaluated = new String[args.size()];
        for (int i = 0; i < args.size(); i++) {
            Expr.CallArg arg = args.get(i);
            if (arg.byRef()) {
                if (!(arg.value() instanceof Expr.LocalRef lr)) {
                    throw new MRuntimeException(
                        "<SYNTAX> CALL/DO '&' reference argument must be a bare local variable"
                    );
                }
                if (env.isRefBound(lr.name())) {
                    throw new MRuntimeException(
                        "<NOTIMPL> '&" + lr.name() + "' cannot be passed by reference: " +
                            "it is JOIN-bound to a global reference, and Environment.alias() " +
                            "only aliases between two locals' own storage, not into a JOIN binding"
                    );
                }
            } else {
                evaluated[i] = eval(arg.value());
            }
        }
        // Phase 2: bind each argument to its formal parameter name (if any).
        for (int i = 0; i < args.size(); i++) {
            Expr.CallArg arg = args.get(i);
            if (i >= params.size()) continue; // no formal parameter to bind to; already evaluated above for side effects
            String paramName = params.get(i);
            env.newVar(paramName);
            if (arg.byRef()) {
                env.alias(paramName, ((Expr.LocalRef) arg.value()).name());
            } else {
                env.set(paramName, evaluated[i]);
            }
        }
    }

    // ---- QUIT ------------------------------------------------------------

    private boolean execQuit(Stmt.Quit s) {
        if (skippedByPostcondition(s.postcondition())) return true;
        if (
            s.value() == null &&
            !forStack.isEmpty() &&
            forStack.peek().line == pcLine
        ) {
            // Valueless QUIT with an active FOR governing THIS line: per real M
            // semantics, this breaks the innermost loop — it does NOT return
            // from the enclosing DO/tag-call frame. This is the mechanism the
            // ubiquitous `FOR  SET I=$ORDER(...) QUIT:I=""  ...` idiom depends
            // on entirely; without it, that QUIT was falling through to
            // doReturn() and either halting the whole routine prematurely (at
            // top level) or returning from an unrelated enclosing DO frame —
            // and forStack was never popped either way, silently leaking a
            // stale ForState that could hijack a LATER, unrelated FOR/line
            // (see execution-loop dispatch: advanceToNextLine() matches purely
            // on forStack.peek().line == pcLine, so a leaked entry from a
            // previous run() call whose line number happens to coincide with
            // a later routine's line 0 will loop that unrelated code forever).
            //
            // A value-carrying QUIT is deliberately excluded from this branch:
            // per Stmt.Quit's own class doc, the value-returning form is for a
            // tag-call context expecting a return value, i.e. it always means
            // "return from frame," never "break loop" — matching real M's
            // distinction (an extrinsic's QUIT expr always returns from the
            // extrinsic, even if lexically inside a FOR).
            forStack.pop();
            // Fall through to the NEXT line outright — deliberately not
            // calling advanceToNextLine() here, since that would re-check
            // forStack's new top (already popped above) and, worse, would
            // re-run ITS OWN forStack.peek().line==pcLine check against a
            // DIFFERENT, outer FOR that also happens to govern this same
            // line (nested same-line FORs are legal M, if rare), which is
            // not what a loop-breaking QUIT should trigger.
            //
            // closeFinishedBareBlocksThenAdvance is still exactly the right
            // helper to reuse for the actual fall-through, though: it skips
            // past any dotted body this exact line's own trailing bare DO
            // owns (the FOR EACH ... DO idiom, Part IV §4 — that dotted body
            // is lexically attached to THIS line, not separate content, so a
            // plain pcLine++ would fall straight into it and re-run it once
            // more with whatever K/etc. this now-broken loop left behind),
            // AND cascades correctly into closing an OUTER bare block whose
            // own trailing content this line's dotted body happened to be
            // (the nested "FOR EACH I ... DO" / "FOR EACH J ... DO" case) —
            // seeing whether ITS governing FOR (if any) should loop back in
            // turn, exactly as if we'd reached this line's end normally.
            closeFinishedBareBlocksThenAdvance();
            return false;
        }
        String value = s.value() != null ? eval(s.value()) : null;
        doReturn(value == null ? List.of() : List.of(value));
        return false;
    }

    /**
     * {@code RETURN expr, expr, ...} (design doc §4.2) — the multi-value
     * alternative to {@code QUIT expr} for a tag invoked via {@code CALL}.
     * Shares {@link #doReturn}'s frame-pop/pc-restore logic exactly; the
     * only difference from a value-carrying QUIT is that more than one
     * value can be stashed into {@link #pendingReturnValues} for {@link
     * #invokeCall} to collect.
     */
    private boolean execReturn(Stmt.Return s) {
        if (skippedByPostcondition(s.postcondition())) return true;
        List<String> values = new ArrayList<>();
        for (Expr e : s.values()) values.add(eval(e));
        doReturn(values);
        return false;
    }

    /**
     * Pop the current frame and resume at its return point. {@code values}
     * is stashed into {@link #pendingReturnValues} for {@link #invokeCall}
     * to collect immediately after its own nested {@link #loop(int)} call
     * returns — harmless for an ordinary DO/tag-call return that nothing
     * reads it back from, since it is simply overwritten by whatever the
     * NEXT QUIT/RETURN anywhere produces.
     */
    private void doReturn(List<String> values) {
        pendingReturnValues = values;
        if (callStack.isEmpty()) {
            throw new HaltSignal(); // QUIT/RETURN at top level: halt the routine
        }
        Frame f = callStack.pop();
        env.popFrame();
        pcLine = f.returnLine;
        pcStmt = f.returnStmt;
    }

    // ---- NEW -----------------------------------------------------------

    private boolean execNew(Stmt.New s) {
        if (skippedByPostcondition(s.postcondition())) return true;
        if (s.names().isEmpty()) env.newAll();
        else for (String n : s.names()) env.newVar(n);
        return true;
    }

    // ---- LOCK / UNLOCK -----------------------------------------------------

    private boolean execLock(Stmt.Lock s) {
        if (skippedByPostcondition(s.postcondition())) return true;
        try {
            if (s.targets().isEmpty()) {
                db.unlockAll();
                return true;
            }

            boolean allIncremental = s
                .targets()
                .stream()
                .allMatch(t -> t.mode() != Stmt.LockMode.EXCLUSIVE);
            Long timeoutMs =
                s.timeout() != null
                    ? (Long) (MValue.toBigDecimal(
                          eval(s.timeout())
                      ).longValue() * 1000L)
                    : null;

            if (allIncremental) {
                for (Stmt.LockTarget t : s.targets()) {
                    SubscriptPath path = pathOf(t.ref().subscripts());
                    boolean acquired;
                    if (t.mode() == Stmt.LockMode.INCREMENT) {
                        acquired = db.lockIncrement(
                            t.ref().name(),
                            path,
                            timeoutMs
                        );
                    } else {
                        db.lockDecrement(t.ref().name(), path);
                        acquired = true; // release never times out
                    }
                    if (!acquired && !handlerStack.isEmpty()) {
                        // §3.6, last row: "the plain boolean-returning LOCK
                        // statement is unchanged for callers who do not"
                        // opt in — today LOCK's boolean result is simply
                        // discarded with no handler present (this pass does
                        // not change that), so this signal only fires when
                        // some enclosing block actually declared a
                        // HANDLE/CATCH <LOCK-TIMEOUT>.
                        throw signal(
                            "LOCK-TIMEOUT",
                            Map.of(
                                "global",
                                t.ref().name(),
                                "path",
                                path.toString(),
                                "timeoutMs",
                                timeoutMs == null
                                    ? ""
                                    : String.valueOf(timeoutMs)
                            )
                        );
                    }
                }
            } else {
                List<Map.Entry<String, SubscriptPath>> paths =
                    new ArrayList<>();
                for (Stmt.LockTarget t : s.targets())
                    paths.add(
                        Map.entry(t.ref().name(), pathOf(t.ref().subscripts()))
                    );
                boolean acquired = db.lockExclusive(paths, timeoutMs);
                if (!acquired && !handlerStack.isEmpty()) {
                    throw signal(
                        "LOCK-TIMEOUT",
                        Map.of(
                            "global",
                            paths.isEmpty() ? "" : paths.get(0).getKey(),
                            "path",
                            paths.isEmpty()
                                ? ""
                                : paths.get(0).getValue().toString(),
                            "timeoutMs",
                            timeoutMs == null ? "" : String.valueOf(timeoutMs)
                        )
                    );
                }
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new MRuntimeException(
                "<INTERRUPTED> LOCK wait was interrupted",
                e
            );
        }
        return true;
    }

    // ---- TRANSACTION ---------------------------------------------------

    private boolean execTransaction(Stmt.Transaction s) {
        if (skippedByPostcondition(s.postcondition())) return true;
        txStack.push(db.beginTransaction());
        return true;
    }

    /**
     * Opens a {@link Stmt.HandledTransaction} — exactly {@link
     * #execHandledBlock}'s push-a-Frame-and-HandlerFrame dance (see that
     * method's doc for why the Frame's returnLine/returnStmt means "this
     * block's own line", not "resume after me"), plus also opening a real
     * {@code PhaseDB.Transaction}, since §5.2 frames TRANSACTION as "a
     * HANDLE-capable block that also opens a PhaseDB.Transaction" — not a
     * second parallel retry mechanism.
     */
    private boolean execHandledTransaction(Stmt.HandledTransaction s) {
        if (skippedByPostcondition(s.postcondition())) return true;
        txStack.push(db.beginTransaction());
        callStack.push(
            new Frame(pcLine, pcStmt, false, BlockKind.HANDLED_TRANSACTION)
        );
        env.pushFrame();
        if (pendingRetryContext != null) {
            for (var e : pendingRetryContext.entrySet())
                env.set(e.getKey(), e.getValue());
            pendingRetryContext = null;
        }
        int blockStartLine = pcLine + 1;
        handlerStack.push(
            new HandlerFrame(
                blockStartLine,
                s.bodyEndLine(),
                s.handleClauses(),
                s.catchClauses(),
                callStack.size()
            )
        );
        pcLine = blockStartLine;
        pcStmt = 0;
        return false;
    }

    private boolean execEndTransaction(Stmt.EndTransaction s) {
        if (skippedByPostcondition(s.postcondition())) return true;
        boolean isHandledTx =
            !callStack.isEmpty() &&
            callStack.peek().blockKind == BlockKind.HANDLED_TRANSACTION;
        if (txStack.isEmpty() && !isHandledTx) {
            throw new MRuntimeException(
                "<NO TRANSACTION> END TRANSACTION with no active transaction"
            );
        }
        if (!txStack.isEmpty()) {
            // txStack can legitimately already be empty here for a
            // HandledTransaction whose body's own HANDLE <CONFLICT>/CATCH
            // clause already ran to completion — the conflict branch below
            // pops+closes the failed tx and signals BEFORE this method is
            // ever re-entered for the block's own END TRANSACTION line, so
            // by the time a HANDLE/CATCH body falls through to here, there
            // is genuinely nothing left to commit; only the block-frame
            // cleanup below still needs to run.
            PhaseDB.Transaction tx = txStack.pop();
            try {
                tx.commit();
                tx.close();
            } catch (IOException e) {
                throw new MRuntimeException("<IO ERROR> " + e.getMessage(), e);
            } catch (IllegalStateException conflict) {
                // §3.6: PhaseDB.Transaction.commit()'s write-conflict path
                // (conflictError) is a first-writer-wins optimistic-concurrency
                // event, not a bug — surfaced here as a real signal (via the same
                // signal() dispatch execSignal uses) rather than a bare unwind,
                // so a TRANSACTION block's own HANDLE <CONFLICT> clause (§5.2's
                // example) can actually catch it — and, per §3.3's "a HANDLE
                // block's dynamic extent already includes everything a DO from
                // inside it calls," this also lets an OUTER HANDLE/CATCH catch a
                // conflict from a plain (non-HandledTransaction) TRANSACTION
                // nested inside it, uniformly. Best-effort rollback first: a
                // failed commit should not leave the Transaction object in a
                // half-open state for the handler body (which may itself try to
                // open a fresh TRANSACTION on retry).
                tx.close(); // never throws (no checked exception on this override); best-effort rollback
                throw signal("CONFLICT", conflictFields(conflict));
            }
        }
        if (isHandledTx) {
            // Mirrors execEndDo's normal-completion path exactly (see that
            // method's doc) — reached only on a successful commit, since the
            // conflict path above always throws instead of falling through.
            if (
                !handlerStack.isEmpty() &&
                handlerStack.peek().endDoLine == pcLine
            ) {
                handlerStack.pop();
            }
            callStack.pop();
            env.popFrame();
            pcLine = pcLine + 1;
            pcStmt = 0;
            return false;
        }
        return true;
    }

    /**
     * Best-effort translation of {@code PhaseDB}'s bare {@code
     * IllegalStateException} conflict message into {@code <CONFLICT>}'s
     * field map (§3.6). {@code PhaseDB.conflictError} does not currently
     * expose global/path/expectedTx/actualTx as structured fields — only a
     * formatted message string — so this parses what it can and falls back
     * to putting the raw message under a {@code detail} field when the
     * shape doesn't match. This is flagged as a follow-up: the clean fix is
     * for {@code PhaseDB.conflictError} to throw a small structured
     * exception instead of formatting a message that then has to be picked
     * back apart here; not done in this pass to avoid touching {@code
     * PhaseDB.java} for what §5.1 explicitly frames as a "wrapped, not
     * modified" storage layer.
     */
    private Map<String, String> conflictFields(IllegalStateException e) {
        Map<String, String> fields = new LinkedHashMap<>();
        fields.put("detail", String.valueOf(e.getMessage()));
        return fields;
    }

    // -----------------------------------------------------------------------
    // Conditions: SIGNAL, HANDLE/CATCH blocks, RETRY (design doc §3)
    // -----------------------------------------------------------------------

    private boolean execSignal(Stmt.Signal s) {
        if (skippedByPostcondition(s.postcondition())) return true;
        Map<String, String> fields = new LinkedHashMap<>();
        for (Stmt.FieldInit fi : s.fields())
            fields.put(fi.field(), eval(fi.value()));
        // §3.4: reject a field name the CONDITION declaration (if any) doesn't list.
        ConditionRegistry.GLOBAL.validateFields(s.name(), fields.keySet());
        throw signal(s.name(), fields);
    }

    /**
     * Raise a condition (§3.2's {@code SIGNAL}, and every built-in
     * storage/interpreter signal site: {@link #execEndTransaction}'s
     * conflict path, {@code $GET}-bypassing undefined reads, divide by
     * zero, lock timeout). Returns the {@link Condition} rather than
     * throwing it directly so call sites that are already inside a
     * {@code throw} expression position (like {@link #execSignal}) can
     * write {@code throw signal(...)} — but this method's own real job is
     * catching it immediately and walking {@link #handlerStack} outward for
     * a match, per §3.3's dispatch description, so in practice every real
     * caller relies on the throw/immediate-catch happening here, not on
     * propagating further than this method by construction... except that
     * IS exactly how §3.5's escape path works: if nothing on
     * {@code handlerStack} matches, this method does NOT catch its own
     * throw — it simply constructs and returns/throws the Condition, and it
     * is {@link #run}'s outer {@code catch (Condition c)} that performs the
     * final §3.5 promotion. What resolveAndDispatch actually does here is
     * search {@code handlerStack} top-down for the first frame with a
     * matching clause and, if found, execute that clause's control-transfer
     * effect immediately (never returning to the caller in that case);
     * only when no frame anywhere matches does it fall through to
     * constructing the plain {@link Condition} for the caller to throw
     * onward, exactly mirroring {@code QuitSignal}/{@code HaltSignal}'s
     * existing "thrown from deep inside, caught at the nearest owning
     * frame, or propagates to the interpreter's own top-level catch"
     * pattern.
     */
    private Condition signal(String name, Map<String, String> fields) {
        for (HandlerFrame hf : handlerStack) {
            Stmt.HandlerClauseRef clause = hf.findClause(
                name,
                hf.handleClauses
            );
            boolean isHandle = clause != null;
            if (clause == null) clause = hf.findClause(name, hf.catchClauses);
            if (clause == null) continue; // this frame has no matching clause; keep walking outward

            Condition cond = new Condition(name, fields);
            dispatchToClause(hf, clause, isHandle, cond);
            // dispatchToClause never returns normally — it always ends by
            // throwing an internal unwind (HandlerJump) that loop() catches
            // to reposition pc*, mirroring QuitSignal's own control-transfer
            // shape. See dispatchToClause's doc.
        }
        // No enclosing frame matched: §3.5 escape. Caller throws this onward;
        // it propagates through ordinary Java exception unwinding (popping
        // callStack/env frames along the way is NOT done here — see
        // HandlerJump's doc for why that asymmetry is fine) until either an
        // enclosing routine's own run() top-level catch promotes it, or (for
        // a routine invoked as a cross-routine DO from a caller that is
        // itself inside a HANDLE/CATCH) an outer Interpreter... actually,
        // this Interpreter instance's own handlerStack is walked exhaustively
        // above regardless of DO-frame boundaries, since handlerStack, like
        // callStack, is a single flat stack for this whole run() — a HANDLE
        // block's dynamic extent (§3.2: "anywhere in the block's dynamic
        // extent") already includes everything a DO from inside it calls,
        // for exactly the same reason a Java try/catch already covers calls
        // made from inside the try block.
        return new Condition(name, fields);
    }

    /** Thrown by {@link #dispatchToClause} to unwind Java's own call stack (eval()/execute() frames) back to {@link #loop}, which repositions pc* per the clause's resolved effect. Never escapes {@link #loop}. */
    private static final class HandlerJump extends RuntimeException {

        HandlerJump() {
            super(null, null, false, false);
        }
    }

    private void dispatchToClause(
        HandlerFrame hf,
        Stmt.HandlerClauseRef clause,
        boolean isHandle,
        Condition cond
    ) {
        // Pop every HandlerFrame and callStack/env frame INNER to hf first —
        // a signal caught by an outer block's clause must first unwind
        // whatever DO frames were pushed between hf's own DO and the signal
        // site, exactly as an uncaught exception would unwind those Java
        // stack frames naturally. Since handlerStack/callStack/env are all
        // separate flat stacks rather than one unified call tree, this pass
        // does it explicitly.
        while (handlerStack.peek() != hf) handlerStack.pop();
        while (callStack.size() > hf.envFrameDepth) {
            callStack.pop();
            env.popFrame();
        }
        handlerStack.pop(); // hf itself: its handling responsibility is being discharged now

        // Bind the condition's fields as a subscripted local under the `AS`
        // binding name — c("global"), c("message"), etc. This is a
        // deliberate, flagged deviation from §3.4's literal `c.fieldName`
        // dot-syntax: Phase's expression grammar has no dotted-field-access
        // operator today (Tokenizer lexes '.' only inside numbers; NAMESPACE
        // parsing's '.' handling is a namespace-prefix special case, not a
        // general expression operator), and introducing one is a real
        // grammar addition of its own, out of scope for this pass. Reusing
        // Expr.LocalIndex's existing subscripted-local machinery gets the
        // same practical capability (named, typed-by-string field access on
        // the bound condition) with zero new tokenizer/parser surface; the
        // exact spelling can be revisited if `c.field` syntax is wanted
        // later as its own small addition.
        env.newVar(clause.binding()); // stack-scope: restored to whatever it was on this frame's exit
        env.set(
            clause.binding(),
            SubscriptPath.ofStrings("message"),
            cond.message()
        ); // matches §3.2's `e.message` example, under the subscripted spelling above
        for (var e : cond.fields().entrySet()) {
            env.set(
                clause.binding(),
                SubscriptPath.ofStrings(e.getKey()),
                e.getValue()
            );
        }

        if (isHandle) {
            // Run the HANDLE body: fall-through execution starting right
            // after this clause's header line. loop() will naturally hit
            // either a RETRY (which re-pushes a fresh HandlerFrame and jumps
            // to blockStartLine — see execRetry) or fall through into the
            // NEXT clause header/END DO, which is exactly the §3.2
            // parse-time-rejected "fell off the end without RETRY" case;
            // this codebase does not yet do that check at parse time (see
            // Stmt.HandleHeader's doc), so at runtime it degrades to
            // "treated as an ordinary jump-past-END-DO," matching a CATCH's
            // fall-through behavior rather than hard-erroring.
        }
        // headerLine's own line has exactly one statement (the header) per
        // parseHandleHeader/parseCatchHeader — the clause body begins on
        // the very next line.
        pcLine = clause.headerLine() + 1;
        pcStmt = 0;
        throw new HandlerJump();
    }

    private boolean execHandledBlock(Stmt.HandledBlock s) {
        if (skippedByPostcondition(s.postcondition())) return true;
        // Opens exactly like a bare DO (Stmt.Do with target==null) — see
        // Stmt.HandledBlock's class doc — plus a HandlerFrame recording
        // where RETRY jumps back to and this block's clause lists.
        //
        // Unlike an ordinary bare-DO Frame (whose returnLine/returnStmt means
        // "resume right after my own line", consumed by QUIT/doReturn), this
        // Frame's returnLine/returnStmt is repurposed to mean "this block's
        // OWN line/statement" — i.e. exactly (pcLine, pcStmt) as they stand
        // right now, NOT pcStmt+1. That's what execRetry needs: jumping pc
        // back to this exact position re-dispatches execHandledBlock fresh,
        // per RETRY's "re-run the enclosing block from its top" contract.
        // Normal/CATCH completion does NOT use this value at all — execEndDo
        // resumes at (its own line + 1) directly, since END DO's position is
        // already known precisely and unambiguously without consulting the
        // Frame is tagged blockKind=HANDLED_DO so both execRetry
        // and execEndDo can tell which of these two behaviors applies.
        callStack.push(new Frame(pcLine, pcStmt, false, BlockKind.HANDLED_DO));
        env.pushFrame();
        if (pendingRetryContext != null) {
            // §3.2: seed this pass's RETRY WITH values as ordinary locals,
            // available to expressions inside the block body — see
            // pendingRetryContext's own field doc for why this hand-off
            // exists instead of the HandlerFrame carrying it directly.
            for (var e : pendingRetryContext.entrySet())
                env.set(e.getKey(), e.getValue());
            pendingRetryContext = null;
        }
        int blockStartLine = pcLine + 1;
        handlerStack.push(
            new HandlerFrame(
                blockStartLine,
                s.bodyEndLine(),
                s.handleClauses(),
                s.catchClauses(),
                callStack.size()
            )
        );
        pcLine = blockStartLine;
        pcStmt = 0;
        return false;
    }

    private boolean execEndDo(Stmt.EndDo s) {
        if (skippedByPostcondition(s.postcondition())) return true;
        // Normal completion of a HandledBlock's body (no signal fired):
        // the top of handlerStack is THIS block's frame — its bodyEndLine
        // (recorded when execHandledBlock pushed it) equals pcLine, the
        // line this END DO statement itself occupies. Pop it. (On the
        // signaled-and-handled CATCH path, dispatchToClause already popped
        // this block's HandlerFrame before jumping here — by the time a
        // CATCH body falls through to END DO, the top of handlerStack, if
        // any, belongs to a different, outer block and must NOT be popped
        // here; the endDoLine comparison is exactly what distinguishes
        // these two cases.)
        if (
            !handlerStack.isEmpty() && handlerStack.peek().endDoLine == pcLine
        ) {
            handlerStack.pop();
        }
        if (
            !callStack.isEmpty() &&
            callStack.peek().blockKind == BlockKind.HANDLED_DO
        ) {
            // See execHandledBlock's doc: this Frame's returnLine/returnStmt
            // was deliberately recorded as the block's OWN (line, statement)
            // position, for RETRY's benefit ("jump back to the block's own
            // line"), not "resume after me". Normal/CATCH completion needs
            // the latter, so resume one statement past it, on that SAME
            // line — exactly what an ordinary bare-DO Frame's pop does too
            // (see the fallback branch below; that Frame's returnStmt is
            // already stored pre-bumped by execDo). A flat pcLine+1 would be
            // wrong here: this HandledBlock's own line may still be a FOR's
            // governing line (the FOR I=1:1:N DO idiom), and
            // advanceToNextLine's loop-back check only fires when pcLine
            // still equals that FOR's line, not the (possibly much later)
            // END DO's line.
            Frame f = callStack.pop();
            env.popFrame();
            pcLine = f.returnLine;
            pcStmt = f.returnStmt + 1;
            return false;
        }
        if (!callStack.isEmpty()) {
            // Not actually a HandledBlock frame on top — shouldn't happen in
            // a well-formed routine (an END DO always closes a HandledBlock
            // whose own Frame is innermost by construction), but fall back
            // to the ordinary bare-DO/tag-call return convention rather than
            // silently misbehaving if it ever does.
            Frame f = callStack.pop();
            env.popFrame();
            pcLine = f.returnLine;
            pcStmt = f.returnStmt;
            return false;
        }
        return true;
    }

    /** Helper so execEndDo's "is the top handlerStack frame mine" check reads as one call rather than a peek+field-compare inline. */
    private int currentEndDoLineForTopFrame() {
        return handlerStack.isEmpty() ? -1 : handlerStack.peek().endDoLine;
    }

    private boolean execRetry(Stmt.Retry s) {
        if (skippedByPostcondition(s.postcondition())) return true;
        // NOTE: this deliberately checks callStack, not handlerStack — by
        // the time a HANDLE body is actually running, dispatchToClause has
        // already popped the owning HandlerFrame off handlerStack ("its
        // handling responsibility is being discharged now"), so
        // handlerStack can be empty here even during a perfectly legal
        // RETRY. callStack's top is exactly this block's own Frame (see
        // Frame.isHandledBlock's doc) regardless of handlerStack's state,
        // so it's the only reliable signal for "am I inside a retry-legal
        // block" at this point.
        if (
            callStack.isEmpty() || callStack.peek().blockKind == BlockKind.NONE
        ) {
            throw new MRuntimeException(
                "<SYNTAX> RETRY used outside any HANDLE clause"
            );
        }
        // Evaluate WITH expressions FIRST, while the handler's own bindings
        // (the `AS x` condition binding dispatchToClause set up, still live
        // in the block's own env frame at this point) are in scope — e.g.
        // `RETRY WITH expectedTx = c.actualTx` (§3.2's own example) needs
        // `c` to still resolve here. Evaluating after popping the frame
        // would make `c` disappear before its value could be read.
        Map<String, String> withValues = new LinkedHashMap<>();
        for (Stmt.FieldInit fi : s.withFields())
            withValues.put(fi.field(), eval(fi.value()));

        // RETRY re-enters the SAME block: the fetch-execute loop re-dispatches
        // execHandledBlock fresh once pc* points back at the block's own DO
        // line, exactly like a FOR's loop-back re-enters via
        // stepForOrFallThrough rather than needing its own copy of FOR's
        // setup logic. Finding "the block's own DO line" requires walking
        // callStack: it is exactly the returnLine recorded on the Frame
        // execHandledBlock pushed — the top of callStack, since
        // dispatchToClause already popped every frame inner to this block.
        if (callStack.isEmpty()) {
            throw new MRuntimeException(
                "<INTERNAL> RETRY found no enclosing block frame to re-enter"
            );
        }
        Frame enclosing = callStack.pop();
        env.popFrame();
        pendingRetryContext = withValues;
        // §3.2: "fields passed via WITH are available to expressions inside
        // the block on the next pass through a small per-block retry
        // context." The re-dispatch to execHandledBlock, triggered by the
        // jump below landing back on the block's own DO line, consumes
        // pendingRetryContext and seeds each entry as an ordinary local in
        // the freshly-pushed frame before running the block body again.
        pcLine = enclosing.returnLine;
        pcStmt = enclosing.returnStmt;
        return false;
    }

    /**
     * Fallback for a HANDLE/CATCH header reached by ordinary fall-through
     * (see the dispatch-table comment where this is called) — skip forward
     * to just past the nearest enclosing END DO or END TRANSACTION
     * (whichever this clause actually belongs to — a HandledBlock's clause
     * closes with EndDo, a HandledTransaction's with EndTransaction),
     * treating it like a normally-completed block. Walks the flat line
     * array directly rather than consulting handlerStack, since by
     * construction this path is reached only when NOT inside an active
     * signal-dispatch jump (a real dispatch always goes through
     * dispatchToClause's HandlerJump instead).
     */
    private boolean jumpPastEnclosingEndDo() {
        for (int j = pcLine; j < routine.lines().size(); j++) {
            List<Stmt.Statement> stmts = routine.lines().get(j).statements();
            if (
                stmts.size() == 1 &&
                (stmts.get(0) instanceof Stmt.EndDo ||
                    stmts.get(0) instanceof Stmt.EndTransaction)
            ) {
                pcLine = j;
                pcStmt = 0;
                return false;
            }
        }
        throw new MRuntimeException(
            "<INTERNAL> HANDLE/CATCH header reached with no enclosing END DO/END TRANSACTION"
        );
    }

    // -----------------------------------------------------------------------
    // Phase 2: Graph edges
    // -----------------------------------------------------------------------

    private String evalPathQuery(Expr.PathQuery q) {
        String globalName = q.graphRef().name();
        // graphRef is ^G(...arbitrary prefix..., src) — mirrors
        // execEdgeCreate's own subs.add(eval(sub)) loop exactly, since
        // EDGE FROM already accepts any subscript depth before EDGES,dst
        // (a graph can be as shallow as ^G(vertex), occupying the whole
        // global, or as deep as ^G(a,b,c,vertex)); PATH FROM/SHORTEST FROM
        // must accept the same shapes rather than assuming a fixed
        // (graphName, src) arity.
        List<String> subsEval = new ArrayList<>();
        for (Expr sub : q.graphRef().subscripts()) subsEval.add(eval(sub));
        if (subsEval.isEmpty()) {
            throw new MRuntimeException(
                "<SYNTAX> PATH/SHORTEST FROM requires at least a source vertex, e.g. ^G(vertex)"
            );
        }
        String src = subsEval.get(subsEval.size() - 1);
        List<String> prefix = subsEval.subList(0, subsEval.size() - 1);
        String dst = eval(q.dst());
        int limit = 500;
        if (q.limit() != null) {
            try {
                limit = Integer.parseInt(eval(q.limit()));
            } catch (Exception ignored) {}
        }
        if (q.shortest()) {
            return dijkstra(globalName, prefix, src, dst, limit, q.undirected());
        } else {
            return bfs(globalName, prefix, src, dst, limit, q.undirected());
        }
    }

    /**
     * Build a SubscriptPath for the edge list of a vertex, given an
     * arbitrary-length prefix (design doc/handbook §10: EDGE FROM
     * ^G(...) TO dst accepts any subscript path before appending
     * "EDGES",dst — a graph can be as shallow as ^G(vertex), a single flat
     * graph occupying the whole global, or as deep as ^G(a,b,c,vertex)).
     * This mirrors execEdgeCreate's own subs.add(eval(sub)) loop exactly,
     * rather than assuming a fixed (graphName, vertex) shape.
     */
    private com.phase.db.model.SubscriptPath edgesPath(
        String globalName,
        List<String> prefix,
        String vertex
    ) {
        List<String> subs = new ArrayList<>(prefix);
        subs.add(vertex);
        subs.add("EDGES");
        return com.phase.db.model.SubscriptPath.ofStrings(
            subs.toArray(new String[0])
        );
    }

    /**
     * Enumerate neighbours of `vertex` under an arbitrary-length graph path
     * prefix in global `globalName`. Outbound neighbours (vertex's own
     * EDGES children) are a direct subscript lookup — cheap, O(out-degree).
     *
     * When {@code undirected} is true, ALSO discovers inbound neighbours —
     * every OTHER vertex under the same {@code prefix} that has an edge
     * pointing AT {@code vertex}. There is no reverse-edge index anywhere
     * in PhaseDB (design doc §10: EDGE FROM only ever writes an outbound
     * EDGES child, never a matching reverse entry), so this is NOT a cheap
     * lookup — it walks every sibling vertex under {@code prefix} via
     * {@code db.listChildren} and checks each one's own EDGES list for
     * {@code vertex}, i.e. O(vertices-in-graph) per traversal step rather
     * than O(1). This is the correct, and only possible, way to answer
     * "who points at me" without a registry that doesn't exist — callers
     * asking for UNDIRECTED traversal are accepting that cost explicitly.
     */
    private List<String> neighbours(
        String globalName,
        List<String> prefix,
        String vertex,
        boolean undirected
    ) {
        List<String> result = new ArrayList<>(outboundNeighbours(globalName, prefix, vertex));
        if (undirected) {
            for (String sibling : siblingVertices(globalName, prefix, vertex)) {
                if (outboundNeighbours(globalName, prefix, sibling).contains(vertex)
                    && !result.contains(sibling)) {
                    result.add(sibling);
                }
            }
        }
        return result;
    }

    /** Outbound-only neighbours: `vertex`'s own EDGES children. */
    private List<String> outboundNeighbours(
        String globalName,
        List<String> prefix,
        String vertex
    ) {
        List<String> result = new ArrayList<>();
        com.phase.db.model.SubscriptPath edgesParent = edgesPath(
            globalName,
            prefix,
            vertex
        );
        // Start: child path with empty-string sentinel
        com.phase.db.model.SubscriptPath cursor = edgesParent.child(
            com.phase.db.model.Subscript.of("")
        );
        while (true) {
            SubscriptPath next = db.order(globalName, cursor);
            if (next == null) break;
            // db.order returns a full path; check it's still a direct child of edgesParent
            if (
                !edgesParent.isStrictAncestorOf(next) ||
                next.depth() != edgesParent.depth() + 1
            ) break;
            result.add(next.last().asString());
            cursor = next;
        }
        return result;
    }

    /** Every vertex-shaped sibling under `prefix` other than `vertex` itself — the candidate set for inbound-edge discovery. */
    private List<String> siblingVertices(
        String globalName,
        List<String> prefix,
        String vertex
    ) {
        List<Subscript> subs = new ArrayList<>(prefix.size());
        for (String p : prefix) subs.add(Subscript.of(p));
        SubscriptPath prefixPath = subs.isEmpty()
            ? SubscriptPath.ROOT
            : SubscriptPath.of(subs);
        List<String> result = new ArrayList<>();
        for (ChildInfo c : db.listChildren(globalName, prefixPath)) {
            String seg = c.path().last().asString();
            if (!seg.equals(vertex)) result.add(seg);
        }
        return result;
    }

    /** Get edge weight for globalName(prefix..., src, EDGES, dst). When {@code undirected}, falls back to the reverse edge's weight if the forward one doesn't exist. */
    private java.math.BigDecimal edgeWeight(
        String globalName,
        List<String> prefix,
        String src,
        String dst,
        boolean undirected
    ) {
        java.math.BigDecimal forward = edgeWeightDirected(globalName, prefix, src, dst);
        if (forward != null) return forward;
        if (undirected) {
            java.math.BigDecimal reverse = edgeWeightDirected(globalName, prefix, dst, src);
            if (reverse != null) return reverse;
        }
        return java.math.BigDecimal.ZERO;
    }

    /** Returns the stored weight for the directed edge src->dst, or null if that edge doesn't exist at all. */
    private java.math.BigDecimal edgeWeightDirected(
        String globalName,
        List<String> prefix,
        String src,
        String dst
    ) {
        try {
            List<String> subs = new ArrayList<>(prefix);
            subs.add(src);
            subs.add("EDGES");
            subs.add(dst);
            String v = db.get(
                globalName,
                com.phase.db.model.SubscriptPath.ofStrings(
                    subs.toArray(new String[0])
                )
            );
            return v == null ? null : MValue.toBigDecimal(v);
        } catch (IOException e) {
            throw new MRuntimeException(
                "<IO ERROR> edge weight: " + e.getMessage(),
                e
            );
        }
    }

    private String bfs(
        String globalName,
        List<String> prefix,
        String src,
        String dst,
        int limit,
        boolean undirected
    ) {
        if (src.equals(dst)) return src;
        java.util.Queue<String> queue = new java.util.ArrayDeque<>();
        java.util.Map<String, String> parent = new java.util.HashMap<>();
        java.util.Set<String> visited = new java.util.HashSet<>();
        queue.add(src);
        visited.add(src);
        int visitedCount = 0;
        while (!queue.isEmpty()) {
            if (visitedCount >= limit) {
                throw new MRuntimeException(
                    "<TRAVERSAL-LIMIT> Path traversal limit " +
                        limit +
                        " exceeded."
                );
            }
            String curr = queue.poll();
            visitedCount++;
            for (String nb : neighbours(globalName, prefix, curr, undirected)) {
                if (!visited.contains(nb)) {
                    visited.add(nb);
                    parent.put(nb, curr);
                    if (nb.equals(dst)) return reconstructPath(parent, dst);
                    queue.add(nb);
                }
            }
        }
        return "";
    }

    private String dijkstra(
        String globalName,
        List<String> prefix,
        String src,
        String dst,
        int limit,
        boolean undirected
    ) {
        if (src.equals(dst)) return src;
        class Node implements Comparable<Node> {

            String id;
            java.math.BigDecimal dist;

            Node(String id, java.math.BigDecimal dist) {
                this.id = id;
                this.dist = dist;
            }

            public int compareTo(Node o) {
                return dist.compareTo(o.dist);
            }
        }
        java.util.PriorityQueue<Node> pq = new java.util.PriorityQueue<>();
        java.util.Map<String, String> parent = new java.util.HashMap<>();
        java.util.Map<String, java.math.BigDecimal> dists =
            new java.util.HashMap<>();
        pq.add(new Node(src, java.math.BigDecimal.ZERO));
        dists.put(src, java.math.BigDecimal.ZERO);
        int visitedCount = 0;
        while (!pq.isEmpty()) {
            if (visitedCount >= limit) {
                throw new MRuntimeException(
                    "<TRAVERSAL-LIMIT> Path traversal limit " +
                        limit +
                        " exceeded."
                );
            }
            Node currNode = pq.poll();
            String curr = currNode.id;
            if (curr.equals(dst)) return reconstructPath(parent, dst);
            if (currNode.dist.compareTo(dists.get(curr)) > 0) continue;
            visitedCount++;
            for (String nb : neighbours(globalName, prefix, curr, undirected)) {
                java.math.BigDecimal w = edgeWeight(
                    globalName,
                    prefix,
                    curr,
                    nb,
                    undirected
                );
                java.math.BigDecimal newDist = currNode.dist.add(w);
                if (
                    !dists.containsKey(nb) ||
                    newDist.compareTo(dists.get(nb)) < 0
                ) {
                    dists.put(nb, newDist);
                    parent.put(nb, curr);
                    pq.add(new Node(nb, newDist));
                }
            }
        }
        return "";
    }

    private String reconstructPath(
        java.util.Map<String, String> parent,
        String dst
    ) {
        List<String> p = new ArrayList<>();
        String curr = dst;
        while (curr != null) {
            p.add(curr);
            curr = parent.get(curr);
        }
        java.util.Collections.reverse(p);
        return String.join(",", p);
    }

    private boolean execEdgeCreate(Stmt.EdgeCreate s) {
        String globalName = s.graphRef().name();
        List<String> subs = new ArrayList<>();
        for (Expr sub : s.graphRef().subscripts()) subs.add(eval(sub));
        subs.add("EDGES");
        subs.add(eval(s.dst()));
        String weight = s.weight() == null ? "1" : eval(s.weight());
        SubscriptPath path = com.phase.db.model.SubscriptPath.ofStrings(
            subs.toArray(new String[0])
        );
        try {
            if (!txStack.isEmpty()) txStack
                .peek()
                .set(globalName, path, weight);
            else db.set(globalName, path, weight);
        } catch (IOException e) {
            throw new MRuntimeException(
                "<IO ERROR> EDGE FROM: " + e.getMessage(),
                e
            );
        }
        return true;
    }

    private boolean execEdgeDelete(Stmt.EdgeDelete s) {
        String globalName = s.graphRef().name();
        List<String> subs = new ArrayList<>();
        for (Expr sub : s.graphRef().subscripts()) subs.add(eval(sub));
        subs.add("EDGES");
        subs.add(eval(s.dst()));
        SubscriptPath path = com.phase.db.model.SubscriptPath.ofStrings(
            subs.toArray(new String[0])
        );
        try {
            if (!txStack.isEmpty()) {
                txStack.peek().pointKill(globalName, path);
            } else {
                db.killSubtree(globalName, path);
            }
        } catch (Exception e) {
            throw new MRuntimeException(
                "<IO ERROR> EDGE DELETE: " + e.getMessage(),
                e
            );
        }
        return true;
    }

    // -----------------------------------------------------------------------
    // Secondary indexes (design doc §11)
    // -----------------------------------------------------------------------

    /** Chunk size for INDEX ON / REBUILD INDEX backfill batches (§11.4). */
    private static final int INDEX_BACKFILL_CHUNK = 2000;

    private static final String IDXMETA_GLOBAL = "_IDXMETA";

    /**
     * Reserved global for MACLIB macro storage (design doc §9.3):
     * {@code ^MACLIB(patternText,"BODY")}. This is language-layer policy,
     * not storage-layer policy — {@code PhaseDB.checkGlobal} has no notion
     * of a reserved name (any string matching {@code GLOBAL_PAT} is
     * writable as far as the storage engine is concerned, by design), so
     * the restriction is enforced here, in {@code assign()}/{@code
     * killOne()}, before an ordinary {@code SET}/{@code KILL} ever reaches
     * {@code PhaseDB}. {@code execDefineMacro}/{@code execDropMacro} write
     * to this global directly via {@code db.set}/{@code db.killSubtree},
     * bypassing {@code assign()}/{@code killOne()} entirely, so they are
     * unaffected by this check.
     */
    private static final String MACLIB_GLOBAL = "MACLIB";

    private void rejectReservedGlobal(String globalName) {
        if (
            MACLIB_GLOBAL.equalsIgnoreCase(globalName)
        ) throw new MRuntimeException(
            "<RESERVED GLOBAL> ^" +
                MACLIB_GLOBAL +
                " is reserved for MACLIB macros; use DEFINE MACRO / DROP MACRO instead of SET/KILL"
        );
    }

    /**
     * Loads every macro already durably stored in {@code ^MACLIB} into
     * {@link MacroRegistry#GLOBAL} (mirroring {@link
     * #loadIndexesFromMetadata}'s own startup-reload pattern), so a
     * restarted interpreter — or a freshly constructed one pointed at an
     * existing database — sees every previously defined macro. Clears the
     * registry first: {@code MacroRegistry.GLOBAL} is a process-wide
     * singleton (mirroring {@code ConditionRegistry.GLOBAL}'s own shape),
     * so without this an interpreter opened against a DIFFERENT database in
     * the same process would otherwise still see the previous database's
     * macros.
     */
    private void loadMacrosFromMaclib() {
        MacroRegistry.GLOBAL.clear();
        try {
            for (Map.Entry<SubscriptPath, String> e : db.scanLive(
                MACLIB_GLOBAL,
                SubscriptPath.ROOT,
                Integer.MAX_VALUE
            )) {
                SubscriptPath p = e.getKey();
                if (p.depth() != 2) continue;
                if (
                    !(p.segments().get(1) instanceof
                        com.phase.db.model.StringSub field)
                ) continue;
                if (!field.s().equals("BODY")) continue;
                String patternText = p.segments().get(0).asString();
                String rawBody = e.getValue();
                List<MacroRegistry.Token> patTokens =
                    MacroRegistry.tokenizePattern(patternText);
                if (patTokens.isEmpty() || patTokens.get(0).isParam()) continue; // malformed record, skip
                Expr body = Parser.compileMacroBody(rawBody);
                MacroRegistry.GLOBAL.register(
                    new MacroRegistry.MacroDef(
                        patternText,
                        patTokens,
                        MacroRegistry.paramNamesOf(patTokens),
                        body
                    )
                );
            }
        } catch (IOException ex) {
            throw new MRuntimeException(
                "<IO ERROR> loading macros: " + ex.getMessage(),
                ex
            );
        }
    }

    /** {@code DEFINE MACRO pattern... AS "body"} (design doc §9.3): registers in-memory and persists durably to {@code ^MACLIB}. */
    private boolean execDefineMacro(Stmt.DefineMacro s) {
        List<MacroRegistry.Token> patTokens = MacroRegistry.tokenizePattern(
            s.patternText()
        );
        MacroRegistry.GLOBAL.register(
            new MacroRegistry.MacroDef(
                s.patternText(),
                patTokens,
                s.paramNames(),
                s.body()
            )
        );
        try {
            db.set(
                MACLIB_GLOBAL,
                SubscriptPath.ofStrings(s.patternText(), "BODY"),
                s.rawBody()
            );
        } catch (IOException e) {
            throw new MRuntimeException(
                "<IO ERROR> defining macro: " + e.getMessage(),
                e
            );
        }
        return true;
    }

    /** {@code DROP MACRO "pattern"} (design doc §9.3): a tombstone, recoverable via ordinary global time-travel on {@code ^MACLIB}. */
    private boolean execDropMacro(Stmt.DropMacro s) {
        String pattern = eval(s.pattern());
        MacroRegistry.GLOBAL.remove(pattern);
        try {
            db.killSubtree(
                MACLIB_GLOBAL,
                SubscriptPath.of(com.phase.db.model.Subscript.of(pattern))
            );
        } catch (IOException e) {
            throw new MRuntimeException(
                "<IO ERROR> dropping macro: " + e.getMessage(),
                e
            );
        }
        return true;
    }

    /** A MACLIB macro invoked from statement position: evaluated for side effects only, per §9.3. */
    private boolean execMacroStmt(Stmt.MacroStmt s) {
        evalMacroCall(s.call());
        return true;
    }

    /**
     * {@code IF cond THEN thenExpr ELSE elseExpr END IF} (design doc §9.3):
     * an ordinary short-circuiting conditional EXPRESSION — unlike Phase's
     * {@code &}/{@code !} operators (§2.3), which always evaluate both
     * sides, only the taken branch is ever evaluated here, exactly like a
     * ternary in a C-derived language.
     */
    private String evalIfExpr(Expr.IfExpr ie) {
        return MValue.truthy(eval(ie.cond()))
            ? eval(ie.thenExpr())
            : eval(ie.elseExpr());
    }

    /**
     * Invokes a MACLIB macro (design doc §9.3): evaluates every call-site
     * argument once, binds each to its declared {@code &PARAM} name as a
     * fresh, frame-scoped local (mirroring how {@code CALL}'s own arguments
     * are bound into a callee's frame, §4.3), evaluates the macro's
     * precompiled body {@code Expr} tree against those bindings, and pops
     * the scratch frame — no separate macro evaluator, per §9.3.
     */
    private String evalMacroCall(Expr.MacroCall mc) {
        MacroRegistry.MacroDef def = MacroRegistry.GLOBAL.get(mc.pattern());
        if (def == null) throw new MRuntimeException(
            "<UNDEFINED MACRO> " + mc.pattern()
        );
        List<String> paramNames = def.paramNames();
        if (paramNames.size() != mc.args().size()) throw new MRuntimeException(
            "<SYNTAX> macro " +
                mc.pattern() +
                " expects " +
                paramNames.size() +
                " argument(s), got " +
                mc.args().size()
        );
        List<String> evaluated = new ArrayList<>(mc.args().size());
        for (Expr a : mc.args()) evaluated.add(eval(a));
        env.pushFrame();
        try {
            for (int i = 0; i < paramNames.size(); i++) {
                String name = "&" + paramNames.get(i);
                env.newVar(name);
                env.set(name, evaluated.get(i));
            }
            return eval(def.body());
        } finally {
            env.popFrame();
        }
    }

    /**
     * In-memory view of one declared index, loaded from durable
     * {@code ^_IDXMETA(indexName,...)} on construction (§11.5) and kept in
     * sync as this interpreter declares/drops/rebuilds indexes itself.
     * {@code matchSegments} holds every NON-wildcard segment of the source
     * reference, keyed by position, so {@link #maintainIndexes}/
     * {@link #removeIndexes} can require an exact match on every literal
     * segment, not just check depth — closing a real gap the earlier,
     * name-only-matching implementation had.
     */
    private static final class IndexInfo {

        final String globalName;
        final int wildcardPosition;
        final Map<Integer, com.phase.db.model.Subscript> matchSegments;
        String status; // "BUILDING" | "READY" | "CORRUPT"

        IndexInfo(
            String globalName,
            int wildcardPosition,
            Map<Integer, com.phase.db.model.Subscript> matchSegments,
            String status
        ) {
            this.globalName = globalName;
            this.wildcardPosition = wildcardPosition;
            this.matchSegments = matchSegments;
            this.status = status;
        }

        /** The index's own reserved global, e.g. "_IDX_statusIdx". */
        String indexGlobal(String indexName) {
            return "_IDX_" + indexName;
        }
    }

    /** Registered secondary indexes, keyed by index name; loaded from ^_IDXMETA in the constructor. */
    private final Map<String, IndexInfo> indexes = new java.util.HashMap<>();

    /**
     * Load every index's durable declaration + status from
     * {@code ^_IDXMETA} (§11.5). Called once from the constructor so a
     * restarted interpreter sees every previously-declared index — the
     * earlier, in-memory-only {@code indexes} map silently forgot every
     * declared index across a restart, with no error at all; this closes
     * that gap.
     */
    private void loadIndexesFromMetadata() {
        try {
            for (Map.Entry<SubscriptPath, String> e : db.scanLive(
                IDXMETA_GLOBAL,
                SubscriptPath.ROOT,
                Integer.MAX_VALUE
            )) {
                SubscriptPath p = e.getKey();
                if (p.depth() != 2) continue; // only care about (indexName, field) leaves
                if (
                    !(p.segments().get(1) instanceof
                        com.phase.db.model.StringSub field)
                ) continue;
                if (!field.s().equals("STATUS")) continue;
                String indexName = p.segments().get(0).asString();
                String status = e.getValue();
                String globalName = db.get(
                    IDXMETA_GLOBAL,
                    SubscriptPath.ofStrings(indexName, "GLOBAL")
                );
                String wildcardStr = db.get(
                    IDXMETA_GLOBAL,
                    SubscriptPath.ofStrings(indexName, "WILDCARD-POS")
                );
                if (globalName == null || wildcardStr == null) continue; // incomplete record, skip
                int wildcardPosition = Integer.parseInt(wildcardStr);
                Map<Integer, com.phase.db.model.Subscript> matchSegments =
                    decodeMatchSegments(indexName);
                indexes.put(
                    indexName,
                    new IndexInfo(
                        globalName,
                        wildcardPosition,
                        matchSegments,
                        status
                    )
                );
            }
        } catch (IOException ex) {
            throw new MRuntimeException(
                "<IO ERROR> loading index metadata: " + ex.getMessage(),
                ex
            );
        }
    }

    /** Reads back ^_IDXMETA(indexName,"MATCH-SEGMENTS") — see encodeMatchSegments for the wire format. */
    private Map<Integer, com.phase.db.model.Subscript> decodeMatchSegments(
        String indexName
    ) {
        Map<Integer, com.phase.db.model.Subscript> out =
            new java.util.HashMap<>();
        try {
            String encoded = db.get(
                IDXMETA_GLOBAL,
                SubscriptPath.ofStrings(indexName, "MATCH-SEGMENTS")
            );
            if (encoded == null || encoded.isEmpty()) return out;
            // "pos\u0001rawValue;pos\u0001rawValue;..." — reuses SubscriptPathCodec's
            // own N/S tag convention so a match segment round-trips its
            // numeric-vs-string identity exactly, the same reasoning
            // SubscriptPathCodec's own class doc gives for tagging segments.
            for (String entry : encoded.split(";", -1)) {
                if (entry.isEmpty()) continue;
                String[] parts = entry.split("\u0001", 2);
                int pos = Integer.parseInt(parts[0]);
                char tag = parts[1].charAt(0);
                String raw = parts[1].substring(1);
                com.phase.db.model.Subscript sub =
                    tag == 'N'
                        ? com.phase.db.model.Subscript.of(raw)
                        : new com.phase.db.model.StringSub(raw);
                out.put(pos, sub);
            }
        } catch (IOException ex) {
            throw new MRuntimeException(
                "<IO ERROR> reading index match segments: " + ex.getMessage(),
                ex
            );
        }
        return out;
    }

    private String encodeMatchSegments(
        Map<Integer, com.phase.db.model.Subscript> segs
    ) {
        StringBuilder sb = new StringBuilder();
        for (Map.Entry<
            Integer,
            com.phase.db.model.Subscript
        > e : segs.entrySet()) {
            if (sb.length() > 0) sb.append(';');
            com.phase.db.model.Subscript s = e.getValue();
            char tag = s instanceof com.phase.db.model.NumericSub ? 'N' : 'S';
            sb.append(e.getKey())
                .append('\u0001')
                .append(tag)
                .append(s.asString());
        }
        return sb.toString();
    }

    /**
     * {@code INDEX ON ^global(*,...) AS indexName} (§11.3/§11.4): declares
     * the index, writes its durable {@code ^_IDXMETA} record with
     * {@code STATUS = "BUILDING"}, then runs the chunked backfill loop
     * (§11.5) to completion, flipping to {@code STATUS = "READY"} on
     * success. Any failure signals {@code <INDEX-BUILD-FAILED>} (§11.6)
     * rather than propagating a raw internal exception, leaving
     * {@code STATUS} at {@code "BUILDING"} (§11.5 point 2: found in that
     * state on a later open, this is what makes the index refuse to serve
     * queries until an explicit {@code REBUILD INDEX}).
     */
    private boolean execIndexDecl(Stmt.IndexDecl s) {
        String indexName = s.indexName();
        String globalName = s.sourceRef().name();
        int wildcardPosition = s.wildcardPosition();

        List<Expr> declaredSubs = s.sourceRef().subscripts();
        Map<Integer, com.phase.db.model.Subscript> matchSegments =
            new java.util.HashMap<>();
        for (int i = 0; i < declaredSubs.size(); i++) {
            if (i == wildcardPosition) continue;
            matchSegments.put(
                i,
                com.phase.db.model.Subscript.of(eval(declaredSubs.get(i)))
            );
        }

        try {
            db.set(
                IDXMETA_GLOBAL,
                SubscriptPath.ofStrings(indexName, "GLOBAL"),
                globalName
            );
            db.set(
                IDXMETA_GLOBAL,
                SubscriptPath.ofStrings(indexName, "WILDCARD-POS"),
                Integer.toString(wildcardPosition)
            );
            db.set(
                IDXMETA_GLOBAL,
                SubscriptPath.ofStrings(indexName, "MATCH-SEGMENTS"),
                encodeMatchSegments(matchSegments)
            );
            db.set(
                IDXMETA_GLOBAL,
                SubscriptPath.ofStrings(indexName, "STATUS"),
                "BUILDING"
            );
        } catch (IOException e) {
            throw new MRuntimeException(
                "<IO ERROR> declaring index: " + e.getMessage(),
                e
            );
        }

        IndexInfo info = new IndexInfo(
            globalName,
            wildcardPosition,
            matchSegments,
            "BUILDING"
        );
        indexes.put(indexName, info);

        runBackfill(indexName, info, /* resume */ false);
        return true;
    }

    /**
     * {@code REBUILD INDEX indexName} (§11.5): re-enters the identical
     * chunked-backfill loop {@code INDEX ON} itself runs, resuming from the
     * persisted {@code LAST-PATH} rather than necessarily rescanning from
     * the source global's root. Works whether the index was found
     * {@code CORRUPT} on open (its primary intended use) or is already
     * {@code READY} (a safe, idempotent no-op re-verification, per §11.5
     * point 3).
     */
    private boolean execRebuildIndex(Stmt.RebuildIndex s) {
        String indexName = s.indexName();
        IndexInfo info = indexes.get(indexName);
        if (info == null) {
            throw new MRuntimeException("<INDEX> no such index: " + indexName);
        }
        try {
            db.set(
                IDXMETA_GLOBAL,
                SubscriptPath.ofStrings(indexName, "STATUS"),
                "BUILDING"
            );
        } catch (IOException e) {
            throw new MRuntimeException(
                "<IO ERROR> rebuilding index: " + e.getMessage(),
                e
            );
        }
        info.status = "BUILDING";
        runBackfill(indexName, info, /* resume */ true);
        return true;
    }

    private boolean execIndexDrop(Stmt.IndexDrop s) {
        String indexName = s.indexName();
        IndexInfo info = indexes.remove(indexName);
        if (info == null) return true; // dropping a never-declared index is a no-op, mirrors LOCK -ref's tolerance
        try {
            db.killSubtree(info.indexGlobal(indexName), SubscriptPath.ROOT);
            db.killSubtree(
                IDXMETA_GLOBAL,
                SubscriptPath.of(com.phase.db.model.Subscript.of(indexName))
            );
        } catch (IOException e) {
            throw new MRuntimeException(
                "<IO ERROR> dropping index: " + e.getMessage(),
                e
            );
        }
        return true;
    }

    /**
     * The chunked backfill loop shared by {@link #execIndexDecl} and
     * {@link #execRebuildIndex} (§11.4/§11.5). Walks {@code info.globalName}
     * via {@link PhaseDB#scanLive} starting after the persisted
     * {@code LAST-PATH} (empty/absent on a from-scratch {@code INDEX ON}),
     * staging one index-entry {@code WalChange} per matching live entry
     * (only entries whose non-wildcard segments match {@code
     * info.matchSegments} exactly — see {@link #entryMatchesIndex}) plus one
     * {@code LAST-PATH}-updating change, and committing each batch as one
     * atomic {@code WalCommit} via a fresh {@link PhaseDB.Transaction}
     * (§11.2's reused-atomicity reasoning, applied here at batch
     * granularity rather than per-entry). A final commit flips
     * {@code STATUS} to {@code "READY"}. Any {@link IOException} anywhere
     * in the loop signals {@code <INDEX-BUILD-FAILED>} (§11.6) with
     * whatever {@code LAST-PATH} was last successfully committed, rather
     * than leaving a bare internal exception to propagate.
     */
    private void runBackfill(String indexName, IndexInfo info, boolean resume) {
        SubscriptPath lastPath = SubscriptPath.ROOT;
        if (resume) {
            try {
                String encoded = db.get(
                    IDXMETA_GLOBAL,
                    SubscriptPath.ofStrings(indexName, "LAST-PATH")
                );
                if (encoded != null && !encoded.isEmpty()) {
                    lastPath = com.phase.db.model.SubscriptPathCodec.decode(
                        encoded
                    );
                }
            } catch (IOException e) {
                throw new MRuntimeException(
                    "<IO ERROR> reading index resume point: " + e.getMessage(),
                    e
                );
            }
        }

        while (true) {
            List<Map.Entry<SubscriptPath, String>> batch;
            try {
                batch = db.scanLive(
                    info.globalName,
                    lastPath,
                    INDEX_BACKFILL_CHUNK
                );
            } catch (IOException e) {
                indexBuildFailed(
                    indexName,
                    info.globalName,
                    e.getMessage(),
                    lastPath
                );
                return; // indexBuildFailed always signals; reached only if a HANDLE clause RETRYs past it
            }
            if (batch.isEmpty()) break; // source global exhausted — backfill complete

            try (PhaseDB.Transaction tx = db.beginTransaction()) {
                for (Map.Entry<SubscriptPath, String> e : batch) {
                    SubscriptPath entryPath = e.getKey();
                    if (entryMatchesIndex(info, entryPath)) {
                        SubscriptPath idxPath = indexEntryPath(
                            info,
                            entryPath,
                            e.getValue()
                        );
                        tx.set(info.indexGlobal(indexName), idxPath, "");
                    }
                    lastPath = entryPath;
                }
                tx.set(
                    IDXMETA_GLOBAL,
                    SubscriptPath.ofStrings(indexName, "LAST-PATH"),
                    com.phase.db.model.SubscriptPathCodec.encode(lastPath)
                );
                tx.commit();
            } catch (IOException e) {
                indexBuildFailed(
                    indexName,
                    info.globalName,
                    e.getMessage(),
                    lastPath
                );
                return;
            }

            if (batch.size() < INDEX_BACKFILL_CHUNK) break; // last (possibly partial) batch
        }

        try {
            db.set(
                IDXMETA_GLOBAL,
                SubscriptPath.ofStrings(indexName, "STATUS"),
                "READY"
            );
        } catch (IOException e) {
            indexBuildFailed(
                indexName,
                info.globalName,
                e.getMessage(),
                lastPath
            );
            return;
        }
        info.status = "READY";
    }

    /** Signals §11.6's `<INDEX-BUILD-FAILED>`, leaving STATUS at "BUILDING" (§11.5 point 2's crash-safety contract) rather than touching it here. */
    private void indexBuildFailed(
        String indexName,
        String globalName,
        String reason,
        SubscriptPath lastPath
    ) {
        Map<String, String> fields = new java.util.LinkedHashMap<>();
        fields.put("indexName", indexName);
        fields.put("globalName", globalName);
        fields.put("reason", reason == null ? "" : reason);
        fields.put(
            "lastPath",
            com.phase.db.model.SubscriptPathCodec.encode(lastPath)
        );
        throw signal("INDEX-BUILD-FAILED", fields);
    }

    /**
     * True iff every non-wildcard segment of {@code info}'s declared
     * reference matches {@code entryPath} exactly at the same position
     * (§11's design-review correction: the earlier implementation only
     * checked depth, so e.g. an index declared on {@code ^ORDERS(*,"STATUS")}
     * would incorrectly also index a write to {@code ^ORDERS(id,"NOTES")}).
     * A path shallower than the declared reference can never match.
     */
    private boolean entryMatchesIndex(IndexInfo info, SubscriptPath entryPath) {
        List<com.phase.db.model.Subscript> segs = entryPath.segments();
        int neededDepth = info.matchSegments.isEmpty()
            ? info.wildcardPosition + 1
            : Math.max(
                  info.wildcardPosition,
                  java.util.Collections.max(info.matchSegments.keySet())
              ) + 1;
        if (segs.size() < neededDepth) return false;
        for (Map.Entry<
            Integer,
            com.phase.db.model.Subscript
        > m : info.matchSegments.entrySet()) {
            if (!segs.get(m.getKey()).equals(m.getValue())) return false;
        }
        return true;
    }

    /**
     * Builds the {@code ^_IDX_<name>(value, primaryKey)} path for one
     * matching entry, per §11's storage layout and §11.7's "looked up by
     * the actual data value" contract ({@code $INDEXLOOKUP("statusIdx",
     * "SHIPPED")} looks up by the VALUE a matching {@code SET} wrote, not
     * by any subscript). {@code value} is the live data value at {@code
     * entryPath} (the SET's own RHS, or KILL's pre-removal value) — the
     * first ({@code *}-marked) segment of the index path is that value,
     * not a copy of {@code entryPath}'s own subscript at {@code
     * wildcardPosition}; the primary key is exactly that wildcard-marked
     * subscript (the part of {@code entryPath} that varies per record and
     * was not one of {@code info.matchSegments}' literal-match positions).
     */
    private SubscriptPath indexEntryPath(
        IndexInfo info,
        SubscriptPath entryPath,
        String value
    ) {
        List<com.phase.db.model.Subscript> segs = entryPath.segments();
        List<com.phase.db.model.Subscript> idxSegs = new java.util.ArrayList<>(
            2
        );
        idxSegs.add(com.phase.db.model.Subscript.of(value));
        idxSegs.add(segs.get(info.wildcardPosition));
        return SubscriptPath.of(idxSegs);
    }

    /**
     * Maintain secondary indexes for a global SET (§11.2). Called from
     * {@code assign()} after a successful write, staging an index-entry
     * write into the SAME transaction as the primary write whenever one is
     * active (mirrors the primary write's own {@code txStack}-routing
     * exactly, which is what gives index maintenance the atomicity §11.2
     * requires) — or, per that same section's documented consequence, opens
     * an implicit one-off transaction here when no explicit one is active,
     * since an indexed write must never be split across two separate
     * commits regardless of whether the caller opened a {@code
     * TRANSACTION} block.
     */
    /**
     * Reads the live value currently at {@code (globalName, path)}, but only
     * if some registered, {@code READY} index actually covers this exact
     * path — an ordinary write to a global with no matching index (the
     * overwhelming common case) must not pay for an extra read on every
     * {@code SET}. Returns {@code null} both when no index covers this path
     * and when the path has no live value yet (a first-time SET has nothing
     * stale to retire).
     */
    private String indexedValueBeforeWrite(
        String globalName,
        SubscriptPath path
    ) {
        boolean anyIndexCovers = false;
        for (IndexInfo idx : indexes.values()) {
            if (!idx.globalName.equals(globalName)) continue;
            if (!"READY".equals(idx.status)) continue;
            if (!entryMatchesIndex(idx, path)) continue;
            anyIndexCovers = true;
            break;
        }
        if (!anyIndexCovers) return null;
        // Reads through the committed store directly, not through the
        // active PhaseDB.Transaction (which exposes no staged-read API) —
        // staged changes are not visible to any read until commit, matching
        // every other in-transaction read in this interpreter (a SET inside
        // a TRANSACTION block does not see its own uncommitted writes
        // either).
        try {
            return db.get(globalName, path);
        } catch (IOException e) {
            throw new MRuntimeException("<IO ERROR> " + e.getMessage(), e);
        }
    }

    private void maintainIndexes(
        String globalName,
        SubscriptPath path,
        String value
    ) {
        for (Map.Entry<String, IndexInfo> e : indexes.entrySet()) {
            String indexName = e.getKey();
            IndexInfo idx = e.getValue();
            if (!idx.globalName.equals(globalName)) continue;
            if (!"READY".equals(idx.status)) continue; // building/corrupt indexes are not maintained until rebuilt
            if (!entryMatchesIndex(idx, path)) continue;
            SubscriptPath idxPath = indexEntryPath(idx, path, value);
            try {
                if (!txStack.isEmpty()) {
                    txStack.peek().set(idx.indexGlobal(indexName), idxPath, "");
                } else {
                    try (PhaseDB.Transaction tx = db.beginTransaction()) {
                        tx.set(idx.indexGlobal(indexName), idxPath, "");
                        tx.commit();
                    }
                }
            } catch (IOException ex) {
                throw new MRuntimeException(
                    "<IO ERROR> index maintenance: " + ex.getMessage(),
                    ex
                );
            }
        }
    }

    /**
     * Maintain secondary indexes for a global KILL (§11.2). Called from
     * {@code killOne()} after a successful removal, with the pre-removal
     * value already read by the caller — {@code KILL} has nothing else to
     * derive the removed index entry's value from, since the primary data
     * is already gone by the time this runs.
     */
    private void removeIndexes(
        String globalName,
        SubscriptPath path,
        String oldValue
    ) {
        for (Map.Entry<String, IndexInfo> e : indexes.entrySet()) {
            String indexName = e.getKey();
            IndexInfo idx = e.getValue();
            if (!idx.globalName.equals(globalName)) continue;
            if (!"READY".equals(idx.status)) continue;
            if (!entryMatchesIndex(idx, path)) continue;
            SubscriptPath idxPath = indexEntryPath(idx, path, oldValue);
            try {
                if (!txStack.isEmpty()) {
                    txStack
                        .peek()
                        .killSubtree(idx.indexGlobal(indexName), idxPath);
                } else {
                    try (PhaseDB.Transaction tx = db.beginTransaction()) {
                        tx.killSubtree(idx.indexGlobal(indexName), idxPath);
                        tx.commit();
                    }
                }
            } catch (IOException ex) {
                throw new MRuntimeException(
                    "<IO ERROR> index maintenance: " + ex.getMessage(),
                    ex
                );
            }
        }
    }

    /**
     * {@code $INDEXLOOKUP(indexName, value)} (design doc §11.7): returns a
     * comma-separated list of primary keys stored under {@code
     * ^_IDX_<indexName>(value, primaryKey...)}. Signals {@code
     * <INDEX-BUILD-FAILED>} (§11.6) rather than silently answering from an
     * incomplete index if the index is not {@code READY} (either still
     * {@code BUILDING} or already known {@code CORRUPT}).
     */
    private String evalIndexLookup(List<Expr> args) throws IOException {
        String indexName = eval(args.get(0));
        String value = eval(args.get(1));
        IndexInfo info = indexes.get(indexName);
        if (info == null) throw new MRuntimeException(
            "<INDEX> no such index: " + indexName
        );
        if (!"READY".equals(info.status)) {
            Map<String, String> fields = new java.util.LinkedHashMap<>();
            fields.put("indexName", indexName);
            fields.put("globalName", info.globalName);
            fields.put(
                "reason",
                "index status is " + info.status + ", not READY"
            );
            fields.put("lastPath", "");
            throw signal("INDEX-BUILD-FAILED", fields);
        }

        com.phase.db.model.Subscript valueSub = com.phase.db.model.Subscript.of(
            value
        );
        SubscriptPath prefix = SubscriptPath.of(valueSub);
        SubscriptPath upperBound = prefix.subtreeUpperBound();
        String indexGlobal = info.indexGlobal(indexName);

        List<String> keys = new ArrayList<>();
        SubscriptPath cursor = prefix;
        while (true) {
            List<Map.Entry<SubscriptPath, String>> batch = db.scanLive(
                indexGlobal,
                cursor,
                500
            );
            if (batch.isEmpty()) break;
            boolean pastSubtree = false;
            for (Map.Entry<SubscriptPath, String> e : batch) {
                SubscriptPath p = e.getKey();
                if (p.compareTo(upperBound) >= 0) {
                    pastSubtree = true;
                    break;
                }
                cursor = p;
                if (!prefix.isStrictAncestorOf(p)) continue;
                List<com.phase.db.model.Subscript> tail = p
                    .segments()
                    .subList(prefix.depth(), p.segments().size());
                if (tail.size() == 1) {
                    keys.add(tail.get(0).asString());
                } else {
                    StringBuilder sb = new StringBuilder();
                    for (int i = 0; i < tail.size(); i++) {
                        if (i > 0) sb.append('.');
                        sb.append(tail.get(i).asString());
                    }
                    keys.add(sb.toString());
                }
            }
            if (pastSubtree || batch.size() < 500) break;
        }
        return String.join(",", keys);
    }

    // -----------------------------------------------------------------------
    // Expression evaluation
    // -----------------------------------------------------------------------

    public String eval(Expr e) {
        // A numeric literal's VALUE is its own source spelling, exactly as
        // typed — M does not normalize literals at the point of evaluation.
        // This matters concretely: 1=1.0 must be FALSE (string comparison,
        // since "1.0" isn't canonical — see MValue.numEqualsOrStringEquals),
        // which only works if the literal "1.0" still reads back as the
        // string "1.0" here, not as a pre-canonicalized "1". Canonicalization
        // is something M applies at specific points the language defines
        // (subscript classification, arithmetic RESULTS via MValue.canonical
        // in add/sub/mul/etc.) — reading a literal is not one of those
        // points. Tokenizer.readNumber's grammar (digits, optional single
        // '.', digits) already guarantees this text is valid M number
        // syntax, so no BigDecimal round-trip is needed just to "read" it.
        if (e instanceof Expr.NumberLit n) return n.text();
        if (e instanceof Expr.StringLit s) return s.text();
        if (e instanceof Expr.LocalRef r) return readLocal(r);
        if (e instanceof Expr.LocalIndex idx) return readLocalIndex(idx);
        if (e instanceof Expr.GlobalRef g) return evalGlobalRef(g);
        if (e instanceof Expr.RefTarget rt) return eval(resolveRefTarget(rt));
        if (e instanceof Expr.ClosureLit cl) return evalClosureLit(cl);
        if (e instanceof Expr.IfExpr ie) return evalIfExpr(ie);
        if (e instanceof Expr.MacroCall mc) return evalMacroCall(mc);
        if (e instanceof Expr.PathQuery q) return evalPathQuery(q);
        if (e instanceof Expr.IntrinsicCall c) return evalIntrinsicCall(c);
        if (e instanceof Expr.IntrinsicVar v) return evalIntrinsicVar(v);
        if (e instanceof Expr.Unary u) return evalUnary(u);
        if (e instanceof Expr.Not n) return MValue.bool(
            !MValue.truthy(eval(n.operand()))
        );
        if (e instanceof Expr.Binary b) return evalBinary(b);
        if (e instanceof Expr.Group g) return eval(g.inner());
        if (e instanceof Expr.Indirect) throw new MRuntimeException(
            "<NOTIMPL> @indirection is not evaluated yet (design doc §1.3)"
        );
        if (e instanceof Expr.VectorLiteral v) return evalVectorLiteral(v);
        if (e instanceof Expr.Call c) return evalCall(c);
        throw new MRuntimeException("<INTERNAL> unknown expression node: " + e);
    }

    /**
     * {@code CALL tag(args...)} in ordinary expression position (design doc
     * §4.2) — yields only the FIRST value the callee returned; see {@link
     * Expr.Call}'s doc for why a full multi-value result is only available
     * via {@link #execCallAssign}'s destructuring, not here.
     */
    private String evalCall(Expr.Call c) {
        List<String> values = invokeCall(c.target(), c.args());
        return values.isEmpty() ? "" : values.get(0);
    }

    /**
     * {@code SET target,target,... = CALL tag(args...)} (§4.2) — unlike
     * plain expression-position {@code CALL}, every returned value is
     * required and fanned out positionally across {@code s.targets()};
     * an arity mismatch is a runtime error rather than silently padding or
     * truncating (§4.2: "failing loudly on a shape mismatch rather than
     * quietly guessing").
     */
    private boolean execCallAssign(Stmt.CallAssign s) {
        if (skippedByPostcondition(s.postcondition())) return true;
        List<String> values = invokeCall(s.call().target(), s.call().args());
        if (values.size() != s.targets().size()) {
            throw new MRuntimeException(
                "<SYNTAX> CALL returned " +
                    values.size() +
                    " value" +
                    (values.size() == 1 ? "" : "s") +
                    ", " +
                    s.targets().size() +
                    " target" +
                    (s.targets().size() == 1 ? "" : "s") +
                    " expected"
            );
        }
        for (int i = 0; i < s.targets().size(); i++) {
            assign(s.targets().get(i), values.get(i), null);
        }
        return true;
    }

    /**
     * Design doc §4.2's {@code CALL}: invoke {@code target} with {@code
     * args} bound per §4.3/§4.4 (exactly {@link #execDo}'s own binding
     * step — {@link #bindFormalParams}), run it via a bounded nested
     * {@link #loop(int)} that returns control here the moment this specific
     * call frame pops (a QUIT/RETURN inside the callee, or the callee
     * falling off the end of the routine with no explicit return at all),
     * and collect whatever {@link #pendingReturnValues} that produced.
     * Falls back to a single empty-string value if the callee never
     * executed QUIT/RETURN at all — mirroring bare QUIT's own "no value"
     * convention rather than treating "fell off the end" as an error.
     */
    private List<String> invokeCall(Stmt.Ref target, List<Expr.CallArg> args) {
        // Design doc §4.5: a bare-name CALL target may name a LOCAL holding
        // a value-snapshot closure rather than an actual routine tag —
        // checked first, since a closure-holding local always wins over a
        // same-named real tag (there is no way to intentionally shadow one
        // with the other, so this order is the only sensible one).
        ClosureValue closure = closureIfAny(target);
        Stmt.Ref effectiveTarget = closure != null ? closure.target() : target;
        ResolvedRef resolved = resolveRefFull(effectiveTarget);
        int savedPcLine = pcLine;
        int savedPcStmt = pcStmt;
        callStack.push(
            new Frame(savedPcLine, savedPcStmt, true, BlockKind.NONE)
        );
        env.pushFrame();
        bindFormalParams(resolved.tagKey(), args);
        if (closure != null) {
            for (Stmt.FieldInit capture : closure.captures()) {
                env.set(capture.field(), eval(capture.value()));
            }
        }
        int frameDepthAtEntry = callStack.size();
        pcLine = resolved.line();
        pcStmt = 0;
        pendingReturnValues = null;
        loop(frameDepthAtEntry);
        List<String> values = pendingReturnValues;
        pendingReturnValues = null;
        // pcLine/pcStmt are already restored to (savedPcLine, savedPcStmt) by
        // whichever QUIT/RETURN (or fell-off-the-end pop) closed this call's
        // own Frame — see doReturn/loop(int)'s doc — so nothing further to
        // reposition here; eval()'s caller resumes evaluating the rest of
        // the expression exactly where it left off.
        return values == null ? List.of("") : values;
    }

    /**
     * Bare local read (§3.6's second row): {@code Environment.get} still
     * throws its own {@code MRuntimeException} directly on undefined — that
     * class has no knowledge of {@link Interpreter}'s handler stack, nor
     * should it (a lower storage-adjacent layer reaching up into
     * interpreter control flow would be a real layering violation). This
     * method is the seam: it lets {@code Environment}'s exception through
     * completely unchanged when nothing is listening (so every existing
     * undefined-variable code path, including {@code $GET}'s own swallow-
     * and-default logic, behaves exactly as before), and re-raises as a
     * proper {@code SIGNAL <UNDEFINED>(name, path)} only when some
     * enclosing block actually declared a {@code HANDLE}/{@code CATCH} for
     * it — cheap to check ({@code handlerStack.isEmpty()}) and avoids
     * paying the signal-dispatch machinery's cost on the overwhelmingly
     * common path where no one is handling anything.
     */
    private String readLocal(Expr.LocalRef r) {
        JoinRef rb = refBindingOf(r.name());
        if (rb != null) {
            try {
                String v = db.get(rb.globalName(), rb.path());
                if (v == null) throw undefinedGlobal(rb.globalName(), rb.path());
                return v;
            } catch (IOException ex) {
                throw new MRuntimeException("<IO ERROR> " + ex.getMessage(), ex);
            }
        }
        if (handlerStack.isEmpty()) return env.get(r.name());
        try {
            return env.get(r.name());
        } catch (MRuntimeException ex) {
            throw signal("UNDEFINED", Map.of("name", r.name(), "path", ""));
        }
    }

    private String readLocalIndex(Expr.LocalIndex idx) {
        JoinRef rb = refBindingOf(idx.name(), idx.subscripts());
        if (rb != null) {
            try {
                String v = db.get(rb.globalName(), rb.path());
                if (v == null) throw undefinedGlobal(rb.globalName(), rb.path());
                return v;
            } catch (IOException ex) {
                throw new MRuntimeException("<IO ERROR> " + ex.getMessage(), ex);
            }
        }
        if (handlerStack.isEmpty()) return env.get(
            idx.name(),
            pathOf(idx.subscripts())
        );
        try {
            return env.get(idx.name(), pathOf(idx.subscripts()));
        } catch (MRuntimeException ex) {
            throw signal(
                "UNDEFINED",
                Map.of(
                    "name",
                    idx.name(),
                    "path",
                    pathOf(idx.subscripts()).toString()
                )
            );
        }
    }

    private String evalVectorLiteral(Expr.VectorLiteral v) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < v.components().size(); i++) {
            if (i > 0) sb.append(',');
            sb.append(eval(v.components().get(i)));
        }
        return sb.toString();
    }

    private String evalUnary(Expr.Unary u) {
        String v = eval(u.operand());
        return switch (u.op()) {
            case MINUS -> MValue.neg(v);
            case PLUS -> MValue.unaryPlus(v);
            default -> throw new MRuntimeException(
                "<INTERNAL> bad unary operator " + u.op()
            );
        };
    }

    private String evalBinary(Expr.Binary b) {
        String l = eval(b.left());
        String r = eval(b.right());
        return switch (b.op()) {
            case PLUS -> MValue.add(l, r);
            case MINUS -> MValue.sub(l, r);
            case STAR -> MValue.mul(l, r);
            case STARSTAR -> MValue.pow(l, r);
            case SLASH -> divOrSignal(l, r, MValue::div);
            case BACKSLASH -> divOrSignal(l, r, MValue::intDiv);
            case HASH -> divOrSignal(l, r, MValue::mod);
            case UNDERSCORE -> MValue.concat(l, r);
            case EQUAL -> MValue.numEqualsOrStringEquals(l, r);
            case LT -> MValue.lessThan(l, r);
            case GT -> MValue.greaterThan(l, r);
            case LBRACKET -> MValue.contains(l, r);
            case RBRACKET2 -> MValue.sortsAfter(l, r);
            case AMP -> MValue.and(l, r);
            case BANG -> MValue.or(l, r);
            case QUESTION -> MValue.matchesPattern(l, r);
            default -> throw new MRuntimeException(
                "<INTERNAL> bad binary operator " + b.op()
            );
        };
    }

    /**
     * §3.6: {@code <DIVIDE-BY-ZERO>} is "fatal by default (no sensible
     * built-in retry story), but catchable for routines that want to
     * substitute a sentinel value" — so unlike {@code <UNDEFINED>}'s
     * near-universal {@code $GET} escape hatch, this is still expected to
     * usually just halt; the conditional-signal seam here exists purely so
     * a {@code CATCH <DIVIDE-BY-ZERO>} clause can intercept it when a
     * routine explicitly opts in, not because the default behavior should
     * change in any way.
     */
    private String divOrSignal(
        String a,
        String b,
        java.util.function.BinaryOperator<String> op
    ) {
        if (handlerStack.isEmpty()) return op.apply(a, b);
        try {
            return op.apply(a, b);
        } catch (MRuntimeException ex) {
            throw signal("DIVIDE-BY-ZERO", Map.of("dividend", a, "divisor", b));
        }
    }

    // ---- Global reference eval (live and time-traveled) -------------------

    private String evalGlobalRef(Expr.GlobalRef g) {
        SubscriptPath path = pathOf(g.subscripts());
        try {
            if (g.asOf() == null) {
                String v = db.get(g.name(), path);
                if (v == null) throw undefinedGlobal(g.name(), path);
                return v;
            }
            String bracket = eval(g.asOf());
            AsOf asOf = classifyAsOf(bracket);
            String v = db.getAsOf(g.name(), path, asOf.tx, asOf.ts);
            if (v == null) throw undefinedGlobal(g.name(), path);
            return v;
        } catch (IOException ex) {
            throw new MRuntimeException("<IO ERROR> " + ex.getMessage(), ex);
        }
    }

    /** Same conditional-signal seam as {@link #readLocal}, for a global's undefined read (§3.6). */
    private RuntimeException undefinedGlobal(String name, SubscriptPath path) {
        if (handlerStack.isEmpty()) return new MRuntimeException(
            "<UNDEFINED VARIABLE> ^" + name + path
        );
        return signal(
            "UNDEFINED",
            Map.of("name", "^" + name, "path", path.toString())
        );
    }

    /** Dispatch a time-travel bracket's runtime value per design doc §2.2: numeric -> tx id, string -> timestamp. */
    private record AsOf(Long tx, Instant ts) {}

    private AsOf classifyAsOf(String bracketValue) {
        // "Numeric value" per §2.2 means the string is usable as a canonical
        // M number; we accept any string whose leading-numeric-prefix
        // coercion round-trips its whole length (i.e. it IS a number, not
        // "starts with digits then garbage") — a partial numeric prefix like
        // "50abc" is NOT a valid tx id, it's junk, so it falls through to
        // the timestamp branch and will simply fail ISO parsing loudly
        // rather than silently truncating to 50.
        if (isPlainNumber(bracketValue)) {
            return new AsOf(
                MValue.toBigDecimal(bracketValue).longValueExact(),
                null
            );
        }
        try {
            return new AsOf(
                null,
                Instant.parse(normalizeTimestamp(bracketValue))
            );
        } catch (DateTimeParseException ex) {
            throw new MRuntimeException(
                "<SYNTAX> time-travel bracket value is neither a number nor a parseable date/time: " +
                    bracketValue
            );
        }
    }

    private static boolean isPlainNumber(String s) {
        if (s == null || s.isEmpty()) return false;
        int i = 0,
            n = s.length();
        if (s.charAt(0) == '-') i = 1;
        if (i == n) return false;
        boolean sawDigit = false,
            sawDot = false;
        for (; i < n; i++) {
            char c = s.charAt(i);
            if (Character.isDigit(c)) sawDigit = true;
            else if (c == '.' && !sawDot) sawDot = true;
            else return false;
        }
        return sawDigit;
    }

    /** Accepts "2024-01-01 00:00:00" (design doc example) as well as strict ISO instant form. */
    private static String normalizeTimestamp(String s) {
        String t = s.trim();
        if (t.contains(" ") && !t.contains("T")) t = t.replace(" ", "T");
        if (!t.endsWith("Z") && t.contains("T")) t = t + "Z";
        return t;
    }

    // ---- Intrinsics -------------------------------------------------------

    private String evalIntrinsicVar(Expr.IntrinsicVar v) {
        return switch (v.name()) {
            case "TEST" -> lastTest;
            case "HOROLOG" -> mHorolog();
            case "JOB" -> String.valueOf(Thread.currentThread().threadId());
            // $TX — Phase-specific extension (not standard M76): the current/
            // last-committed transaction id, i.e. exactly the number
            // ^[tx]GLOBAL(...) time-travel syntax expects as its bracket
            // value. Without this there was no M-callable way to discover a
            // usable tx id at all — PhaseDB.currentTxId() existed at the Java
            // level but nothing surfaced it to M code, making time-travel
            // untestable from within M itself. Named $TX rather than
            // something TP-flavored like $TLEVEL specifically to avoid
            // colliding with that real M standard name, which means
            // something different (transaction NESTING depth, not a
            // transaction ID).
            case "TX" -> String.valueOf(db.currentTxId());
            default -> throw new MRuntimeException(
                "<UNDEFINED VARIABLE> $" + v.name() + " is not implemented"
            );
        };
    }

    private String evalIntrinsicCall(Expr.IntrinsicCall c) {
        try {
            return switch (c.name()) {
                case "DATA" -> String.valueOf(
                    evalData(requireArgs(c, 1).get(0))
                );
                case "ORDER" -> evalOrder(requireArgs(c, 1).get(0));
                case "GET" -> evalGet(c.args());
                case "LENGTH" -> String.valueOf(
                    eval(requireArgs(c, 1).get(0)).length()
                );
                case "EXTRACT" -> evalExtract(c.args());
                case "PIECE" -> evalPiece(c.args());
                case "INDEXLOOKUP" -> evalIndexLookup(requireArgs(c, 2));
                case "FMT" -> PicFormat.format(
                    eval(requireArgs(c, 2).get(1)),
                    eval(c.args().get(0))
                );
                case
                    "TEXT",
                    "TRANSLATE",
                    "JUSTIFY",
                    "SELECT" -> throw new MRuntimeException(
                    "<NOTIMPL> $" + c.name() + " is not yet implemented"
                );
                default -> throw new MRuntimeException(
                    "<UNDEFINED FUNCTION> $" + c.name() + " is not implemented"
                );
            };
        } catch (IOException ex) {
            throw new MRuntimeException("<IO ERROR> " + ex.getMessage(), ex);
        }
    }

    private List<Expr> requireArgs(Expr.IntrinsicCall c, int min) {
        if (c.args().size() < min) throw new MRuntimeException(
            "<SYNTAX> $" +
                c.name() +
                " requires at least " +
                min +
                " argument(s)"
        );
        return c.args();
    }

    /** {@code $DATA(target)} — works for both locals and globals, live or (bare form only — no time-travel $DATA in the 76 grammar) subscripted. */
    private int evalData(Expr target) throws IOException {
        if (target instanceof Expr.LocalRef r) {
            JoinRef rb = refBindingOf(r.name());
            if (rb != null) return db.data(rb.globalName(), rb.path());
            return env.data(r.name());
        }
        if (target instanceof Expr.LocalIndex idx) {
            JoinRef rb = refBindingOf(idx.name(), idx.subscripts());
            if (rb != null) return db.data(rb.globalName(), rb.path());
            return env.data(idx.name(), pathOf(idx.subscripts()));
        }
        if (target instanceof Expr.GlobalRef g) {
            SubscriptPath path = pathOf(g.subscripts());
            if (g.asOf() == null) return db.data(g.name(), path);
            AsOf asOf = classifyAsOf(eval(g.asOf()));
            return db.dataAsOf(g.name(), path, asOf.tx, asOf.ts);
        }
        throw new MRuntimeException(
            "<SYNTAX> $DATA argument must be a variable or global reference"
        );
    }

    /** {@code $ORDER(target)} — next sibling subscript, or "" (empty string, M convention) if none. */
    private String evalOrder(Expr target) {
        if (target instanceof Expr.LocalIndex idx) {
            JoinRef rb = refBindingOf(idx.name(), idx.subscripts());
            if (rb != null) {
                SubscriptPath next = db.order(rb.globalName(), rb.path());
                return next == null ? "" : next.last().asString();
            }
            SubscriptPath next = env.order(
                idx.name(),
                pathOf(idx.subscripts())
            );
            return next == null ? "" : next.last().asString();
        }
        if (target instanceof Expr.GlobalRef g) {
            if (g.asOf() != null) throw new MRuntimeException(
                "<NOTIMPL> time-traveled $ORDER is not yet implemented"
            );
            SubscriptPath next = db.order(g.name(), pathOf(g.subscripts()));
            return next == null ? "" : next.last().asString();
        }
        throw new MRuntimeException(
            "<SYNTAX> $ORDER argument must be a subscripted variable or global reference"
        );
    }

    /** {@code $GET(target)} / {@code $GET(target,default)} — safe read, never throws on undefined. */
    private String evalGet(List<Expr> args) throws IOException {
        if (args.isEmpty()) throw new MRuntimeException(
            "<SYNTAX> $GET requires at least 1 argument"
        );
        Expr target = args.get(0);
        String dflt = args.size() > 1 ? eval(args.get(1)) : "";
        try {
            if (target instanceof Expr.LocalRef r) {
                JoinRef rb = refBindingOf(r.name());
                if (rb != null) {
                    String v = db.get(rb.globalName(), rb.path());
                    return v != null ? v : dflt;
                }
                return env.isDefined(r.name()) ? env.get(r.name()) : dflt;
            }
            if (target instanceof Expr.LocalIndex idx) {
                JoinRef rb = refBindingOf(idx.name(), idx.subscripts());
                if (rb != null) {
                    String v = db.get(rb.globalName(), rb.path());
                    return v != null ? v : dflt;
                }
                SubscriptPath p = pathOf(idx.subscripts());
                return env.isDefined(idx.name(), p)
                    ? env.get(idx.name(), p)
                    : dflt;
            }
            if (target instanceof Expr.GlobalRef g) {
                SubscriptPath p = pathOf(g.subscripts());
                String v;
                if (g.asOf() == null) {
                    v = db.get(g.name(), p);
                } else {
                    AsOf asOf = classifyAsOf(eval(g.asOf()));
                    v = db.getAsOf(g.name(), p, asOf.tx, asOf.ts);
                }
                return v == null ? dflt : v;
            }
        } catch (MRuntimeException undefinedIsFine) {
            return dflt;
        }
        throw new MRuntimeException(
            "<SYNTAX> $GET argument must be a variable or global reference"
        );
    }

    private String evalExtract(List<Expr> args) {
        if (args.isEmpty()) throw new MRuntimeException(
            "<SYNTAX> $EXTRACT requires at least 1 argument"
        );
        String s = eval(args.get(0));
        int start =
            args.size() > 1
                ? MValue.toBigDecimal(eval(args.get(1))).intValue()
                : 1;
        int end =
            args.size() > 2
                ? MValue.toBigDecimal(eval(args.get(2))).intValue()
                : start;
        int len = s.length();
        int from = Math.max(1, start);
        int to = Math.min(len, end);
        if (from > to || from > len) return "";
        return s.substring(from - 1, to); // M is 1-indexed, inclusive
    }

    private String evalPiece(List<Expr> args) {
        if (args.size() < 2) throw new MRuntimeException(
            "<SYNTAX> $PIECE requires at least 2 arguments"
        );
        String s = eval(args.get(0));
        String delim = eval(args.get(1));
        int which =
            args.size() > 2
                ? MValue.toBigDecimal(eval(args.get(2))).intValue()
                : 1;
        if (delim.isEmpty()) return which == 1 ? s : "";
        String[] parts = s.split(java.util.regex.Pattern.quote(delim), -1);
        if (which < 1 || which > parts.length) return "";
        return parts[which - 1];
    }

    private static String mHorolog() {
        // $HOROLOG: "days-since-M-epoch,seconds-since-midnight" — M epoch is
        // 1840-12-31. Minimal, correct-enough implementation; not wired to
        // any locale/timezone configuration since the 76 baseline doesn't
        // specify one beyond "local time."
        java.time.LocalDateTime now = java.time.LocalDateTime.now();
        java.time.LocalDate epoch = java.time.LocalDate.of(1840, 12, 31);
        long days = java.time.temporal.ChronoUnit.DAYS.between(
            epoch,
            now.toLocalDate()
        );
        long secs = now.toLocalTime().toSecondOfDay();
        return days + "," + secs;
    }

    // -----------------------------------------------------------------------
    // Subscript path helper
    // -----------------------------------------------------------------------

    private SubscriptPath pathOf(List<Expr> subscriptExprs) {
        if (subscriptExprs.isEmpty()) return SubscriptPath.ROOT;
        List<Subscript> segs = new ArrayList<>(subscriptExprs.size());
        for (Expr e : subscriptExprs) segs.add(Subscript.of(eval(e)));
        return SubscriptPath.of(segs);
    }

    /**
     * A resolved (globalName, path) pair — what a ref-bound local name
     * redirects to, combining {@link Environment#refBoundPrefix} with
     * whatever extra subscripts the reference site itself supplies (e.g.
     * {@code customer("NAME")}'s {@code "NAME"} appended onto the JOIN's
     * own bound prefix). Every {@code LocalRef}/{@code LocalIndex} touch
     * point in this class checks {@link #refBindingOf} first and, if
     * non-null, redirects to the equivalent {@code PhaseDB}/{@code
     * Expr.GlobalRef} operation instead of touching {@code Environment}'s
     * ordinary local storage at all — this is the one place that
     * combination logic lives, rather than each of the ~20 call sites
     * reimplementing "is this name ref-bound, and if so what's the full
     * path" independently.
     */
    private record JoinRef(String globalName, SubscriptPath path) {}

    /** Returns the resolved global reference for {@code name}+{@code extraSubscripts} if it's ref-bound, or null if {@code name} is an ordinary local. */
    private JoinRef refBindingOf(String name, List<Expr> extraSubscriptExprs) {
        if (!env.isRefBound(name)) return null;
        String globalName = env.refBoundGlobal(name);
        SubscriptPath prefix = env.refBoundPrefix(name);
        if (extraSubscriptExprs.isEmpty()) return new JoinRef(globalName, prefix);
        List<Subscript> segs = new ArrayList<>(prefix.segments());
        for (Expr e : extraSubscriptExprs) segs.add(Subscript.of(eval(e)));
        return new JoinRef(globalName, SubscriptPath.of(segs));
    }

    /** Convenience overload for a bare (unsubscripted) reference to a possibly ref-bound name. */
    private JoinRef refBindingOf(String name) {
        return refBindingOf(name, List.of());
    }

    // -----------------------------------------------------------------------
    // REF(...) dynamic reference construction (design doc §9.2)
    // -----------------------------------------------------------------------

    /**
     * Resolves a {@link Expr.RefTarget} into the exact same {@link
     * Expr.GlobalRef}/{@link Expr.LocalRef}/{@link Expr.LocalIndex} shape
     * an ordinary, statically-written reference would produce, so every
     * caller ({@link #assign}, {@link #eval}, {@link #killOne}) can simply
     * recurse into its own already-existing handling for that shape — no
     * read, write, or index-maintenance logic is duplicated for this
     * indirection. {@code name} and every subscript are evaluated exactly
     * once, here, then re-wrapped as {@link Expr.StringLit}s so the
     * downstream {@code pathOf}/{@code assign} machinery evaluates each of
     * them a second time only trivially (a literal echoing itself back).
     */
    private Expr resolveRefTarget(Expr.RefTarget rt) {
        String name = eval(rt.name());
        List<Expr> subs = new ArrayList<>(rt.subscripts().size());
        for (Expr s : rt.subscripts()) subs.add(new Expr.StringLit(eval(s)));
        if (name.startsWith("^")) {
            return new Expr.GlobalRef(name.substring(1), subs, null);
        }
        return subs.isEmpty()
            ? new Expr.LocalRef(name)
            : new Expr.LocalIndex(name, subs);
    }

    // -----------------------------------------------------------------------
    // Value-snapshot closures (design doc §4.5)
    // -----------------------------------------------------------------------

    /**
     * Sentinel prefix marking a plain string value as a closure, mirroring
     * the existing {@code "\u0000BLOB:"} pointer-encoding convention
     * ({@code PhaseDB.readBlob}) rather than inventing a new kind of
     * reserved-prefix scheme: a leading NUL byte is not producible by any
     * ordinary Phase literal or arithmetic result, so it is safe to treat
     * as an unambiguous "this string is not ordinary data" marker.
     */
    private static final String CLOSURE_PREFIX = "\u0000CLOSURE:";
    private static final char CLOSURE_FIELD_SEP = '\u0001';
    private static final char CLOSURE_PAIR_SEP = '\u0002';

    /**
     * {@code CLOSURE tag[(...)] CAPTURING name=expr, ...} (§4.5): evaluates
     * every capture expression exactly once, right now, and encodes the
     * result — tag/routine plus each captured name/value pair — into a
     * single opaque string, so the closure can be stored in an ordinary
     * local like any other Phase value and later recognized by {@link
     * #closureIfAny} when that local is used as a {@code CALL} target.
     */
    private String evalClosureLit(Expr.ClosureLit cl) {
        StringBuilder sb = new StringBuilder(CLOSURE_PREFIX);
        sb.append(cl.target().tag() == null ? "" : cl.target().tag());
        sb.append('^');
        sb.append(cl.target().routine() == null ? "" : cl.target().routine());
        sb.append('\u0000');
        for (int i = 0; i < cl.captures().size(); i++) {
            Stmt.FieldInit capture = cl.captures().get(i);
            if (i > 0) sb.append(CLOSURE_PAIR_SEP);
            sb.append(capture.field());
            sb.append(CLOSURE_FIELD_SEP);
            sb.append(eval(capture.value()));
        }
        return sb.toString();
    }

    /** A decoded value-snapshot closure: the tag it invokes, plus its frozen captured bindings. */
    private record ClosureValue(
        Stmt.Ref target,
        List<Stmt.FieldInit> captures
    ) {}

    /**
     * If {@code target} is a bare name (no {@code ^routine}) currently
     * bound to a closure-encoded local, decodes and returns it; otherwise
     * returns {@code null} (an ordinary tag-name {@code CALL}/{@code DO},
     * the overwhelmingly common case, pays only one cheap {@code
     * env.isDefined} check). A closure-holding local always takes
     * precedence over a same-named real tag, since there is no syntax to
     * disambiguate the two at the call site.
     */
    private ClosureValue closureIfAny(Stmt.Ref target) {
        if (target.routine() != null || target.tag() == null) return null;
        if (!env.isDefined(target.tag())) return null;
        String value = env.get(target.tag());
        if (!value.startsWith(CLOSURE_PREFIX)) return null;
        String rest = value.substring(CLOSURE_PREFIX.length());
        int nul = rest.indexOf('\u0000');
        String head = nul < 0 ? rest : rest.substring(0, nul);
        String fieldsPart = nul < 0 ? "" : rest.substring(nul + 1);
        int caret = head.indexOf('^');
        String tag = caret < 0 ? head : head.substring(0, caret);
        String routine =
            caret < 0 || caret == head.length() - 1
                ? null
                : head.substring(caret + 1);
        if (tag.isEmpty()) tag = null;
        List<Stmt.FieldInit> captures = new ArrayList<>();
        if (!fieldsPart.isEmpty()) {
            for (String pair : fieldsPart.split(
                String.valueOf(CLOSURE_PAIR_SEP),
                -1
            )) {
                int sep = pair.indexOf(CLOSURE_FIELD_SEP);
                if (sep < 0) continue;
                String name = pair.substring(0, sep);
                String val = pair.substring(sep + 1);
                captures.add(new Stmt.FieldInit(name, new Expr.StringLit(val)));
            }
        }
        return new ClosureValue(new Stmt.Ref(tag, routine), captures);
    }
}
