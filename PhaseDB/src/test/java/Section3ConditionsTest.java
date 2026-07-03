import static org.junit.jupiter.api.Assertions.assertEquals;

import com.phase.db.PhaseDB;
import com.phase.db.lang.Interpreter;
import com.phase.db.lang.RoutineBuilder;
import com.phase.db.lang.Stmt;
import java.io.File;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * Functional coverage for design doc §3 (conditions, HANDLE/CATCH/RETRY)
 * and §5 (TRANSACTION), beyond the compile-level smoke already covered by
 * Phase1SmokeTest/Phase2FeaturesTest.
 */
public class Section3ConditionsTest {

    private PhaseDB db;
    private StringBuilder output;
    private Interpreter interp;

    @BeforeEach
    public void setup() throws Exception {
        File f = new File("/tmp/phase3_conditions_test.db");
        if (f.exists()) f.delete();
        db = PhaseDB.open(f.getAbsolutePath());
        output = new StringBuilder();
        interp = new Interpreter(db, output);
    }

    @AfterEach
    public void teardown() throws Exception {
        db.close();
        new File("/tmp/phase3_conditions_test.db").delete();
    }

    private void runScript(String script) {
        output.setLength(0);
        Stmt.Routine r = RoutineBuilder.build("TEST", script);
        interp.runFromLine(r, 0);
    }

    @Test
    public void testCatchRunsAndFallsThrough() {
        runScript(
            " DO\n" +
                " SIGNAL <OOPS>(reason: \"bad\")\n" +
                " CATCH <OOPS> AS e\n" +
                " WRITE \"caught: \",e(\"reason\"),!\n" +
                " END DO\n" +
                " WRITE \"after\",!"
        );
        assertEquals("caught: bad\nafter\n", output.toString());
    }

    @Test
    public void testHandleRetryEventuallySucceeds() {
        runScript(
            " NEW attempts SET attempts=0\n" +
                " DO\n" +
                " SET attempts=attempts+1\n" +
                " IF attempts<3 SIGNAL <NOTYET>(n: attempts)\n" +
                " WRITE \"succeeded after \",attempts,!\n" +
                " HANDLE <NOTYET> AS e\n" +
                " WRITE \"retrying, saw \",e(\"n\"),!\n" +
                " RETRY\n" +
                " END DO\n"
        );
        assertEquals(
            "retrying, saw 1\nretrying, saw 2\nsucceeded after 3\n",
            output.toString()
        );
    }

    @Test
    public void testUncaughtConditionHalts() {
        Exception ex = null;
        try {
            runScript(" SIGNAL <BOOM>(x: \"1\")\n WRITE \"unreached\", !");
        } catch (RuntimeException e) {
            ex = e;
        }
        assertEquals("unreached\n".equals(output.toString()), false);
        org.junit.jupiter.api.Assertions.assertNotNull(ex);
    }

    @Test
    public void testCatchInsideForGovernedDoEndDo() {
        // Regression test: a SIGNAL inside a HANDLE/CATCH-bearing DO...END DO
        // that shares its opening line with a FOR ("FOR I=1:1:3 DO") used to
        // propagate uncaught, because RoutineBuilder.resolveHandledBlocks only
        // considered rewriting a DO into a HandledBlock when it was the SOLE
        // statement on its line — which a FOR-governed DO never is.
        runScript(
            " FOR I=1:1:3 DO\n" +
                " SIGNAL <OOPS>(n: I)\n" +
                " WRITE \"unreached\",!\n" +
                " CATCH <OOPS> AS e\n" +
                " WRITE \"caught \",e(\"n\"),!\n" +
                " END DO\n" +
                " WRITE \"after,I=[\",I,\"]\",!"
        );
        assertEquals(
            "caught 1\ncaught 2\ncaught 3\nafter,I=[3]\n",
            output.toString()
        );
    }

    @Test
    public void testRetryInsideForGovernedDoEndDo() {
        // RETRY re-enters the enclosing block without disturbing the FOR's
        // own control variable (I) — exercised here with the FOR sharing its
        // line with the DO, same shape as testCatchInsideForGovernedDoEndDo.
        // attempts is NOT NEWed inside the block: RETRY re-runs the block
        // body (including this counter's own increment) without resetting
        // it, so it climbs by one on every pass — both the initial entry AND
        // each RETRY — for as long as the loop runs.
        runScript(
            " SET attempts=0\n" +
                " FOR I=1:1:2 DO\n" +
                " SET attempts=attempts+1\n" +
                " IF attempts#2=1 SIGNAL <NOTYET>(n: attempts)\n" +
                " WRITE \"done I=\",I,\" attempts=\",attempts,!\n" +
                " HANDLE <NOTYET> AS e\n" +
                " WRITE \"retry I=\",I,\" saw \",e(\"n\"),!\n" +
                " RETRY\n" +
                " END DO\n" +
                " WRITE \"after,I=[\",I,\"]\",!"
        );
        assertEquals(
            "retry I=1 saw 1\ndone I=1 attempts=2\nretry I=2 saw 3\ndone I=2 attempts=4\nafter,I=[2]\n",
            output.toString()
        );
    }

    @Test
    public void testTransactionHandleConflict() {
        // A conflicting EXPECTING value should signal <CONFLICT>, caught here.
        runScript(
            " SET ^A=\"orig\"\n" +
                " TRANSACTION\n" +
                " SET ^A EXPECTING 999999 = \"new\"\n" +
                " HANDLE <CONFLICT> AS c\n" +
                " WRITE \"conflict caught\",!\n" +
                " END TRANSACTION\n"
        );
        assertEquals("conflict caught\n", output.toString());
    }
}
