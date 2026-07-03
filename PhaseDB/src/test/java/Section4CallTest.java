import com.phase.db.PhaseDB;
import com.phase.db.lang.Interpreter;
import com.phase.db.lang.RoutineBuilder;
import com.phase.db.lang.Stmt;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.File;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * Functional coverage for design doc §4 (CALL, named parameters, multiple
 * RETURN, reference parameters).
 */
public class Section4CallTest {

    private PhaseDB db;
    private StringBuilder output;
    private Interpreter interp;

    @BeforeEach
    public void setup() throws Exception {
        File f = new File("/tmp/phase4_call_test.db");
        if (f.exists()) f.delete();
        db = PhaseDB.open(f.getAbsolutePath());
        output = new StringBuilder();
        interp = new Interpreter(db, output);
    }

    @AfterEach
    public void teardown() throws Exception {
        db.close();
        new File("/tmp/phase4_call_test.db").delete();
    }

    private void runScript(String script) {
        output.setLength(0);
        Stmt.Routine r = RoutineBuilder.build("TEST", script);
        interp.runFromLine(r, 0);
    }

    @Test
    public void testCallMultiReturnDestructure() {
        runScript(
            " SET myOrders=100\n" +
            " SET total,tax=CALL TOTAL(myOrders,2)\n" +
            " WRITE total,\",\",tax,!\n" +
            " QUIT\n" +
            "TOTAL(orders,taxRate)\n" +
            " NEW sum\n" +
            " SET sum=orders\n" +
            " RETURN sum,sum*taxRate\n"
        );
        assertEquals("100,200\n", output.toString());
    }

    @Test
    public void testCallSingleValueInExpression() {
        runScript(
            " WRITE CALL DOUBLE(21),!\n" +
            " QUIT\n" +
            "DOUBLE(n)\n" +
            " RETURN n*2\n"
        );
        assertEquals("42\n", output.toString());
    }

    @Test
    public void testNamedParametersDoNotLeakToCaller() {
        // `n` inside DOUBLEIT must not clobber a caller-side `n`, and must
        // be restored (undefined again) once the call returns.
        runScript(
            " SET n=\"caller-value\"\n" +
            " DO DOUBLEIT(5)\n" +
            " WRITE n,!\n" +
            " QUIT\n" +
            "DOUBLEIT(n)\n" +
            " WRITE \"inside:\",n,!\n" +
            " QUIT\n"
        );
        assertEquals("inside:5\ncaller-value\n", output.toString());
    }

    @Test
    public void testReferenceParameter() {
        runScript(
            " SET x=5\n" +
            " DO DOUBLEIT(&x)\n" +
            " WRITE x,!\n" +
            " QUIT\n" +
            "DOUBLEIT(n)\n" +
            " SET n=n*2\n" +
            " QUIT\n"
        );
        assertEquals("10\n", output.toString());
    }

    @Test
    public void testArityMismatchIsRuntimeError() {
        Exception ex = assertThrows(RuntimeException.class, () ->
            runScript(
                " SET a,b=CALL ONE()\n" +
                " QUIT\n" +
                "ONE()\n" +
                " RETURN 1\n"
            )
        );
        assertTrue(ex.getMessage().contains("CALL returned"));
    }

    private static void assertTrue(boolean cond) {
        org.junit.jupiter.api.Assertions.assertTrue(cond);
    }
}
