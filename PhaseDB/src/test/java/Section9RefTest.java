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
 * Functional coverage for design doc §9.2: {@code REF(...)} dynamic
 * reference construction, both the global name and the local name being
 * runtime values rather than fixed at parse time.
 */
public class Section9RefTest {

    private PhaseDB db;
    private StringBuilder output;
    private Interpreter interp;

    @BeforeEach
    public void setup() throws Exception {
        File f = new File("/tmp/phase9_ref_test.db");
        if (f.exists()) f.delete();
        db = PhaseDB.open(f.getAbsolutePath());
        output = new StringBuilder();
        interp = new Interpreter(db, output);
    }

    @AfterEach
    public void teardown() throws Exception {
        db.close();
        new File("/tmp/phase9_ref_test.db").delete();
    }

    private void runScript(String script) {
        output.setLength(0);
        Stmt.Routine r = RoutineBuilder.build("TEST", script);
        interp.runFromLine(r, 0);
    }

    @Test
    public void testRefWritesDynamicGlobal() {
        runScript(
            " SET gname=\"^ORDERS\"\n" +
            " SET REF(gname,\"1\",\"STATUS\")=\"SHIPPED\"\n" +
            " WRITE ^ORDERS(\"1\",\"STATUS\"),!"
        );
        assertEquals("SHIPPED", output.toString().trim());
    }

    @Test
    public void testRefReadsDynamicGlobal() {
        runScript(
            " SET ^ORDERS(\"1\",\"STATUS\")=\"SHIPPED\"\n" +
            " SET gname=\"^ORDERS\"\n" +
            " WRITE REF(gname,\"1\",\"STATUS\"),!"
        );
        assertEquals("SHIPPED", output.toString().trim());
    }

    @Test
    public void testRefWritesDynamicLocal() {
        runScript(
            " SET lname=\"TOTAL\"\n" +
            " SET REF(lname)=42\n" +
            " WRITE TOTAL,!"
        );
        assertEquals("42", output.toString().trim());
    }

    @Test
    public void testRefWithDynamicSubscriptedLocal() {
        runScript(
            " SET lname=\"ITEM\"\n" +
            " SET idx=\"3\"\n" +
            " SET REF(lname,idx)=\"widget\"\n" +
            " WRITE ITEM(3),!"
        );
        assertEquals("widget", output.toString().trim());
    }

    @Test
    public void testRefNameBuiltFromExpression() {
        // The name itself can be an arbitrary expression, not just a bare
        // local read — REF(...) takes any Expr for the name slot.
        runScript(
            " SET prefix=\"^ORD\"\n" +
            " SET suffix=\"ERS\"\n" +
            " SET REF(prefix_suffix,\"1\",\"STATUS\")=\"PENDING\"\n" +
            " WRITE ^ORDERS(\"1\",\"STATUS\"),!"
        );
        assertEquals("PENDING", output.toString().trim());
    }

    @Test
    public void testKillThroughRef() {
        runScript(
            " SET ^ORDERS(\"1\",\"STATUS\")=\"SHIPPED\"\n" +
            " SET gname=\"^ORDERS\"\n" +
            " KILL REF(gname,\"1\",\"STATUS\")\n" +
            " WRITE $DATA(^ORDERS(\"1\",\"STATUS\")),!"
        );
        assertEquals("0", output.toString().trim());
    }
}
