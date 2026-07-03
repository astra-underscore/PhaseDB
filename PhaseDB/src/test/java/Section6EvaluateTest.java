import com.phase.db.PhaseDB;
import com.phase.db.lang.Interpreter;
import com.phase.db.lang.RoutineBuilder;
import com.phase.db.lang.Stmt;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.File;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * Functional coverage for design doc §6 (EVALUATE): switch mode,
 * condition-chain mode, ALSO multi-subject tuple matching, and WHERE
 * guards. Path-shape WHEN clauses (§6.3) are not covered — see
 * Stmt.WhenTest's class doc for why that piece is deliberately deferred.
 */
public class Section6EvaluateTest {

    private PhaseDB db;
    private StringBuilder output;
    private Interpreter interp;

    @BeforeEach
    public void setup() throws Exception {
        File f = new File("/tmp/phase6_evaluate_test.db");
        if (f.exists()) f.delete();
        db = PhaseDB.open(f.getAbsolutePath());
        output = new StringBuilder();
        interp = new Interpreter(db, output);
    }

    @AfterEach
    public void teardown() throws Exception {
        db.close();
        new File("/tmp/phase6_evaluate_test.db").delete();
    }

    private void runScript(String script) {
        output.setLength(0);
        Stmt.Routine r = RoutineBuilder.build("TEST", script);
        interp.runFromLine(r, 0);
    }

    @Test
    public void testSwitchMode() {
        runScript(
            " SET orderStatus=\"SHIPPED\"\n" +
            " EVALUATE orderStatus\n" +
            " WHEN \"PENDING\" WRITE \"pending\",!\n" +
            " WHEN \"SHIPPED\" WRITE \"shipped\",!\n" +
            " WHEN OTHER WRITE \"unknown\",!\n" +
            " END EVALUATE\n"
        );
        assertEquals("shipped\n", output.toString());
    }

    @Test
    public void testSwitchModeFallsThroughToOther() {
        runScript(
            " SET orderStatus=\"CANCELLED\"\n" +
            " EVALUATE orderStatus\n" +
            " WHEN \"PENDING\" WRITE \"pending\",!\n" +
            " WHEN \"SHIPPED\" WRITE \"shipped\",!\n" +
            " WHEN OTHER WRITE \"unknown\",!\n" +
            " END EVALUATE\n"
        );
        assertEquals("unknown\n", output.toString());
    }

    @Test
    public void testConditionChainMode() {
        runScript(
            " SET price=150\n" +
            " EVALUATE TRUE\n" +
            " WHEN price>1000 WRITE \"bulk\",!\n" +
            " WHEN price>100 WRITE \"standard\",!\n" +
            " WHEN OTHER WRITE \"none\",!\n" +
            " END EVALUATE\n"
        );
        assertEquals("standard\n", output.toString());
    }

    @Test
    public void testAlsoMultiSubjectMode() {
        runScript(
            " SET customerType=\"REGULAR\"\n" +
            " SET orderTotal=600\n" +
            " EVALUATE customerType ALSO orderTotal\n" +
            " WHEN \"PREMIUM\" ALSO ANY WRITE \"free-premium\",!\n" +
            " WHEN ANY ALSO >500 WRITE \"free-bigorder\",!\n" +
            " WHEN OTHER WRITE \"standard-shipping\",!\n" +
            " END EVALUATE\n"
        );
        assertEquals("free-bigorder\n", output.toString());
    }

    @Test
    public void testWhereGuard() {
        runScript(
            " SET n=4\n" +
            " EVALUATE TRUE\n" +
            " WHEN TRUE WHERE n#2=0 WRITE \"even\",!\n" +
            " WHEN OTHER WRITE \"odd\",!\n" +
            " END EVALUATE\n"
        );
        assertEquals("even\n", output.toString());
    }

    @Test
    public void testNoMatchNoOtherFallsThroughSilently() {
        runScript(
            " SET x=\"Z\"\n" +
            " EVALUATE x\n" +
            " WHEN \"A\" WRITE \"a\",!\n" +
            " END EVALUATE\n" +
            " WRITE \"after\",!\n"
        );
        assertEquals("after\n", output.toString());
    }
}
