import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.phase.db.PhaseDB;
import com.phase.db.lang.Interpreter;
import com.phase.db.lang.MRuntimeException;
import com.phase.db.lang.RoutineBuilder;
import com.phase.db.lang.Stmt;
import java.io.File;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * Functional coverage for design doc §9.3: the MACLIB macro system
 * ({@code DEFINE MACRO}/{@code DROP MACRO}, dispatched at both statement and
 * expression position) and its expression-position {@code IF/THEN/ELSE}
 * conditional.
 *
 * <h2>Why each test issues two separate {@code runScript} calls</h2>
 * {@code RoutineBuilder.build} parses an ENTIRE routine up front, before any
 * of it executes — so a macro {@code DEFINE}d on one line of a single
 * multi-line script is not yet registered in {@code MacroRegistry} by the
 * time a LATER line in that SAME parse pass is parsed. This is exactly the
 * design doc §9.3 architectural note in miniature ("parsing a Phase line can
 * now depend on live [macro-registry] state"): it only actually works
 * across a REPL-style incremental parse-then-execute-then-parse-next-line
 * loop (see {@code Repl.java}), which these tests simulate directly by
 * calling {@code runScript} once per "line" a REPL would submit separately,
 * reusing the same {@code Interpreter} (and therefore the same locals and
 * the same process-wide {@code MacroRegistry.GLOBAL} registrations) across
 * both calls.
 */
public class Section9MaclibTest {

    private PhaseDB db;
    private StringBuilder output;
    private Interpreter interp;

    @BeforeEach
    public void setup() throws Exception {
        File f = new File("/tmp/phase9_maclib_test.db");
        if (f.exists()) f.delete();
        db = PhaseDB.open(f.getAbsolutePath());
        output = new StringBuilder();
        interp = new Interpreter(db, output);
    }

    @AfterEach
    public void teardown() throws Exception {
        db.close();
        new File("/tmp/phase9_maclib_test.db").delete();
    }

    private void runScript(String script) {
        output.setLength(0);
        Stmt.Routine r = RoutineBuilder.build("TEST", script);
        interp.runFromLine(r, 0);
    }

    // ---- Expression-position IF/THEN/ELSE -------------------------------

    @Test
    public void testIfExpressionTrueBranch() {
        runScript(
            " SET x = IF 5>3 THEN \"yes\" ELSE \"no\" END IF\n" + " WRITE x,!"
        );
        assertEquals("yes", output.toString().trim());
    }

    @Test
    public void testIfExpressionFalseBranch() {
        runScript(
            " SET x = IF 5<3 THEN \"yes\" ELSE \"no\" END IF\n" + " WRITE x,!"
        );
        assertEquals("no", output.toString().trim());
    }

    // ---- MACLIB: DEFINE / expression-position dispatch -------------------

    @Test
    public void testMacroExpressionPosition() {
        runScript(
            " DEFINE MACRO MAX BETWEEN &A AND &B AS \"IF &A>&B THEN &A ELSE &B END IF\""
        );
        runScript(" SET result = MAX BETWEEN 3 AND 7\n" + " WRITE result,!");
        assertEquals("7", output.toString().trim());
    }

    @Test
    public void testMacroWithComplexArguments() {
        runScript(
            " DEFINE MACRO MAX BETWEEN &A AND &B AS \"IF &A>&B THEN &A ELSE &B END IF\""
        );
        runScript(
            " SET x=10\n" +
                " SET y=2\n" +
                " SET result = MAX BETWEEN x+1 AND y*2\n" +
                " WRITE result,!"
        );
        assertEquals("11", output.toString().trim());
    }

    @Test
    public void testMacroStatementPosition() {
        runScript(
            " DEFINE MACRO SHOWMAX &A AND &B AS \"IF &A>&B THEN &A ELSE &B END IF\""
        );
        runScript(" SHOWMAX 3 AND 9\n" + " WRITE \"done\",!");
        // Statement position discards the macro's value; just confirm it
        // parses/executes without error and control reaches the WRITE.
        assertEquals("done", output.toString().trim());
    }

    @Test
    public void testDropMacroRemovesIt() {
        runScript(
            " DEFINE MACRO MAX BETWEEN &A AND &B AS \"IF &A>&B THEN &A ELSE &B END IF\""
        );
        runScript(" DROP MACRO \"MAX BETWEEN &A AND &B\"");
        // After dropping, "MAX BETWEEN 3 AND 7" is no longer a recognized
        // macro pattern, so the parser falls back to ordinary local-ref
        // parsing and MAX(...) is treated as an undefined local read — the
        // exact failure mode doesn't matter as much as "the macro is gone."
        assertThrows(RuntimeException.class, () ->
            runScript(" WRITE MAX BETWEEN 3 AND 7,!")
        );
    }

    @Test
    public void testMacroPersistsAcrossInterpreterRestart() throws Exception {
        runScript(
            " DEFINE MACRO MAX BETWEEN &A AND &B AS \"IF &A>&B THEN &A ELSE &B END IF\""
        );
        // A fresh Interpreter over the SAME database must reload the macro
        // from ^MACLIB (§9.3's "runtime-mutable, data-stored macro system").
        Interpreter restarted = new Interpreter(db, output);
        output.setLength(0);
        Stmt.Routine r = RoutineBuilder.build(
            "TEST2",
            " SET result = MAX BETWEEN 4 AND 8\n" + " WRITE result,!"
        );
        restarted.run(r);
        assertEquals("8", output.toString().trim());
    }

    @Test
    public void testMacroWithZeroParams() {
        // The macro body must itself be a valid Phase expression once
        // re-tokenized standalone, so its raw text needs to be the STRING
        // LITERAL `"HELLO"` (quotes included) — written here using M's own
        // `""`-doubling escape convention (M has no backslash escapes) to
        // embed those quote characters inside the outer DEFINE MACRO
        // AS-argument string literal.
        runScript(" DEFINE MACRO GREETING AS \"\"\"HELLO\"\"\"");
        runScript(" WRITE GREETING,!");
        assertEquals("HELLO", output.toString().trim());
    }

    @Test
    public void testOrdinarySetToMaclibIsRejected() {
        MRuntimeException e = assertThrows(MRuntimeException.class, () ->
            runScript(" SET ^MACLIB(\"X\",\"BODY\")=\"1\"")
        );
        assertTrue(
            e.getMessage().contains("<RESERVED GLOBAL>"),
            e.getMessage()
        );
    }
}
