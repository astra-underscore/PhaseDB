import com.phase.db.PhaseDB;
import com.phase.db.lang.Interpreter;
import com.phase.db.lang.MRuntimeException;
import com.phase.db.lang.Parser;
import com.phase.db.lang.RoutineBuilder;
import com.phase.db.lang.Stmt;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.List;

/**
 * Phase M direct-mode REPL — the terminal front-end to PhaseDB/Interpreter.
 *
 * <h2>Model: "direct mode," same as real M</h2>
 * Each line you type is executed immediately against ONE persistent
 * {@link Interpreter} (and therefore one persistent {@link
 * com.phase.db.lang.Environment}) for the life of the REPL session — locals
 * you SET on one line are still there on the next, exactly like a real M
 * "programmer mode" prompt. Globals go straight through to {@code PhaseDB}
 * on disk, transactionally, one line at a time.
 *
 * <h2>One continuously-growing routine, not one routine per line</h2>
 * Earlier versions of this REPL wrapped each typed line as its OWN isolated
 * one-line {@code Stmt.Routine}. That broke {@code DO}/{@code GOTO} across
 * REPL input: a tag defined on one line lived in a routine object that no
 * later line's {@code DO} could ever see, since each line's routine had its
 * own separate {@code tags()} map. This version instead appends every line
 * you type to one running source buffer for the whole session, rebuilds the
 * WHOLE routine via {@link RoutineBuilder#build} on every new line (cheap
 * enough for interactive use), and runs ONLY the newly-appended tail via
 * {@link Interpreter#runFromLine} — so earlier lines' side effects don't
 * re-fire, but their tags stay resolvable for the rest of the session.
 *
 * <h2>Tags need column 0 — same convention as real M source files</h2>
 * Per {@link com.phase.db.lang.Parser}'s tag-check (a token only counts as a
 * tag if it starts at column 0 of its line) and per real M's own routine-
 * source convention: type a line starting immediately at column 0 to define
 * a tag (e.g. {@code SHOWX  NEW X}), and start every ordinary command line
 * with a leading space (e.g. {@code " WRITE X,!"}) the same way every line
 * in {@code SmokeTest.java}'s hand-written routine source does. This isn't
 * a REPL-only quirk — it's exactly how real M routine source files
 * distinguish a label from a command, and this REPL deliberately mirrors
 * that instead of inventing a different, REPL-only convention. Forgetting
 * the leading space on an ordinary line makes the first word look like a
 * tag attempt instead of a command — if the parser throws {@code <NOTIMPL>
 * command not yet supported: ...} on something that should obviously have
 * worked, check for a missing leading space first.
 *
 * <h2>Multi-line input: DO blocks</h2>
 * A line ending in a single trailing backslash {@code \} is treated as
 * "more input coming" and buffered — the whole buffered block is appended
 * to the session source as one chunk once a line WITHOUT a trailing
 * backslash is seen. This is a REPL-only convention; it is not new M syntax.
 */
public final class Repl {

    private static final String PROMPT      = "M> ";
    private static final String CONT_PROMPT = "..> ";

    public static void main(String[] args) throws Exception {
        String dbPath = args.length > 0 ? args[0] : "/tmp/phasem.db";
        System.out.println("Phase M direct-mode REPL");
        System.out.println("Database: " + dbPath);
        System.out.println("Type M commands directly. End a line with \\ to continue on the next line.");
        System.out.println("Ordinary lines need a LEADING SPACE (e.g. \" WRITE X,!\"); a line starting");
        System.out.println("at column 0 defines a tag/label, same as real M routine source — see class doc.");
        System.out.println("Special commands: .vars   .quit / .exit   .help");
        System.out.println();

        PhaseDB db = PhaseDB.open(dbPath);
        StringBuilder output = new StringBuilder();
        Interpreter interp = new Interpreter(db, output);

        // The whole session's source, accumulated line by line. Rebuilt into
        // a fresh Stmt.Routine on every new chunk so tags/DO/GOTO resolve
        // across the whole session, not just within one typed line — see
        // class doc.
        StringBuilder sessionSource = new StringBuilder();
        int linesSoFar = 0; // == the line index the NEXT appended chunk will start at

        BufferedReader in = new BufferedReader(new InputStreamReader(System.in, StandardCharsets.UTF_8));
        StringBuilder pending = new StringBuilder();
        boolean continuing = false;

        try {
            while (true) {
                System.out.print(continuing ? CONT_PROMPT : PROMPT);
                System.out.flush();
                String raw = in.readLine();
                if (raw == null) break; // EOF (Ctrl-D)

                String trimmedForCheck = raw.stripTrailing();
                boolean thisLineContinues = trimmedForCheck.endsWith("\\");
                String content = thisLineContinues
                        ? trimmedForCheck.substring(0, trimmedForCheck.length() - 1)
                        : raw;

                if (!continuing) {
                    String bare = content.strip();
                    if (bare.isEmpty()) continue;
                    if (handleReplCommand(bare, db)) continue;
                }

                pending.append(content).append("\n"); // NOT prepending a space — see class doc
                continuing = thisLineContinues;
                if (continuing) continue;

                String chunk = pending.toString();
                pending.setLength(0);

                int chunkLineCount = (int) chunk.lines().count();
                int startLine = linesSoFar;

                // Try the chunk against a TENTATIVE combined source first —
                // only commit it into sessionSource/linesSoFar if it actually
                // parses. A ParseException means the typed text was never
                // valid M at all, so it must NOT become a permanent part of
                // the session's routine: RoutineBuilder.build re-parses the
                // WHOLE accumulated sessionSource from scratch on every
                // future chunk (see class doc), so an uncommitted bad line
                // left in there would permanently block every later line too
                // — exactly the "REPL gets stuck after a typo" failure mode.
                // A runtime MRuntimeException is different and IS committed:
                // the line was valid syntax, it just failed at execution
                // time this run — same as real M, where a routine line that
                // errors still exists in the routine afterward.
                String tentativeSource = sessionSource.toString() + chunk;
                boolean parsedOk = runChunk(tentativeSource, startLine, interp, output);
                if (parsedOk) {
                    sessionSource.append(chunk);
                    linesSoFar += chunkLineCount;
                }
                // else: sessionSource/linesSoFar untouched — next line is
                // still relative to the last successfully-committed state.
            }
        } finally {
            db.close();
            System.out.println();
            System.out.println("Database closed. Bye.");
        }
    }

    /** Handles REPL-only dot-commands. Returns true if the line was consumed as such a command. */
    private static boolean handleReplCommand(String bare, PhaseDB db) throws Exception {
        if (bare.equals(".quit") || bare.equals(".exit")) {
            db.close();
            System.out.println("Database closed. Bye.");
            System.exit(0);
        }
        if (bare.equals(".vars")) {
            // Environment doesn't expose a full dump API; cheapest useful
            // thing a REPL can do without one is say so plainly rather than
            // reach into private state.
            System.out.println("(local inspection: use WRITE, e.g.  M> WRITE X,!  — a full .vars dump isn't wired up yet)");
            return true;
        }
        if (bare.equals(".help")) {
            System.out.println("Special commands: .vars   .quit / .exit   .help");
            System.out.println("Ordinary lines need a leading space; column-0 lines define tags (see startup banner).");
            System.out.println("End a line with \\ to continue it on the next line (multi-line DO blocks, etc).");
            return true;
        }
        return false;
    }

    /**
     * Rebuild the whole-session routine from {@code fullSource} and execute
     * only the newly-appended tail, starting at {@code startLine}.
     */
    private static boolean runChunk(String fullSource, int startLine, Interpreter interp, StringBuilder output) {
        try {
            Stmt.Routine routine = RoutineBuilder.build("$SESSION", fullSource);
            interp.runFromLine(routine, startLine);
            return true;
        } catch (Parser.ParseException pe) {
            System.out.println("<SYNTAX> " + pe.getMessage());
            return false;
        } catch (MRuntimeException me) {
            System.out.println(me.getMessage());
            return true; // Runtime errors commit the parsed line!
        } catch (RuntimeException re) {
            System.out.println("<INTERNAL> " + re);
            return false;
        } finally {
            if (output.length() > 0) {
                System.out.print(output);
                if (output.charAt(output.length() - 1) != '\n') System.out.println();
                output.setLength(0);
            }
        }
    }
}
