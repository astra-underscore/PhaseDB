package com.phase.db.lang;

import com.phase.db.PhaseDB;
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

    private static final class Frame {
        final int returnLine;      // line index to resume at after QUIT
        final int returnStmt;      // statement index within that line to resume at
        final boolean expectsValue; // true for tag-call DO(...)/future extrinsic-style entry
        Frame(int returnLine, int returnStmt, boolean expectsValue) {
            this.returnLine = returnLine;
            this.returnStmt = returnStmt;
            this.expectsValue = expectsValue;
        }
    }

    /** Thrown internally to unwind to the enclosing FOR/frame boundary on QUIT; never escapes {@link #run}. */
    private static final class QuitSignal extends RuntimeException {
        final String value; // null for a valueless QUIT
        QuitSignal(String value) { super(null, null, false, false); this.value = value; }
    }

    /** Marks the interpreter halted (natural fall-off-end-of-routine, or explicit top-level QUIT). */
    private static final class HaltSignal extends RuntimeException {
        HaltSignal() { super(null, null, false, false); }
    }

    private final PhaseDB db;
    private final Environment env = new Environment();
    private final Deque<Frame> callStack = new ArrayDeque<>();
    private final Deque<PhaseDB.Transaction> txStack = new ArrayDeque<>();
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
        final String var;             // control variable name, or null for argumentless FOR
        final java.math.BigDecimal increment, stop; // null if not specified
        ForState(int line, int stmtAfterFor, String var, java.math.BigDecimal increment, java.math.BigDecimal stop) {
            this.line = line; this.stmtAfterFor = stmtAfterFor; this.var = var;
            this.increment = increment; this.stop = stop;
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
    }

    public String output() { return output.toString(); }
    public Environment environment() { return env; }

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
        if (idx == null) throw new MRuntimeException("<UNDEFINED LABEL> " + tag);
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
        try {
            loop();
        } catch (HaltSignal halt) {
            // normal termination
        }
    }

    // -----------------------------------------------------------------------
    // Fetch-execute loop
    // -----------------------------------------------------------------------

    private void loop() {
        while (true) {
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
            boolean fellThroughToNextStatement = execute(stmt, line);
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
        pcLine++;
        pcStmt = 0;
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
        if (stmt instanceof Stmt.New s) return execNew(s);
        if (stmt instanceof Stmt.Lock s) return execLock(s);
        if (stmt instanceof Stmt.Transaction s) return execTransaction(s);
        if (stmt instanceof Stmt.EndTransaction s) return execEndTransaction(s);
        if (stmt instanceof Stmt.Namespace) return true; // compile-time directive, no-op at runtime
        if (stmt instanceof Stmt.Unsupported s) {
            throw new MRuntimeException("<NOTIMPL> command not yet supported: " + s.commandWord());
        }
        throw new MRuntimeException("<INTERNAL> unknown statement node: " + stmt);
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
            Long expecting = t.expecting() != null ? classifyAsOf(eval(t.expecting())).tx() : null;
            assign(t.target(), value, expecting);
        }
        return true;
    }

    private void assign(Expr target, String value, Long expectedTx) {
        if (target instanceof Expr.LocalRef r) {
            env.set(r.name(), value);
        } else if (target instanceof Expr.LocalIndex idx) {
            env.set(idx.name(), pathOf(idx.subscripts()), value);
        } else if (target instanceof Expr.GlobalRef g) {
            if (g.asOf() != null) throw new MRuntimeException("<SET ON READONLY> time-traveled global reference is read-only (design doc §2.3)");
            try {
                if (!txStack.isEmpty()) {
                    if (expectedTx != null) txStack.peek().set(g.name(), pathOf(g.subscripts()), value, expectedTx);
                    else txStack.peek().set(g.name(), pathOf(g.subscripts()), value);
                } else {
                    if (expectedTx != null) db.set(g.name(), pathOf(g.subscripts()), value, expectedTx);
                    else db.set(g.name(), pathOf(g.subscripts()), value);
                }
            } catch (IOException e) {
                throw new MRuntimeException("<IO ERROR> " + e.getMessage(), e);
            }
        } else {
            throw new MRuntimeException("<SYNTAX> invalid SET target");
        }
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
        if (target instanceof Expr.LocalRef r) {
            env.kill(r.name());
        } else if (target instanceof Expr.LocalIndex idx) {
            env.killSubtree(idx.name(), pathOf(idx.subscripts()));
        } else if (target instanceof Expr.GlobalRef g) {
            SubscriptPath path = pathOf(g.subscripts());
            try {
                if (!txStack.isEmpty()) {
                    txStack.peek().killSubtree(g.name(), path);
                } else {
                    db.killSubtree(g.name(), path); // KILL always takes node+descendants for globals (Stmt.Kill doc)
                }
            } catch (IOException e) {
                throw new MRuntimeException("<IO ERROR> " + e.getMessage(), e);
            }
        } else {
            throw new MRuntimeException("<SYNTAX> invalid KILL target");
        }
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
            }
        }
        return true;
    }

    // ---- IF / ELSE -------------------------------------------------------

    private boolean execIf(Stmt.If s, Stmt.Line line) {
        if (skippedByPostcondition(s.postcondition())) return true;
        boolean result = true;
        for (Expr c : s.conditions()) {
            if (!MValue.truthy(eval(c))) { result = false; break; }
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
            while (next < line.statements().size() && !(line.statements().get(next) instanceof Stmt.Else)) {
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

    // ---- FOR -----------------------------------------------------------

    private boolean execFor(Stmt.For s, Stmt.Line line) {
        if (skippedByPostcondition(s.postcondition())) return true;
        String varName = (s.var() instanceof Expr.LocalRef r) ? r.name()
            : (s.var() instanceof Expr.LocalIndex li) ? li.name() : null;

        if (s.var() == null) {
            // Argumentless FOR: infinite loop, no control variable.
            forStack.push(new ForState(pcLine, pcStmt + 1, null, null, null));
            return true;
        }

        java.math.BigDecimal start = MValue.toBigDecimal(eval(s.start()));
        assign(s.var(), MValue.canonical(start), null);

        java.math.BigDecimal increment = s.increment() != null ? MValue.toBigDecimal(eval(s.increment())) : null;
        java.math.BigDecimal stop = s.stop() != null ? MValue.toBigDecimal(eval(s.stop())) : null;

        if (increment == null) {
            // FOR X=start with no ':increment' — runs the body exactly once at
            // this value (Stmt.For class doc). No ForState pushed: nothing to loop back to.
            return true;
        }
        forStack.push(new ForState(pcLine, pcStmt + 1, varName, increment, stop));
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
        String cur = env.isDefined(fs.var) ? env.get(fs.var) : "0";
        java.math.BigDecimal next = MValue.toBigDecimal(cur).add(fs.increment);
        if (fs.stop != null) {
            boolean continueLoop = fs.increment.signum() >= 0
                ? next.compareTo(fs.stop) <= 0
                : next.compareTo(fs.stop) >= 0;
            if (!continueLoop) return false; // terminate: pop and fall through
        }
        env.set(fs.var, MValue.canonical(next));
        pcLine = fs.line;
        pcStmt = fs.stmtAfterFor;
        return true;
    }

    // ---- DO / GOTO -----------------------------------------------------

    private boolean execDo(Stmt.Do s) {
        if (skippedByPostcondition(s.postcondition())) return true;
        if (s.target() == null) {
            // Bare DO: open an implicit block.
            callStack.push(new Frame(pcLine, pcStmt + 1, false));
            env.pushFrame();
            pcLine = pcLine + 1;
            pcStmt = 0;
            return false;
        }
        int targetLine = resolveRef(s.target());
        // Bind positional args into the callee's locals BEFORE pushing the
        // frame's NEW-scope boundary, so the callee sees them as ordinary
        // locals (76 baseline: by-value positional binding only — see Stmt.Do doc).
        // NOTE: 76 has no formal parameter *names* in the routine source at
        // this layer (that'd need routine-signature metadata this AST
        // doesn't model yet) — args are evaluated for their side effects and
        // ignored positionally until a signature mechanism exists. Flag
        // rather than silently drop: if args were passed but there's nowhere
        // to bind them, that's surprising, so we still evaluate them (for
        // side effects like function-like macros later) but do not error.
        for (Expr a : s.args()) eval(a);

        callStack.push(new Frame(pcLine, pcStmt + 1, false));
        env.pushFrame();
        pcLine = targetLine;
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
        Stmt.Routine target = routine;
        if (ref.routine() != null && !ref.routine().equals(routine.name())) {
            if (routineLoader == null) {
                throw new MRuntimeException("<UNDEFINED ROUTINE> cross-routine reference to "
                    + ref.routine() + " but no RoutineLoader is configured");
            }
            target = routineLoader.load(ref.routine());
            if (target == null) throw new MRuntimeException("<UNDEFINED ROUTINE> " + ref.routine());
            // Cross-routine jump: swap the active routine. (Return via QUIT
            // still works because Frame stores a line/stmt index, not a
            // routine reference — a real implementation would need to store
            // the routine too for correctness on return; flagged as a
            // simplification since this interpreter is currently single-
            // routine-primary, per class doc.)
            this.routine = target;
        }
        if (ref.tag() == null) return 0; // bare ^ROUTINE: entry at first line
        Integer idx = null;
        if (target.namespace() != null && !ref.tag().contains(".")) {
            idx = target.tags().get(target.namespace() + "." + ref.tag());
        }
        if (idx == null) {
            idx = target.tags().get(ref.tag());
        }
        if (idx == null) throw new MRuntimeException("<UNDEFINED LABEL> " + ref.tag()
            + (ref.routine() != null ? "^" + ref.routine() : ""));
        return idx;
    }

    // ---- QUIT ------------------------------------------------------------

    private boolean execQuit(Stmt.Quit s) {
        if (skippedByPostcondition(s.postcondition())) return true;
        if (s.value() == null && !forStack.isEmpty() && forStack.peek().line == pcLine) {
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
            // forStack's new top and could incorrectly step a DIFFERENT,
            // outer FOR that also happens to govern this same line (nested
            // same-line FORs are legal M, if rare) instead of genuinely
            // exiting past the whole line the way a loop-breaking QUIT should.
            pcLine++;
            pcStmt = 0;
            return false;
        }
        String value = s.value() != null ? eval(s.value()) : null;
        doReturn(value);
        return false;
    }

    /** Pop the current frame and resume at its return point. If value is non-null, it's discarded unless a future extrinsic mechanism consumes it. */
    private void doReturn(String value) {
        if (callStack.isEmpty()) {
            throw new HaltSignal(); // QUIT at top level: halt the routine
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
            if (s.targets().isEmpty()) { db.unlockAll(); return true; }

            boolean allIncremental = s.targets().stream().allMatch(t -> t.mode() != Stmt.LockMode.EXCLUSIVE);
            Long timeoutMs = s.timeout() != null
                ? (Long) (MValue.toBigDecimal(eval(s.timeout())).longValue() * 1000L) : null;

            if (allIncremental) {
                for (Stmt.LockTarget t : s.targets()) {
                    SubscriptPath path = pathOf(t.ref().subscripts());
                    if (t.mode() == Stmt.LockMode.INCREMENT) db.lockIncrement(t.ref().name(), path, timeoutMs);
                    else db.lockDecrement(t.ref().name(), path);
                }
            } else {
                List<Map.Entry<String, SubscriptPath>> paths = new ArrayList<>();
                for (Stmt.LockTarget t : s.targets()) paths.add(Map.entry(t.ref().name(), pathOf(t.ref().subscripts())));
                db.lockExclusive(paths, timeoutMs);
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new MRuntimeException("<INTERRUPTED> LOCK wait was interrupted", e);
        }
        return true;
    }

    // ---- TRANSACTION ---------------------------------------------------

    private boolean execTransaction(Stmt.Transaction s) {
        if (skippedByPostcondition(s.postcondition())) return true;
        txStack.push(db.beginTransaction());
        return true;
    }

    private boolean execEndTransaction(Stmt.EndTransaction s) {
        if (skippedByPostcondition(s.postcondition())) return true;
        if (txStack.isEmpty()) {
            throw new MRuntimeException("<NO TRANSACTION> END TRANSACTION with no active transaction");
        }
        PhaseDB.Transaction tx = txStack.pop();
        try {
            tx.commit();
            tx.close();
        } catch (IOException e) {
            throw new MRuntimeException("<IO ERROR> " + e.getMessage(), e);
        }
        return true;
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
        if (e instanceof Expr.LocalRef r) return env.get(r.name());
        if (e instanceof Expr.LocalIndex idx) return env.get(idx.name(), pathOf(idx.subscripts()));
        if (e instanceof Expr.GlobalRef g) return evalGlobalRef(g);
        if (e instanceof Expr.IntrinsicCall c) return evalIntrinsicCall(c);
        if (e instanceof Expr.IntrinsicVar v) return evalIntrinsicVar(v);
        if (e instanceof Expr.Unary u) return evalUnary(u);
        if (e instanceof Expr.Not n) return MValue.bool(!MValue.truthy(eval(n.operand())));
        if (e instanceof Expr.Binary b) return evalBinary(b);
        if (e instanceof Expr.Group g) return eval(g.inner());
        if (e instanceof Expr.Indirect) throw new MRuntimeException("<NOTIMPL> @indirection is not evaluated yet (design doc §1.3)");
        throw new MRuntimeException("<INTERNAL> unknown expression node: " + e);
    }

    private String evalUnary(Expr.Unary u) {
        String v = eval(u.operand());
        return switch (u.op()) {
            case MINUS -> MValue.neg(v);
            case PLUS  -> MValue.unaryPlus(v);
            default -> throw new MRuntimeException("<INTERNAL> bad unary operator " + u.op());
        };
    }

    private String evalBinary(Expr.Binary b) {
        String l = eval(b.left());
        String r = eval(b.right());
        return switch (b.op()) {
            case PLUS       -> MValue.add(l, r);
            case MINUS      -> MValue.sub(l, r);
            case STAR       -> MValue.mul(l, r);
            case STARSTAR   -> MValue.pow(l, r);
            case SLASH      -> MValue.div(l, r);
            case BACKSLASH  -> MValue.intDiv(l, r);
            case HASH       -> MValue.mod(l, r);
            case UNDERSCORE -> MValue.concat(l, r);
            case EQUAL      -> MValue.numEqualsOrStringEquals(l, r);
            case LT         -> MValue.lessThan(l, r);
            case GT         -> MValue.greaterThan(l, r);
            case LBRACKET   -> MValue.contains(l, r);
            case RBRACKET2  -> MValue.sortsAfter(l, r);
            case AMP        -> MValue.and(l, r);
            case BANG       -> MValue.or(l, r);
            case QUESTION   -> MValue.matchesPattern(l, r);
            default -> throw new MRuntimeException("<INTERNAL> bad binary operator " + b.op());
        };
    }

    // ---- Global reference eval (live and time-traveled) -------------------

    private String evalGlobalRef(Expr.GlobalRef g) {
        SubscriptPath path = pathOf(g.subscripts());
        try {
            if (g.asOf() == null) {
                String v = db.get(g.name(), path);
                if (v == null) throw new MRuntimeException("<UNDEFINED VARIABLE> ^" + g.name() + path);
                return v;
            }
            String bracket = eval(g.asOf());
            AsOf asOf = classifyAsOf(bracket);
            String v = db.getAsOf(g.name(), path, asOf.tx, asOf.ts);
            if (v == null) throw new MRuntimeException("<UNDEFINED VARIABLE> ^[" + bracket + "]" + g.name() + path);
            return v;
        } catch (IOException ex) {
            throw new MRuntimeException("<IO ERROR> " + ex.getMessage(), ex);
        }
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
            return new AsOf(MValue.toBigDecimal(bracketValue).longValueExact(), null);
        }
        try {
            return new AsOf(null, Instant.parse(normalizeTimestamp(bracketValue)));
        } catch (DateTimeParseException ex) {
            throw new MRuntimeException("<SYNTAX> time-travel bracket value is neither a number nor a parseable date/time: "
                + bracketValue);
        }
    }

    private static boolean isPlainNumber(String s) {
        if (s == null || s.isEmpty()) return false;
        int i = 0, n = s.length();
        if (s.charAt(0) == '-') i = 1;
        if (i == n) return false;
        boolean sawDigit = false, sawDot = false;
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
            default -> throw new MRuntimeException("<UNDEFINED VARIABLE> $" + v.name() + " is not implemented");
        };
    }

    private String evalIntrinsicCall(Expr.IntrinsicCall c) {
        try {
            return switch (c.name()) {
                case "DATA"  -> String.valueOf(evalData(requireArgs(c, 1).get(0)));
                case "ORDER" -> evalOrder(requireArgs(c, 1).get(0));
                case "GET"   -> evalGet(c.args());
                case "LENGTH" -> String.valueOf(eval(requireArgs(c, 1).get(0)).length());
                case "EXTRACT" -> evalExtract(c.args());
                case "PIECE"  -> evalPiece(c.args());
                case "TEXT", "TRANSLATE", "JUSTIFY", "SELECT" ->
                    throw new MRuntimeException("<NOTIMPL> $" + c.name() + " is not yet implemented");
                default -> throw new MRuntimeException("<UNDEFINED FUNCTION> $" + c.name() + " is not implemented");
            };
        } catch (IOException ex) {
            throw new MRuntimeException("<IO ERROR> " + ex.getMessage(), ex);
        }
    }

    private List<Expr> requireArgs(Expr.IntrinsicCall c, int min) {
        if (c.args().size() < min) throw new MRuntimeException("<SYNTAX> $" + c.name() + " requires at least " + min + " argument(s)");
        return c.args();
    }

    /** {@code $DATA(target)} — works for both locals and globals, live or (bare form only — no time-travel $DATA in the 76 grammar) subscripted. */
    private int evalData(Expr target) throws IOException {
        if (target instanceof Expr.LocalRef r) return env.data(r.name());
        if (target instanceof Expr.LocalIndex idx) return env.data(idx.name(), pathOf(idx.subscripts()));
        if (target instanceof Expr.GlobalRef g) {
            SubscriptPath path = pathOf(g.subscripts());
            if (g.asOf() == null) return db.data(g.name(), path);
            AsOf asOf = classifyAsOf(eval(g.asOf()));
            return db.dataAsOf(g.name(), path, asOf.tx, asOf.ts);
        }
        throw new MRuntimeException("<SYNTAX> $DATA argument must be a variable or global reference");
    }

    /** {@code $ORDER(target)} — next sibling subscript, or "" (empty string, M convention) if none. */
    private String evalOrder(Expr target) {
        if (target instanceof Expr.LocalIndex idx) {
            SubscriptPath next = env.order(idx.name(), pathOf(idx.subscripts()));
            return next == null ? "" : next.last().asString();
        }
        if (target instanceof Expr.GlobalRef g) {
            if (g.asOf() != null) throw new MRuntimeException("<NOTIMPL> time-traveled $ORDER is not yet implemented");
            SubscriptPath next = db.order(g.name(), pathOf(g.subscripts()));
            return next == null ? "" : next.last().asString();
        }
        throw new MRuntimeException("<SYNTAX> $ORDER argument must be a subscripted variable or global reference");
    }

    /** {@code $GET(target)} / {@code $GET(target,default)} — safe read, never throws on undefined. */
    private String evalGet(List<Expr> args) throws IOException {
        if (args.isEmpty()) throw new MRuntimeException("<SYNTAX> $GET requires at least 1 argument");
        Expr target = args.get(0);
        String dflt = args.size() > 1 ? eval(args.get(1)) : "";
        try {
            if (target instanceof Expr.LocalRef r) return env.isDefined(r.name()) ? env.get(r.name()) : dflt;
            if (target instanceof Expr.LocalIndex idx) {
                SubscriptPath p = pathOf(idx.subscripts());
                return env.isDefined(idx.name(), p) ? env.get(idx.name(), p) : dflt;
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
        throw new MRuntimeException("<SYNTAX> $GET argument must be a variable or global reference");
    }

    private String evalExtract(List<Expr> args) {
        if (args.isEmpty()) throw new MRuntimeException("<SYNTAX> $EXTRACT requires at least 1 argument");
        String s = eval(args.get(0));
        int start = args.size() > 1 ? MValue.toBigDecimal(eval(args.get(1))).intValue() : 1;
        int end = args.size() > 2 ? MValue.toBigDecimal(eval(args.get(2))).intValue() : start;
        int len = s.length();
        int from = Math.max(1, start);
        int to = Math.min(len, end);
        if (from > to || from > len) return "";
        return s.substring(from - 1, to); // M is 1-indexed, inclusive
    }

    private String evalPiece(List<Expr> args) {
        if (args.size() < 2) throw new MRuntimeException("<SYNTAX> $PIECE requires at least 2 arguments");
        String s = eval(args.get(0));
        String delim = eval(args.get(1));
        int which = args.size() > 2 ? MValue.toBigDecimal(eval(args.get(2))).intValue() : 1;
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
        long days = java.time.temporal.ChronoUnit.DAYS.between(epoch, now.toLocalDate());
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
}
