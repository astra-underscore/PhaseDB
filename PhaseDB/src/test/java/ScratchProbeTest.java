import com.phase.db.PhaseDB;
import com.phase.db.lang.Interpreter;
import com.phase.db.lang.RoutineBuilder;
import com.phase.db.lang.Stmt;
import java.io.File;
import org.junit.jupiter.api.Test;

public class ScratchProbeTest {

    private void runScript(String script, String dbFile) throws Exception {
        File f = new File(dbFile);
        if (f.exists()) f.delete();
        PhaseDB db = PhaseDB.open(f.getAbsolutePath());
        StringBuilder output = new StringBuilder();
        Interpreter interp = new Interpreter(db, output);
        try {
            Stmt.Routine r = RoutineBuilder.build("TEST", script);
            interp.runFromLine(r, 0);
            System.out.println("=== OUTPUT ===\n" + output);
        } catch (Exception e) {
            System.out.println("=== OUTPUT SO FAR ===\n" + output);
            System.out.println(
                "=== EXCEPTION: " + e.getClass() + ": " + e.getMessage()
            );
        } finally {
            db.close();
            f.delete();
        }
    }

    @Test
    public void nestedTransaction() throws Exception {
        runScript(
            " TRANSACTION\n" +
                " SET ^A=1\n" +
                " TRANSACTION\n" +
                " SET ^B=2\n" +
                " END TRANSACTION\n" +
                " SET ^C=3\n" +
                " END TRANSACTION\n" +
                " WRITE ^A,\",\",^B,\",\",^C,!\n",
            "/tmp/scratch_nested_tx.db"
        );
    }

    @Test
    public void timeTravelUndefined() throws Exception {
        runScript(
            " SET ^A(1)=\"x\"\n" +
                " WRITE $DATA(^[1]A(1)),!\n" +
                " WRITE $DATA(^[1]A(99)),!\n" +
                " WRITE ^[1]A(99),!\n",
            "/tmp/scratch_tt_undef.db"
        );
    }

    @Test
    public void setOnReadonly() throws Exception {
        runScript(
            " SET ^A(1)=\"x\"\n" + " SET ^[1]A(1)=\"y\"\n",
            "/tmp/scratch_tt_readonly.db"
        );
    }

    @Test
    public void catchBinding() throws Exception {
        runScript(
            " DO\n" +
                " SIGNAL <OOPS>(reason: \"bad\", code: \"42\")\n" +
                " CATCH <OOPS> AS e\n" +
                " WRITE e(\"message\"),!\n" +
                " WRITE e(\"reason\"),\" \",e(\"code\"),!\n" +
                " END DO\n",
            "/tmp/scratch_catch.db"
        );
    }

    @Test
    public void uncaughtSignalMessage() throws Exception {
        runScript(
            " SIGNAL <BOOM>(x: \"1\", y: \"2\")\n",
            "/tmp/scratch_uncaught.db"
        );
    }

    @Test
    public void orderNotImpl() throws Exception {
        runScript(
            " SET ^A(1)=\"x\"\n" + " SET I=$ORDER(^[1]A(I))\n" + " WRITE I,!\n",
            "/tmp/scratch_order_notimpl.db"
        );
    }

    @Test
    public void lockAdvisory() throws Exception {
        runScript(
            " LOCK +^ORDERS(1)\n" +
                " LOCK +^ORDERS(1)\n" +
                " SET ^ORDERS(1)=\"still writable despite lock\"\n" +
                " WRITE ^ORDERS(1),!\n" +
                " LOCK -^ORDERS(1)\n" +
                " LOCK -^ORDERS(1)\n" +
                " KILL ^ORDERS(1)\n" +
                " WRITE $DATA(^ORDERS(1)),!\n",
            "/tmp/scratch_lock.db"
        );
    }

    @Test
    public void conflictSignalDirectly() throws Exception {
        runScript(
            " SET ^A=\"orig\"\n" +
                " WRITE $TX,!\n" +
                " TRANSACTION\n" +
                " SET ^A EXPECTING 999999 = \"new\"\n" +
                " END TRANSACTION\n" +
                " WRITE \"after\",!\n",
            "/tmp/scratch_conflict.db"
        );
    }

    @Test
    public void isolateNewSetLine() throws Exception {
        runScript(
            " NEW want SET want=999999\n" + " WRITE want,!\n",
            "/tmp/scratch_isolate1.db"
        );
    }

    @Test
    public void isolateExpectingLine() throws Exception {
        runScript(
            " SET ^A=\"orig\"\n" +
                " SET want=999999\n" +
                " TRANSACTION\n" +
                " SET ^A EXPECTING want=\"new\"\n" +
                " END TRANSACTION\n",
            "/tmp/scratch_isolate2.db"
        );
    }

    @Test
    public void transactionHandleRetryOnConflict() throws Exception {
        runScript(
            " SET ^A=\"orig\"\n" +
                " NEW want SET want=999999\n" +
                " TRANSACTION\n" +
                " SET ^A EXPECTING want=\"new\"\n" +
                " WRITE \"committed\",!\n" +
                " HANDLE <CONFLICT> AS c\n" +
                " WRITE \"conflict: \",c(\"detail\"),!\n" +
                " SET want=$TX\n" +
                " RETRY\n" +
                " END TRANSACTION\n" +
                " WRITE \"final A=\",^A,!\n",
            "/tmp/scratch_tx_retry.db"
        );
    }

    @Test
    public void txIntrinsicAndTimeTravelByExpr() throws Exception {
        runScript(
            " SET ^ORDERS(1)=\"first\"\n" +
                " WRITE \"tx after first set = \",$TX,!\n" +
                " SET ^ORDERS(1)=\"second\"\n" +
                " WRITE \"tx after second set = \",$TX,!\n" +
                " NEW TX SET TX=1\n" +
                " WRITE \"as of tx1: \",^[TX]ORDERS(1),!\n" +
                " WRITE \"live: \",^ORDERS(1),!\n",
            "/tmp/scratch_tx_intrinsic.db"
        );
    }
}
