import com.phase.db.PhaseDB;
import com.phase.db.lang.*;

public class SmokeTest {
    public static void main(String[] args) throws Exception {
        String dbPath = "/tmp/smoke.db";
        new java.io.File(dbPath).delete();
        PhaseDB db = PhaseDB.open(dbPath);

        String src = String.join("\n",
            "MAIN ; entry point",
            " NEW I,SUM",
            " SET SUM=0",
            " FOR I=1:1:5 SET SUM=SUM+I",
            " WRITE \"SUM=\",SUM,!",
            " SET ^ORDERS(1,\"PRICE\")=100",
            " SET ^ORDERS(1,\"NOTES\")=\"hello\"",
            " WRITE \"price=\",^ORDERS(1,\"PRICE\"),!",
            " WRITE \"data(1)=\",$DATA(^ORDERS(1)),!",
            " IF ^ORDERS(1,\"PRICE\")>50 WRITE \"expensive\",! ELSE  WRITE \"cheap\",!",
            " DO SUB",
            " WRITE \"back in MAIN, X=\",X,!",
            " KILL ^ORDERS(1,\"NOTES\")",
            " WRITE \"data(1) after kill notes=\",$DATA(^ORDERS(1)),!",
            " QUIT",
            "SUB ; subroutine",
            " SET X=42",
            " WRITE \"in SUB, X=\",X,!",
            " QUIT"
        );

        Stmt.Routine routine = RoutineBuilder.build("MAIN", src);
        Interpreter interp = new Interpreter(db);
        interp.runFromTag(routine, "MAIN");

        System.out.println("---- WRITE output ----");
        System.out.print(interp.output());
        System.out.println("---- end ----");

        // A couple of direct assertions
        String price = db.get("ORDERS", com.phase.db.model.SubscriptPath.ofStrings("1", "PRICE"));
        System.out.println("Direct PhaseDB read of ^ORDERS(1,\"PRICE\") = " + price);

        db.close();
        System.out.println(interp.output().contains("SUM=15") ? "PASS: FOR loop sum" : "FAIL: FOR loop sum");
        System.out.println(interp.output().contains("expensive") ? "PASS: IF/ELSE" : "FAIL: IF/ELSE");
        System.out.println(interp.output().contains("in SUB, X=42") ? "PASS: DO tag call" : "FAIL: DO tag call");
        System.out.println(interp.output().contains("back in MAIN, X=42") ? "PASS: locals process-global across DO" : "FAIL");
    }
}
