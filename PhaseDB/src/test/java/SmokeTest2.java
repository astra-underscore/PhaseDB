import com.phase.db.PhaseDB;
import com.phase.db.lang.*;

public class SmokeTest2 {
    public static void main(String[] args) throws Exception {
        String dbPath = "/tmp/smoke2.db";
        new java.io.File(dbPath).delete();
        PhaseDB db = PhaseDB.open(dbPath);

        String src = String.join("\n",
            "MAIN",
            " SET ^ITEM(1)=\"apple\"",
            " SET ^ITEM(2)=\"banana\"",
            " SET ^ITEM(3)=\"cherry\"",
            " SET I=\"\"",
            " FOR  SET I=$ORDER(^ITEM(I)) QUIT:I=\"\"  WRITE I,\":\",^ITEM(I),!",
            " SET TX1=^ITEM(1)",
            " WRITE \"before overwrite, ITEM(1)=\",^ITEM(1),!",
            " SET ^ITEM(1)=\"apple-v2\"",
            " WRITE \"after overwrite, ITEM(1)=\",^ITEM(1),!",
            " SET ^SUB(1,\"A\")=\"a\"",
            " SET ^SUB(1,\"B\")=\"b\"",
            " WRITE \"data before subtree kill=\",$DATA(^SUB(1)),!",
            " KILL ^SUB(1)",
            " WRITE \"data after subtree kill=\",$DATA(^SUB(1)),!",
            " WRITE \"2+3*4=\",2+3*4,!",
            " WRITE \"1=1.0 is \",(1=1.0),!",
            " WRITE \"NOT-EQ test: 5'=6 is \",(5'=6),!",
            " QUIT"
        );

        Stmt.Routine routine = RoutineBuilder.build("MAIN", src);
        Interpreter interp = new Interpreter(db);
        interp.runFromTag(routine, "MAIN");
        System.out.print(interp.output());

        // Time travel: read ^ITEM(1) as of tx 1 (before the overwrite)
        long txAfterFirstSet = 1; // first SET committed as tx 1
        String travelSrc = String.join("\n",
            "TR",
            " SET TX=1",
            " WRITE \"time-traveled ITEM(1)@tx1=\",^[TX]ITEM(1),!",
            " QUIT"
        );
        Stmt.Routine tr = RoutineBuilder.build("TR", travelSrc);
        Interpreter interp2 = new Interpreter(db);
        interp2.runFromTag(tr, "TR");
        System.out.print(interp2.output());

        db.close();

        String out = interp.output();
        System.out.println(out.contains("1:apple") && out.contains("2:banana") && out.contains("3:cherry")
            ? "PASS: $ORDER traversal" : "FAIL: $ORDER traversal");
        System.out.println(out.contains("data before subtree kill=11") ? "PASS: $DATA=11 before kill" : "FAIL: $DATA before kill, got: " + out);
        System.out.println(out.contains("data after subtree kill=0") ? "PASS: $DATA=0 after subtree kill" : "FAIL: $DATA after kill");
        System.out.println(out.contains("2+3*4=20") ? "PASS: left-to-right no precedence" : "FAIL: precedence");
        System.out.println(out.contains("1=1.0 is 0") ? "PASS: canonical-number equality" : "FAIL: canonical equality");
        System.out.println(out.contains("NOT-EQ test: 5'=6 is 1") ? "PASS: apostrophe-negation" : "FAIL: apostrophe-negation");
        System.out.println(interp2.output().contains("time-traveled ITEM(1)@tx1=apple") ? "PASS: time travel" : "FAIL: time travel, got: " + interp2.output());
    }
}
