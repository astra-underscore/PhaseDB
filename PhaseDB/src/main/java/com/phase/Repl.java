package com.phase;

import com.phase.db.PhaseDB;
import com.phase.db.lang.Environment;
import com.phase.db.lang.Expr;
import com.phase.db.lang.Interpreter;
import com.phase.db.lang.MRuntimeException;
import com.phase.db.lang.MacroRegistry;
import com.phase.db.lang.Parser;
import com.phase.db.lang.RoutineBuilder;
import com.phase.db.lang.Stmt;
import com.phase.db.lang.Token;
import com.phase.db.lang.Tokenizer;

import org.jline.reader.Candidate;
import org.jline.reader.EndOfFileException;
import org.jline.reader.History;
import org.jline.reader.LineReader;
import org.jline.reader.LineReaderBuilder;
import org.jline.reader.ParsedLine;
import org.jline.reader.UserInterruptException;
import org.jline.terminal.Terminal;
import org.jline.terminal.TerminalBuilder;
import org.jline.utils.AttributedString;
import org.jline.utils.AttributedStringBuilder;
import org.jline.utils.AttributedStyle;
import org.jline.utils.InfoCmp.Capability;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;

/**
 * Phase direct-mode REPL — a terminal front-end to PhaseDB/Interpreter,
 * aiming for the same kind of "batteries included" interactive experience
 * OCaml's {@code utop} gives its language: real line editing, persistent
 * history, tab completion, automatic multi-line detection for the
 * language's own block constructs, and immediate value echo for bare
 * expressions, on top of everything the original minimal REPL already did.
 *
 * <h2>Model: "direct mode," same as real M</h2>
 * Each submitted chunk of input runs immediately against ONE persistent
 * {@link Interpreter} (and therefore one persistent {@link
 * com.phase.db.lang.Environment}) for the life of the session — locals you
 * {@code SET} on one line are still there on the next. Globals go straight
 * through to {@code PhaseDB} on disk, transactionally, as each chunk runs.
 *
 * <h2>One continuously-growing routine, not one routine per line</h2>
 * Exactly as in the original implementation: every submitted chunk is
 * appended to one running session-source buffer, the whole buffer is
 * rebuilt into a fresh {@link Stmt.Routine} via {@link RoutineBuilder#build}
 * on every new chunk (cheap enough for interactive use), and only the
 * newly-appended tail is actually executed, via {@link
 * Interpreter#runFromLine} — so earlier chunks' side effects don't re-fire,
 * but their tags stay resolvable (for {@code DO}/{@code GOTO}) for the rest
 * of the session. A chunk that fails to PARSE is never committed into the
 * session source (a typo must not permanently wedge every later line); a
 * chunk that parses but fails at RUN time IS committed, exactly like a real
 * M routine line that errors but still exists in the routine afterward.
 *
 * <h2>Tags still need column 0</h2>
 * Per {@link com.phase.db.lang.Parser}'s tag-check (a token only counts as a
 * tag if it starts at column 0 of its line) and per real M's own routine-
 * source convention: a line starting immediately at column 0 defines a tag
 * (e.g. {@code SHOWX  NEW X}). Nothing about the richer REPL below changes
 * this — it is real Phase/M language semantics, not a REPL-only quirk.
 *
 * <h2>New: bare-expression evaluation</h2>
 * Unlike the original REPL (which only ever ran real Phase statements, so
 * seeing a value required an explicit {@code WRITE}), a line that is NOT a
 * recognized statement — and that also parses, standing entirely on its
 * own, as one ordinary Phase expression — is now evaluated and its value is
 * printed automatically, utop-style (prefixed {@code - : }). This is purely
 * additive and never shadows a real command: the normal statement pipeline
 * is always tried FIRST, so any line that IS a recognized command (
 * {@code QUIT}, {@code NEW}, a tag definition, a registered MACLIB macro,
 * ...) keeps behaving exactly as documented; the expression fallback only
 * ever fires once that pipeline has already rejected the line (a parse
 * failure, or the "not yet supported" statement that an unrecognized
 * leading word produces). See {@link #tryExpressionFallback}.
 *
 * <h2>New: automatic multi-line continuation</h2>
 * The original REPL required a manual trailing {@code \} on every
 * continued line. That still works (as an always-available override), but
 * this version also recognizes Phase's own block constructs and keeps
 * prompting for more input on its own:
 * <ul>
 *   <li>A bare {@code DO}, {@code TRANSACTION}, or {@code EVALUATE} opener
 *       auto-continues until its matching {@code END DO}/
 *       {@code END TRANSACTION}/{@code END EVALUATE} (see {@link
 *       BlockTracker}).</li>
 *   <li>A bare {@code DO} (or {@code FOR EACH ... DO}) immediately followed
 *       by a dot-prefixed line switches to the classic dotted-block style
 *       instead — no {@code END DO} expected, continuation simply ends the
 *       moment a non-dot line is entered (which, in the interactive REPL,
 *       is naturally an extra blank line once the dotted body is done).
 *       </li>
 *   <li>An unterminated string literal or an unbalanced {@code (}/{@code [}
 *       also keeps prompting for more input, independent of the above.
 *       </li>
 * </ul>
 *
 * <h2>New: REPL-only dot commands</h2>
 * See {@link #printHelp}; besides the original {@code .vars}/{@code .quit}/
 * {@code .exit}/{@code .help}, this version adds {@code .globals},
 * {@code .tags}, {@code .macros}, {@code .reset}, {@code .load}, {@code
 * .time}, {@code .history}, and {@code .clear}.
 */
public final class Repl {

    private static final String ROUTINE_NAME    = "$SESSION";
    private static final String DEFAULT_DB_PATH = "/tmp/phasem.db";

    // -------------------------------------------------------------------
    // Styling
    // -------------------------------------------------------------------

    private static final AttributedStyle STYLE_PROMPT = AttributedStyle.DEFAULT.foreground(AttributedStyle.CYAN).bold();
    private static final AttributedStyle STYLE_CONT    = AttributedStyle.DEFAULT.foreground(AttributedStyle.CYAN).faint();
    private static final AttributedStyle STYLE_ERROR   = AttributedStyle.DEFAULT.foreground(AttributedStyle.RED).bold();
    private static final AttributedStyle STYLE_VALUE   = AttributedStyle.DEFAULT.foreground(AttributedStyle.YELLOW);
    private static final AttributedStyle STYLE_INFO    = AttributedStyle.DEFAULT.foreground(AttributedStyle.BLUE);
    private static final AttributedStyle STYLE_BANNER  = AttributedStyle.DEFAULT.foreground(AttributedStyle.GREEN).bold();

    // -------------------------------------------------------------------
    // Static vocabulary for tab completion (kept alongside the handbook;
    // Parser.commandWords() is the authoritative source for real command
    // words, this is only the extra expression/clause-level keywords that
    // aren't full statements of their own).
    // -------------------------------------------------------------------

    private static final List<String> EXTRA_KEYWORDS = List.of(
        "CALL", "CLOSURE", "CAPTURING", "THEN", "ALSO", "ANY", "OTHER",
        "WHERE", "AS", "WITH", "FROM", "TO", "WEIGHT", "LIMIT", "ON",
        "DELETE", "EXPECTING", "REF", "MACRO", "TRUE", "EACH", "IN"
    );
    private static final List<String> INTRINSIC_VARS = List.of("TEST", "HOROLOG", "JOB", "TX");
    private static final List<String> INTRINSIC_FUNCS = List.of(
        "DATA(", "ORDER(", "GET(", "LENGTH(", "EXTRACT(", "PIECE(",
        "INDEXLOOKUP(", "FMT("
    );
    private static final List<String> DOT_COMMANDS = List.of(
        ".help", ".quit", ".exit", ".vars", ".globals", ".tags", ".macros",
        ".reset", ".load", ".time", ".history", ".clear"
    );

    private Repl() {}

    public static void main(String[] args) throws Exception {
        boolean quiet = false;
        List<String> positional = new ArrayList<>();
        for (String a : args) {
            if (a.equals("-q") || a.equals("--quiet")) quiet = true;
            else positional.add(a);
        }
        String dbPath = positional.isEmpty() ? DEFAULT_DB_PATH : positional.get(0);
        List<String> scripts = positional.size() > 1
            ? positional.subList(1, positional.size())
            : List.of();

        Terminal terminal = TerminalBuilder.builder().system(true).build();
        PhaseDB db = PhaseDB.open(dbPath);
        Session session = new Session(db, terminal);

        if (!quiet) printBanner(terminal, dbPath);

        for (String script : scripts) {
            try {
                session.loadFile(Path.of(script));
            } catch (IOException ioe) {
                printError(terminal, "<IO ERROR> could not read " + script + ": " + ioe.getMessage());
            }
        }

        String historyPath = System.getProperty("user.home", ".") + java.io.File.separator + ".phase_history";
        LineReader reader = LineReaderBuilder.builder()
            .terminal(terminal)
            .completer(session::complete)
            .variable(LineReader.HISTORY_FILE, Path.of(historyPath))
            .option(LineReader.Option.DISABLE_EVENT_EXPANSION, true) // '!' is WRITE's newline item / OR operator, not a history-expansion trigger
            .option(LineReader.Option.HISTORY_IGNORE_DUPS, true)
            .build();
        session.reader = reader;

        try {
            session.runLoop();
        } finally {
            try {
                reader.getHistory().save();
            } catch (Exception ignored) {
                // best-effort only; a missing/unwritable history file must never block a clean shutdown
            }
            db.close();
            print(terminal, "");
            print(terminal, "Database closed. Bye.");
            terminal.close();
        }
    }

    // -----------------------------------------------------------------------
    // Session: all mutable per-run state, plus the main loop and its helpers.
    // -----------------------------------------------------------------------

    private static final class Session {

        final PhaseDB db;
        final Terminal terminal;
        final String promptText;
        final String contPromptText;

        StringBuilder output = new StringBuilder();
        Interpreter interp;
        StringBuilder sessionSource = new StringBuilder();
        int linesSoFar = 0;
        Stmt.Routine lastRoutine;
        boolean timing = false;
        LineReader reader; // set once, right after construction, in main()

        Session(PhaseDB db, Terminal terminal) {
            this.db = db;
            this.terminal = terminal;
            this.interp = new Interpreter(db, output);
            this.promptText = new AttributedString("phase# ", STYLE_PROMPT).toAnsi(terminal);
            this.contPromptText = new AttributedString("     > ", STYLE_CONT).toAnsi(terminal);
        }

        // ---- main loop --------------------------------------------------

        void runLoop() {
            BlockTracker tracker = new BlockTracker();
            StringBuilder pending = new StringBuilder();
            int pendingLines = 0;
            boolean first = true;

            while (true) {
                String raw;
                try {
                    raw = reader.readLine(first ? promptText : contPromptText);
                } catch (UserInterruptException uie) {
                    if (pending.length() > 0) printInfo("(input aborted)");
                    pending.setLength(0);
                    pendingLines = 0;
                    tracker.reset();
                    first = true;
                    continue;
                } catch (EndOfFileException eof) {
                    return;
                }

                if (first) {
                    String bare = raw.strip();
                    if (bare.isEmpty()) continue;
                    if (bare.startsWith(".")) {
                        if (handleDotCommand(bare)) return;
                        continue;
                    }
                }

                String strippedTrail = raw.stripTrailing();
                boolean manualContinue = strippedTrail.endsWith("\\");
                String content = manualContinue
                    ? strippedTrail.substring(0, strippedTrail.length() - 1)
                    : raw;

                pending.append(content).append("\n");
                pendingLines++;
                tracker.consumeLine(content);

                boolean structural = tracker.stillOpen();
                boolean lexical = needsLexicalContinuation(pending.toString());
                if (manualContinue || structural || lexical) {
                    first = false;
                    continue;
                }

                submitChunk(pending.toString(), pendingLines);
                pending.setLength(0);
                pendingLines = 0;
                tracker.reset();
                first = true;
            }
        }

        // ---- chunk submission (parse/run/commit or fall back to an expression) ----

        void submitChunk(String chunk, int chunkLineCount) {
            long t0 = System.nanoTime();
            runChunk(chunk, chunkLineCount);
            if (timing) {
                double ms = (System.nanoTime() - t0) / 1_000_000.0;
                printInfo(String.format(Locale.ROOT, "(%.3f ms)", ms));
            }
        }

        private void runChunk(String chunk, int chunkLineCount) {
            int startLine = linesSoFar;
            String tentativeSource = sessionSource.toString() + chunk;
            try {
                Stmt.Routine routine = RoutineBuilder.build(ROUTINE_NAME, tentativeSource);
                lastRoutine = routine;
                interp.runFromLine(routine, startLine);
                sessionSource.append(chunk);
                linesSoFar += chunkLineCount;
                flushOutput();
            } catch (Parser.ParseException pe) {
                flushOutput();
                if (chunkLineCount == 1 && tryExpressionFallback(chunk)) return;
                printError("<SYNTAX> " + pe.getMessage());
                // not committed: an invalid line must never permanently wedge the session
            } catch (MRuntimeException me) {
                flushOutput(); // whatever ran before the failure already produced real output — show it first
                String msg = me.getMessage();
                boolean isUnsupportedStatement = msg != null &&
                    msg.startsWith("<NOTIMPL> command not yet supported:");
                if (chunkLineCount == 1 && isUnsupportedStatement && tryExpressionFallback(chunk)) {
                    return; // treated purely as an expression — nothing to commit
                }
                printError(msg);
                sessionSource.append(chunk); // a real (if failing) statement still commits, per real M semantics
                linesSoFar += chunkLineCount;
            } catch (RuntimeException re) {
                flushOutput();
                printError("<INTERNAL> " + re);
            }
        }

        /**
         * Utop-style fallback: if {@code chunk} (standing entirely on its
         * own, as the sole content of one physical line) parses as one
         * complete Phase expression, evaluate and print it instead of the
         * statement-pipeline error that led here. Only ever invoked after
         * the ordinary statement pipeline has already rejected the line, so
         * this can never shadow a real command — see class doc.
         */
        private boolean tryExpressionFallback(String chunk) {
            String text = chunk.strip();
            if (text.isEmpty()) return false;
            Expr expr;
            try {
                List<Token> toks = Tokenizer.tokenize(text);
                expr = Parser.parseExpression(toks);
            } catch (RuntimeException ex) {
                return false; // not a standalone expression either — let the caller show the original error
            }
            try {
                String value = interp.eval(expr);
                printValue(value);
            } catch (MRuntimeException me) {
                printError(me.getMessage());
            }
            return true;
        }

        void loadFile(Path path) throws IOException {
            String text = Files.readString(path);
            if (text.isEmpty()) {
                printInfo("(" + path + " is empty)");
                return;
            }
            if (!text.endsWith("\n")) text = text + "\n";
            int lineCount = (int) text.lines().count();
            printInfo("Loading " + path + " (" + lineCount + " line(s))...");
            runChunk(text, lineCount);
        }

        private void flushOutput() {
            if (output.length() > 0) {
                terminal.writer().print(output);
                if (output.charAt(output.length() - 1) != '\n') terminal.writer().println();
                terminal.flush();
                output.setLength(0);
            }
        }

        // ---- dot commands -------------------------------------------------

        /** @return true if the REPL should exit. */
        boolean handleDotCommand(String bare) {
            String[] parts = bare.split("\\s+", 2);
            String cmd = parts[0].toLowerCase(Locale.ROOT);
            String arg = parts.length > 1 ? parts[1].strip() : "";
            switch (cmd) {
                case ".quit":
                case ".exit":
                    return true;
                case ".help":
                    printHelp();
                    return false;
                case ".vars":
                    printVars();
                    return false;
                case ".globals":
                    printGlobals(arg);
                    return false;
                case ".tags":
                    printTags();
                    return false;
                case ".macros":
                    printMacros();
                    return false;
                case ".reset":
                    resetSession();
                    printInfo("Session reset: locals and session routine source cleared. Database contents untouched.");
                    return false;
                case ".load":
                    if (arg.isEmpty()) {
                        printError("usage: .load <path>");
                        return false;
                    }
                    try {
                        loadFile(Path.of(arg));
                    } catch (IOException ioe) {
                        printError("<IO ERROR> " + ioe.getMessage());
                    }
                    return false;
                case ".time":
                    if (arg.equalsIgnoreCase("on")) timing = true;
                    else if (arg.equalsIgnoreCase("off")) timing = false;
                    else timing = !timing;
                    printInfo("Timing " + (timing ? "on" : "off") + ".");
                    return false;
                case ".history":
                    printHistory(arg);
                    return false;
                case ".clear":
                    terminal.puts(Capability.clear_screen);
                    terminal.flush();
                    return false;
                default:
                    printError("Unknown REPL command: " + parts[0] + " (try .help)");
                    return false;
            }
        }

        private void resetSession() {
            this.output = new StringBuilder();
            this.interp = new Interpreter(db, output);
            this.sessionSource = new StringBuilder();
            this.linesSoFar = 0;
            this.lastRoutine = null;
        }

        private void printHelp() {
            print("Phase REPL — a direct-mode session against one persistent Interpreter/Environment.");
            print("");
            print("Language conventions this REPL honors (see phase-handbook.md Part XII):");
            print("  * A line starting at COLUMN 0 defines a tag/label, exactly like real M routine source.");
            print("  * Anything else is run as an ordinary statement. If it isn't a recognized statement");
            print("    but it IS a complete, standalone expression, its value is printed automatically:");
            print("        phase# 2+3*4");
            print("        - : 14");
            print("  * A bare DO / TRANSACTION / EVALUATE auto-continues until its matching END DO /");
            print("    END TRANSACTION / END EVALUATE; a bare DO followed by a '.'-prefixed line switches");
            print("    to dotted-block style instead (no END needed — an extra blank line ends the block).");
            print("  * A trailing '\\' always forces one more line of input manually, for anything else.");
            print("  * Ctrl-C aborts the current (possibly multi-line) input. Ctrl-D exits.");
            print("");
            print("Dot commands:");
            print("  .help              this text");
            print("  .vars              list every currently-defined local and its bare value");
            print("  .globals [prefix]  list top-level global names, optionally filtered by prefix");
            print("  .tags              list tags defined so far in this session's routine");
            print("  .macros            list registered MACLIB macros (DEFINE MACRO / DROP MACRO)");
            print("  .reset             clear locals and session routine source (database untouched)");
            print("  .load <path>       run a Phase source file into this session, as one chunk");
            print("  .time [on|off]     toggle printing elapsed time after each submitted chunk");
            print("  .history [n]       show the last n input lines (default 20)");
            print("  .clear             clear the terminal screen");
            print("  .quit / .exit      close the database and exit");
        }

        private void printVars() {
            Environment env = interp.environment();
            Set<String> names = env.names();
            if (names.isEmpty()) {
                printInfo("(no locals defined)");
                return;
            }
            for (String n : names) {
                int d = env.data(n);
                if (d == 1 || d == 11) {
                    String v = env.get(n);
                    print(n + " = " + v + (d == 11 ? "   (+ subscripted children)" : ""));
                } else {
                    print(n + "   (subscripted values only, no bare value)");
                }
            }
        }

        private void printGlobals(String prefix) {
            List<String> names = new ArrayList<>(db.listGlobals());
            Collections.sort(names);
            String needle = prefix.toUpperCase(Locale.ROOT);
            boolean any = false;
            for (String g : names) {
                if (!needle.isEmpty() && !g.toUpperCase(Locale.ROOT).startsWith(needle)) continue;
                print("^" + g);
                any = true;
            }
            if (!any) {
                printInfo(prefix.isEmpty() ? "(no globals defined)" : "(no globals matching '" + prefix + "')");
            }
        }

        private void printTags() {
            if (lastRoutine == null || lastRoutine.tags().isEmpty()) {
                printInfo("(no tags defined yet this session)");
                return;
            }
            Map<String, Integer> sorted = new TreeMap<>(lastRoutine.tags());
            for (Map.Entry<String, Integer> e : sorted.entrySet()) {
                List<String> params = lastRoutine.tagParams().getOrDefault(e.getKey(), List.of());
                String paramsText = params.isEmpty() ? "" : "(" + String.join(",", params) + ")";
                print(e.getKey() + paramsText + "   -> line " + (e.getValue() + 1));
            }
        }

        private void printMacros() {
            List<MacroRegistry.MacroDef> all = MacroRegistry.GLOBAL.all();
            if (all.isEmpty()) {
                printInfo("(no macros defined)");
                return;
            }
            for (MacroRegistry.MacroDef d : all) print(d.patternText());
        }

        private void printHistory(String argStr) {
            int n = 20;
            if (!argStr.isBlank()) {
                try {
                    n = Integer.parseInt(argStr.strip());
                } catch (NumberFormatException ignored) {
                    // keep default
                }
            }
            History history = reader.getHistory();
            List<String> lines = new ArrayList<>();
            for (History.Entry e : history) lines.add(e.line());
            if (lines.isEmpty()) {
                printInfo("(no history yet)");
                return;
            }
            int from = Math.max(0, lines.size() - n);
            for (int i = from; i < lines.size(); i++) print((i + 1) + "  " + lines.get(i));
        }

        // ---- tab completion -------------------------------------------------

        /**
         * Deliberately keyed off {@link ParsedLine#word()}/{@link
         * ParsedLine#wordCursor()} (the whitespace-delimited token under the
         * cursor, per the reader's parser) rather than any custom boundary
         * scan of our own — whatever text JLine considers "the current word"
         * is exactly what it will REPLACE when a candidate is accepted, so a
         * candidate must be the full replacement text for that word,
         * including any {@code $}/{@code ^} sigil already typed, or
         * accepting it would silently eat the sigil.
         */
        void complete(LineReader lr, ParsedLine line, List<Candidate> candidates) {
            String word = line.word();
            int wordCursor = Math.min(line.wordCursor(), word.length());
            String prefix = word.substring(0, wordCursor);

            if (prefix.startsWith(".") && line.wordIndex() == 0) {
                for (String c : DOT_COMMANDS) {
                    if (c.startsWith(prefix)) candidates.add(new Candidate(c));
                }
                return;
            }

            if (prefix.startsWith("$")) {
                String needle = prefix.substring(1);
                for (String s : INTRINSIC_VARS) {
                    if (regionMatchesPrefix(s, needle)) candidates.add(new Candidate("$" + s));
                }
                for (String s : INTRINSIC_FUNCS) {
                    if (regionMatchesPrefix(s, needle)) candidates.add(new Candidate("$" + s));
                }
                return;
            }

            if (prefix.startsWith("^")) {
                String needle = prefix.substring(1);
                for (String g : db.listGlobals()) {
                    if (regionMatchesPrefix(g, needle)) candidates.add(new Candidate("^" + g));
                }
                return;
            }

            Set<String> pool = new TreeSet<>();
            pool.addAll(Parser.commandWords());
            pool.addAll(EXTRA_KEYWORDS);
            pool.addAll(interp.environment().names());
            if (lastRoutine != null) pool.addAll(lastRoutine.tags().keySet());
            for (MacroRegistry.MacroDef d : MacroRegistry.GLOBAL.all()) {
                if (!d.patternTokens().isEmpty()) pool.add(d.patternTokens().get(0).text());
            }
            for (String cand : pool) {
                if (prefix.isEmpty() || regionMatchesPrefix(cand, prefix)) candidates.add(new Candidate(cand));
            }
        }

        private static boolean regionMatchesPrefix(String candidate, String prefix) {
            return candidate.regionMatches(true, 0, prefix, 0, prefix.length());
        }

        // ---- printing -------------------------------------------------------

        void print(String text) {
            terminal.writer().println(text);
            terminal.flush();
        }

        void printInfo(String text) {
            terminal.writer().println(new AttributedString(text, STYLE_INFO).toAnsi(terminal));
            terminal.flush();
        }

        void printError(String text) {
            Repl.printError(terminal, text);
        }

        void printValue(String value) {
            AttributedStringBuilder sb = new AttributedStringBuilder();
            sb.style(STYLE_VALUE);
            sb.append("- : ").append(value);
            terminal.writer().println(sb.toAnsi(terminal));
            terminal.flush();
        }
    }

    // -----------------------------------------------------------------------
    // Multi-line block-open/close tracking (DO / TRANSACTION / EVALUATE)
    // -----------------------------------------------------------------------

    /**
     * Tracks, one freshly-typed physical line at a time, whether the REPL
     * should keep prompting for more input because a Phase block construct
     * was opened but not yet closed. This is a REPL-side heuristic only —
     * it decides when to ask for more input, never how to interpret it;
     * {@link RoutineBuilder} remains the sole authority on what the
     * assembled chunk actually means once submitted.
     *
     * <h2>Bare DO's two closing styles</h2>
     * A bare {@code DO} (including the trailing {@code DO} of
     * {@code FOR EACH ... DO}) is ambiguous on its own: {@link
     * RoutineBuilder} treats it as either a dotted implicit block (no
     * {@code END DO}, falls off at the first line whose dot-depth drops
     * back down) or an explicit {@code DO ... END DO} block, depending
     * only on whether a matching {@code END DO} shows up later. Since the
     * REPL can't look ahead, it resolves the ambiguity by looking at
     * exactly the NEXT line: if it starts with {@code '.'}, this is a
     * dotted block (continues consuming dot-prefixed lines, ending the
     * moment a non-dot line appears); otherwise it's the explicit style,
     * and a real {@code END DO} is now required to close it.
     */
    private static final class BlockTracker {

        private int explicitDepth = 0;
        private boolean awaitingDoStyleDecision = false;
        private boolean dotStyleActive = false;

        boolean stillOpen() {
            return explicitDepth > 0 || awaitingDoStyleDecision || dotStyleActive;
        }

        void reset() {
            explicitDepth = 0;
            awaitingDoStyleDecision = false;
            dotStyleActive = false;
        }

        void consumeLine(String content) {
            if (awaitingDoStyleDecision) {
                awaitingDoStyleDecision = false;
                if (content.startsWith(".")) {
                    dotStyleActive = true;
                    return;
                }
                explicitDepth++; // this DO needs a matching END DO after all
                // fall through: this same line still needs scanning below
            } else if (dotStyleActive) {
                if (content.startsWith(".")) return; // still inside the dotted body
                dotStyleActive = false;
                // fall through: this first non-dot line is scanned normally too
            }
            scanForBlockKeywords(content);
        }

        private void scanForBlockKeywords(String content) {
            List<Token> toks;
            try {
                toks = Tokenizer.tokenize(content);
            } catch (RuntimeException ex) {
                return; // best-effort heuristic only
            }
            List<Token> sig = new ArrayList<>();
            for (Token t : toks) {
                if (t.type == Token.Type.SEP || t.type == Token.Type.COMMENT || t.type == Token.Type.EOF) continue;
                sig.add(t);
            }
            for (int i = 0; i < sig.size(); i++) {
                Token t = sig.get(i);
                if (t.type != Token.Type.NAME) continue;
                String w = t.text.toUpperCase(Locale.ROOT);
                if (w.equals("END") && i + 1 < sig.size() && sig.get(i + 1).type == Token.Type.NAME) {
                    String w2 = sig.get(i + 1).text.toUpperCase(Locale.ROOT);
                    if (w2.equals("DO") || w2.equals("TRANSACTION") || w2.equals("EVALUATE")) {
                        if (explicitDepth > 0) explicitDepth--;
                        i++; // consumed both tokens of the pair
                        continue;
                    }
                }
                if (w.equals("TRANSACTION") || w.equals("EVALUATE")) {
                    explicitDepth++;
                    continue;
                }
                if (w.equals("DO")) {
                    boolean isLastMeaningfulToken = (i == sig.size() - 1);
                    if (isLastMeaningfulToken) awaitingDoStyleDecision = true;
                    // a DO immediately followed by a target/args (an ordinary tag-call
                    // DO, e.g. "DO SUB" or "DO SUB(1,2)") is not a block opener at all.
                }
            }
        }
    }

    /**
     * Cheap, deliberately approximate lexical check across the WHOLE
     * buffered chunk so far (which may already span several physical
     * lines): is there an unterminated {@code "..."} string, or an
     * unbalanced {@code (}/{@code [}? Either means "don't submit this yet,
     * ask for more input." This does not attempt to fully replicate {@code
     * Tokenizer}'s interpolation-brace handling (nested quotes inside a
     * {@code {expr}} interpolation are not specially tracked) — it only
     * needs to be right for the overwhelming common case of a value split
     * across lines for readability; the real parser is always the final
     * word once a chunk is actually submitted.
     */
    private static boolean needsLexicalContinuation(String buf) {
        boolean inString = false;
        int depth = 0;
        int n = buf.length();
        for (int i = 0; i < n; i++) {
            char c = buf.charAt(i);
            if (inString) {
                if (c == '"') {
                    if (i + 1 < n && buf.charAt(i + 1) == '"') {
                        i++; // escaped "" — stays inside the string
                    } else {
                        inString = false;
                    }
                }
                continue;
            }
            if (c == '"') {
                inString = true;
            } else if (c == '(' || c == '[') {
                depth++;
            } else if (c == ')' || c == ']') {
                if (depth > 0) depth--;
            }
        }
        return inString || depth > 0;
    }

    // -----------------------------------------------------------------------
    // Free-standing print helpers usable before a Session exists
    // -----------------------------------------------------------------------

    private static void print(Terminal terminal, String text) {
        terminal.writer().println(text);
        terminal.flush();
    }

    private static void printError(Terminal terminal, String text) {
        terminal.writer().println(new AttributedString(text, STYLE_ERROR).toAnsi(terminal));
        terminal.flush();
    }

    private static void printBanner(Terminal terminal, String dbPath) {
        print(terminal, new AttributedString("Phase REPL", STYLE_BANNER).toAnsi(terminal));
        print(terminal, "Database: " + dbPath);
        print(terminal, "Type .help for REPL commands and language conventions, .quit/.exit to leave.");
        print(terminal, "");
    }
}
