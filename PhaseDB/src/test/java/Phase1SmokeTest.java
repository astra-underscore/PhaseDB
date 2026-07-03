import com.phase.db.PhaseDB;
import com.phase.db.lang.Interpreter;
import com.phase.db.lang.RoutineBuilder;
import com.phase.db.lang.Stmt;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.File;
import java.nio.file.Files;

import static org.junit.jupiter.api.Assertions.assertEquals;

public class Phase1SmokeTest {

    private PhaseDB db;
    private StringBuilder output;
    private Interpreter interp;

    @BeforeEach
    public void setup() throws Exception {
        File f = new File("/tmp/phase1_test.db");
        if (f.exists()) f.delete();
        db = PhaseDB.open(f.getAbsolutePath());
        output = new StringBuilder();
        interp = new Interpreter(db, output);
    }

    @AfterEach
    public void teardown() throws Exception {
        db.close();
        new File("/tmp/phase1_test.db").delete();
    }

    private void runScript(String script) {
        output.setLength(0);
        Stmt.Routine r = RoutineBuilder.build("TEST", script);
        interp.runFromLine(r, 0);
    }

    @Test
    public void testOperatorPrecedence() {
        runScript(" WRITE 1+2*3,!"); // M76 would output 9. We expect 7.
        assertEquals("7\n", output.toString());
    }

    @Test
    public void testTransactions() {
        runScript(" TRANSACTION\n" +
                  " SET ^A=1\n" +
                  " END TRANSACTION\n" +
                  " WRITE ^A,!");
        assertEquals("1\n", output.toString());
    }

    @Test
    public void testStringInterpolation() {
        runScript(" SET X=5\n" +
                  " WRITE \"X is {X}\",!");
        assertEquals("X is 5\n", output.toString());
    }

    @Test
    public void testForEach() {
        runScript(" SET ^LIST(1)=\"A\",^LIST(2)=\"B\"\n" +
                  " FOR EACH K IN ^LIST DO\n" +
                  ". WRITE K,!");
        // Exactly one WRITE per real subscript (1, 2), then the loop ends
        // cleanly once $ORDER is exhausted — no extra trailing iteration with
        // K="" (a bug: closeFinishedBareBlocksThenAdvance/execQuit's loop-
        // break path used to fall straight through the dotted body's own
        // line instead of returning control to the governing FOR, silently
        // running the body one extra time with a stale/empty K).
        assertEquals("1\n2\n", output.toString());
    }

    @Test
    public void testForEachDoesNotReadCollectionWithEmptyKeyAfterLoop() {
        // Regression test: the loop body here reads ^LIST(K), which used to
        // throw <UNDEFINED VARIABLE> ^LIST[""] on a phantom extra iteration
        // after $ORDER was already exhausted (see testForEach's doc above).
        runScript(" SET ^LIST(1)=\"X\",^LIST(2)=\"Y\"\n" +
                  " FOR EACH K IN ^LIST DO\n" +
                  ". WRITE K,\":\",^LIST(K),!\n" +
                  " WRITE \"done,K=[\",K,\"]\",!");
        assertEquals("1:X\n2:Y\ndone,K=[]\n", output.toString());
    }

    @Test
    public void testNestedForEachDottedBlocks() {
        // Regression test for the same root cause, nested: a dotted FOR EACH
        // block whose body is itself another dotted FOR EACH block.
        runScript(" SET ^A(1)=\"a1\",^A(2)=\"a2\"\n" +
                  " SET ^B(1)=\"b1\",^B(2)=\"b2\"\n" +
                  " FOR EACH I IN ^A DO\n" +
                  ". WRITE \"I=\",I,!\n" +
                  ". FOR EACH J IN ^B DO\n" +
                  ".. WRITE \"  J=\",J,!\n" +
                  " WRITE \"final I=[\",I,\"] J=[\",J,\"]\",!");
        assertEquals(
            "I=1\n  J=1\n  J=2\nI=2\n  J=1\n  J=2\nfinal I=[] J=[]\n",
            output.toString()
        );
    }

    @Test
    public void testClassicForWithExplicitDoEndDo() {
        // Regression test for a related bug found while fixing the dotted-
        // block case above. "FOR I=1:1:3 DO" is TWO statements on one line
        // (For, then a bare Do). With no HANDLE/CATCH clauses inside it,
        // RoutineBuilder leaves it as an ordinary bare Do closed by a
        // literal, un-indented END DO (see Section3ConditionsTest's
        // testCatchInsideForGovernedDoEndDo for the HANDLE/CATCH-bearing
        // case, which IS rewritten into a HandledBlock). The fix must
        // recognize this as "explicitly closed," not "dot-depth closed," so
        // that once the loop is exhausted, execution skips past the real
        // END DO instead of (as it briefly did) re-entering the loop body
        // one extra time.
        runScript(" FOR I=1:1:3 DO\n" +
                  " WRITE \"I=\",I,!\n" +
                  " END DO\n" +
                  " WRITE \"after,I=[\",I,\"]\",!");
        assertEquals("I=1\nI=2\nI=3\nafter,I=[3]\n", output.toString());
    }

    @Test
    public void testForEachWithExplicitDoEndDo() {
        // Same fix, via FOR EACH's desugared trailing bare Do instead of a
        // classic FOR's.
        runScript(" SET ^LIST(1)=\"X\",^LIST(2)=\"Y\"\n" +
                  " FOR EACH K IN ^LIST DO\n" +
                  " WRITE K,\":\",^LIST(K),!\n" +
                  " END DO\n" +
                  " WRITE \"after,K=[\",K,\"]\",!");
        assertEquals("1:X\n2:Y\nafter,K=[]\n", output.toString());
    }

    @Test
    public void testSliceSugar() {
        runScript(" SET X=\"HELLO\"\n" +
                  " WRITE X[2:4],!");
        assertEquals("ELL\n", output.toString());
    }

    @Test
    public void testNamespaces() {
        runScript(" NAMESPACE Foo.Bar\n" +
                  " DO TAG\n" +
                  " QUIT\n" +
                  "TAG WRITE \"IN TAG\",!");
        assertEquals("IN TAG\n", output.toString());
    }
}
