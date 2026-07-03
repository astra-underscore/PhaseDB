package com.phase.api;

import com.phase.db.PhaseDB;
import com.phase.db.lang.Expr;
import com.phase.db.lang.Interpreter;
import com.phase.db.lang.MRuntimeException;
import com.phase.db.lang.Parser;
import com.phase.db.lang.RoutineBuilder;
import com.phase.db.lang.Stmt;
import com.phase.db.lang.Token;
import com.phase.db.lang.Tokenizer;

import java.util.List;

/**
 * A REPL-equivalent session for the web console's command endpoint, modeled
 * directly on {@code com.phase.Repl.Session}'s chunk-submission pipeline —
 * parse the whole running session source fresh, run only the newly appended
 * tail, fall back to bare-expression evaluation (utop-style) on a parse or
 * not-yet-implemented error — but returning a {@link Result} instead of
 * writing ANSI text to a terminal.
 *
 * <p>One instance lives for the lifetime of the {@link ApiServer} it's
 * attached to, exactly as the REPL keeps one {@code Interpreter}/
 * {@code Environment} alive for its whole process: every command submitted
 * through the web console shares the same locals and tag table as every
 * other command in the same server run. This is a deliberate single shared
 * session, not one per HTTP request — {@code SET X=1} in one request and
 * {@code WRITE X} in the next behave the same way they would typed one
 * after another at the REPL prompt.
 *
 * <p>Not thread-safe on its own; every public method is {@code synchronized}
 * so concurrent requests against the same server serialize cleanly rather
 * than corrupting {@code sessionSource}/{@code linesSoFar} bookkeeping.
 */
public final class ConsoleSession {

    private static final String ROUTINE_NAME = "WEBCONSOLE";

    private final PhaseDB db;
    private StringBuilder output = new StringBuilder();
    private Interpreter interp;
    private StringBuilder sessionSource = new StringBuilder();
    private int linesSoFar = 0;

    public ConsoleSession(PhaseDB db) {
        this.db = db;
        this.interp = new Interpreter(db, output);
    }

    /**
     * One command's result. {@code output} is whatever {@code WRITE}
     * produced (possibly empty). {@code value} is set only when the input
     * was evaluated as a bare expression by the utop-style fallback (a
     * statement that doesn't itself write anything sets neither). {@code
     * error} is set on failure and is mutually exclusive with {@code value}
     * being present from a successful fallback eval.
     */
    public record Result(String output, String value, String error) {
        public boolean ok() { return error == null; }
    }

    /** Submit one chunk of Phase source (a single line, or a whole pasted script) to run next. */
    public synchronized Result submit(String chunk) {
        if (chunk == null) chunk = "";
        if (!chunk.isEmpty() && !chunk.endsWith("\n")) chunk = chunk + "\n";
        int chunkLineCount = (int) chunk.lines().count();
        int startLine = linesSoFar;
        String tentativeSource = sessionSource.toString() + chunk;
        try {
            Stmt.Routine routine = RoutineBuilder.build(ROUTINE_NAME, tentativeSource);
            interp.runFromLine(routine, startLine);
            sessionSource.append(chunk);
            linesSoFar += chunkLineCount;
            return new Result(drainOutput(), null, null);
        } catch (Parser.ParseException pe) {
            String pending = drainOutput();
            if (chunkLineCount == 1) {
                Result fallback = tryExpressionFallback(chunk);
                if (fallback != null) return merge(pending, fallback);
            }
            // Not committed: an invalid line must never permanently wedge the session.
            return new Result(pending, null, "<SYNTAX> " + pe.getMessage());
        } catch (MRuntimeException me) {
            // Whatever ran before the failure already produced real output — keep it either way.
            String pending = drainOutput();
            String msg = me.getMessage();
            boolean isUnsupportedStatement = msg != null &&
                msg.startsWith("<NOTIMPL> command not yet supported:");
            if (chunkLineCount == 1 && isUnsupportedStatement) {
                Result fallback = tryExpressionFallback(chunk);
                if (fallback != null) return merge(pending, fallback);
            }
            // A real (if failing) statement still commits, per real M semantics (Repl.Session.runChunk).
            sessionSource.append(chunk);
            linesSoFar += chunkLineCount;
            return new Result(pending, null, msg);
        } catch (RuntimeException re) {
            return new Result(drainOutput(), null, "<INTERNAL> " + re);
        }
    }

    /** Discards session locals/routine source, as the REPL's {@code .reset} does. Database contents untouched. */
    public synchronized void reset() {
        this.output = new StringBuilder();
        this.interp = new Interpreter(db, output);
        this.sessionSource = new StringBuilder();
        this.linesSoFar = 0;
    }

    /**
     * Utop-style fallback: if {@code chunk}, standing entirely on its own,
     * parses as one complete Phase expression, evaluate and return it
     * instead of the statement-pipeline error that led here. Returns
     * {@code null} if it isn't a standalone expression either, so the
     * caller shows the original statement-pipeline error.
     */
    private Result tryExpressionFallback(String chunk) {
        String text = chunk.strip();
        if (text.isEmpty()) return null;
        Expr expr;
        try {
            List<Token> toks = Tokenizer.tokenize(text);
            expr = Parser.parseExpression(toks);
        } catch (RuntimeException ex) {
            return null;
        }
        try {
            String value = interp.eval(expr);
            return new Result(drainOutput(), value, null);
        } catch (MRuntimeException me) {
            return new Result(drainOutput(), null, me.getMessage());
        }
    }

    private static Result merge(String pending, Result fallback) {
        if (pending.isEmpty()) return fallback;
        return new Result(pending + fallback.output(), fallback.value(), fallback.error());
    }

    private String drainOutput() {
        String s = output.toString();
        output.setLength(0);
        return s;
    }
}
