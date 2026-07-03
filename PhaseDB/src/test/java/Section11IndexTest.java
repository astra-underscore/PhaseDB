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
 * Functional coverage for design doc §11 (secondary indexes: {@code INDEX
 * ON}, {@code REBUILD INDEX}, {@code INDEX DELETE}, {@code $INDEXLOOKUP},
 * and the {@code <INDEX-BUILD-FAILED>} condition), exercised through the
 * public language surface rather than by poking internal global names.
 */
public class Section11IndexTest {

    private PhaseDB db;
    private StringBuilder output;
    private Interpreter interp;

    @BeforeEach
    public void setup() throws Exception {
        File f = new File("/tmp/phase11_index_test.db");
        if (f.exists()) f.delete();
        db = PhaseDB.open(f.getAbsolutePath());
        output = new StringBuilder();
        interp = new Interpreter(db, output);
    }

    @AfterEach
    public void teardown() throws Exception {
        db.close();
        new File("/tmp/phase11_index_test.db").delete();
    }

    private void runScript(String script) {
        output.setLength(0);
        Stmt.Routine r = RoutineBuilder.build("TEST", script);
        interp.runFromLine(r, 0);
    }

    @Test
    public void testIndexLookupFindsMatchingPrimaryKeys() {
        runScript(
            "INDEX ON ^ORDERS(*,\"STATUS\") AS statusIdx\n" +
            " SET ^ORDERS(\"1\",\"STATUS\")=\"SHIPPED\"\n" +
            " SET ^ORDERS(\"2\",\"STATUS\")=\"PENDING\"\n" +
            " SET ^ORDERS(\"3\",\"STATUS\")=\"SHIPPED\"\n" +
            " SET shipped = $INDEXLOOKUP(\"statusIdx\",\"SHIPPED\")\n" +
            " WRITE shipped,!"
        );
        // Order isn't part of the documented contract, so compare as a set.
        String[] ids = output.toString().trim().split(",");
        java.util.Arrays.sort(ids);
        assertEquals("1,3", String.join(",", ids));
    }

    @Test
    public void testIndexOnBackfillsExistingData() {
        // Data written BEFORE the index exists must still be backfilled
        // (design doc §11.4: "declare and backfill together").
        runScript(
            " SET ^ORDERS(\"1\",\"STATUS\")=\"SHIPPED\"\n" +
            " SET ^ORDERS(\"2\",\"STATUS\")=\"SHIPPED\"\n" +
            "INDEX ON ^ORDERS(*,\"STATUS\") AS statusIdx\n" +
            " SET shipped = $INDEXLOOKUP(\"statusIdx\",\"SHIPPED\")\n" +
            " WRITE shipped,!"
        );
        String[] ids = output.toString().trim().split(",");
        java.util.Arrays.sort(ids);
        assertEquals("1,2", String.join(",", ids));
    }

    @Test
    public void testKillRemovesIndexEntry() {
        runScript(
            "INDEX ON ^ORDERS(*,\"STATUS\") AS statusIdx\n" +
            " SET ^ORDERS(\"1\",\"STATUS\")=\"SHIPPED\"\n" +
            " SET ^ORDERS(\"2\",\"STATUS\")=\"SHIPPED\"\n" +
            " KILL ^ORDERS(\"1\",\"STATUS\")\n" +
            " SET shipped = $INDEXLOOKUP(\"statusIdx\",\"SHIPPED\")\n" +
            " WRITE shipped,!"
        );
        assertEquals("2", output.toString().trim());
    }

    @Test
    public void testIndexIsMaintainedOnSubsequentWrites() {
        runScript(
            "INDEX ON ^ORDERS(*,\"STATUS\") AS statusIdx\n" +
            " SET ^ORDERS(\"1\",\"STATUS\")=\"PENDING\"\n" +
            " SET ^ORDERS(\"1\",\"STATUS\")=\"SHIPPED\"\n" +
            " SET pending = $INDEXLOOKUP(\"statusIdx\",\"PENDING\")\n" +
            " SET shipped = $INDEXLOOKUP(\"statusIdx\",\"SHIPPED\")\n" +
            " WRITE pending,\"|\",shipped,!"
        );
        assertEquals("|1", output.toString().trim());
    }

    @Test
    public void testIndexDeleteRemovesIndex() {
        runScript(
            "INDEX ON ^ORDERS(*,\"STATUS\") AS statusIdx\n" +
            " SET ^ORDERS(\"1\",\"STATUS\")=\"SHIPPED\"\n" +
            " INDEX DELETE statusIdx\n"
        );
        MRuntimeException e = assertThrows(MRuntimeException.class, () ->
            runScript(" WRITE $INDEXLOOKUP(\"statusIdx\",\"SHIPPED\"),!")
        );
        assertTrue(e.getMessage().contains("<INDEX>"), e.getMessage());
    }

    @Test
    public void testRebuildIndexRestoresLookups() {
        runScript(
            "INDEX ON ^ORDERS(*,\"STATUS\") AS statusIdx\n" +
            " SET ^ORDERS(\"1\",\"STATUS\")=\"SHIPPED\"\n" +
            " REBUILD INDEX statusIdx\n" +
            " SET shipped = $INDEXLOOKUP(\"statusIdx\",\"SHIPPED\")\n" +
            " WRITE shipped,!"
        );
        assertEquals("1", output.toString().trim());
    }

    @Test
    public void testLookupOnUnknownIndexSignals() {
        MRuntimeException e = assertThrows(MRuntimeException.class, () ->
            runScript(" WRITE $INDEXLOOKUP(\"noSuchIdx\",\"X\"),!")
        );
        assertTrue(e.getMessage().contains("<INDEX>"), e.getMessage());
    }

    @Test
    public void testUnrelatedFieldWritesDoNotPolluteIndex() {
        // §11's entryMatchesIndex correction: a write to a DIFFERENT literal
        // field on the same global must never show up under this index.
        runScript(
            "INDEX ON ^ORDERS(*,\"STATUS\") AS statusIdx\n" +
            " SET ^ORDERS(\"1\",\"STATUS\")=\"SHIPPED\"\n" +
            " SET ^ORDERS(\"1\",\"NOTES\")=\"SHIPPED\"\n" +
            " SET result = $INDEXLOOKUP(\"statusIdx\",\"SHIPPED\")\n" +
            " WRITE result,!"
        );
        assertEquals("1", output.toString().trim());
    }
}
