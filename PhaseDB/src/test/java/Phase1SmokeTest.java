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
        assertEquals("1\n2\n\n", output.toString());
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
