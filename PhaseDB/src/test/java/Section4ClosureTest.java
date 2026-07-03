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
 * Functional coverage for design doc §4.5: value-snapshot closures
 * ({@code CLOSURE tag() CAPTURING name=expr, ...}), invoked later through
 * an ordinary {@code CALL} against the local holding the closure value.
 */
public class Section4ClosureTest {

    private PhaseDB db;
    private StringBuilder output;
    private Interpreter interp;

    @BeforeEach
    public void setup() throws Exception {
        File f = new File("/tmp/phase4_closure_test.db");
        if (f.exists()) f.delete();
        db = PhaseDB.open(f.getAbsolutePath());
        output = new StringBuilder();
        interp = new Interpreter(db, output);
    }

    @AfterEach
    public void teardown() throws Exception {
        db.close();
        new File("/tmp/phase4_closure_test.db").delete();
    }

    private void runScript(String script) {
        output.setLength(0);
        Stmt.Routine r = RoutineBuilder.build("TEST", script);
        interp.runFromLine(r, 0);
    }

    @Test
    public void testClosureAppliesCapturedRate() {
        runScript(
            " SET discountFn = CLOSURE APPLYDISCOUNT() CAPTURING rate = 0.15\n" +
                " SET adjusted = CALL discountFn(100)\n" +
                " WRITE adjusted,!\n" +
                " QUIT\n" +
                "APPLYDISCOUNT(amount)\n" +
                " RETURN amount*(1-rate)\n"
        );
        assertEquals("85\n", output.toString());
    }

    @Test
    public void testClosureSnapshotsCaptureAtCreationNotAtCall() {
        // Changing `rate` AFTER the closure is built must not change what
        // the closure applies — value-snapshot, not by-reference capture.
        runScript(
            " SET rate=0.15\n" +
                " SET discountFn = CLOSURE APPLYDISCOUNT() CAPTURING rate = rate\n" +
                " SET rate=0.90\n" +
                " SET adjusted = CALL discountFn(100)\n" +
                " WRITE adjusted,!\n" +
                " QUIT\n" +
                "APPLYDISCOUNT(amount)\n" +
                " RETURN amount*(1-rate)\n"
        );
        assertEquals("85\n", output.toString());
    }

    @Test
    public void testSameClosureInvokedMultipleTimes() {
        runScript(
            " SET discountFn = CLOSURE APPLYDISCOUNT() CAPTURING rate = 0.10\n" +
                " SET a = CALL discountFn(200)\n" +
                " SET b = CALL discountFn(50)\n" +
                " WRITE a,\",\",b,!\n" +
                " QUIT\n" +
                "APPLYDISCOUNT(amount)\n" +
                " RETURN amount*(1-rate)\n"
        );
        assertEquals("180,45\n", output.toString());
    }

    @Test
    public void testClosureWithMultipleCaptures() {
        runScript(
            " SET fn = CLOSURE COMBINE() CAPTURING rate = 0.10, bonus = 5\n" +
                " SET result = CALL fn(100)\n" +
                " WRITE result,!\n" +
                " QUIT\n" +
                "COMBINE(amount)\n" +
                " RETURN (amount+bonus)*(1-rate)\n"
        );
        assertEquals("94.5\n", output.toString());
    }
}
