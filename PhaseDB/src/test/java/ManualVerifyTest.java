import com.phase.db.PhaseDB;
import com.phase.db.lang.Interpreter;
import com.phase.db.lang.RoutineBuilder;
import com.phase.db.lang.Stmt;
import java.io.File;

public class ManualVerifyTest {

    public static void main(String[] args) throws Exception {
        run(
            "tagparams",
            String.join(
                "\n",
                "MAIN",
                " SET X=1",
                " DO GREET(\"World\",2)",
                " WRITE \"back, X=\",X,!",
                " QUIT",
                "GREET(name,times)",
                " NEW I",
                " FOR I=1:1:times WRITE \"Hello, \",name,\"!\",!",
                " QUIT"
            )
        );

        run(
            "newrestore",
            String.join(
                "\n",
                "MAIN",
                " SET X=1",
                " DO INNER",
                " WRITE \"after INNER, X=\",X,!",
                " QUIT",
                "INNER",
                " NEW X",
                " SET X=99",
                " WRITE \"in INNER, X=\",X,!",
                " QUIT"
            )
        );

        run(
            "postcond",
            String.join(
                "\n",
                "MAIN",
                " SET X=5",
                " WRITE \"a\":X>10,!",
                " WRITE \"b\":X>1,!",
                " QUIT"
            )
        );

        run(
            "zeroargwrite",
            String.join(
                "\n",
                "MAIN",
                " WRITE  WRITE \"after zero-arg write\",!",
                " QUIT"
            )
        );

        run(
            "writetab",
            String.join("\n", "MAIN", " WRITE \"AB\",?5,\"C\",!", " QUIT")
        );

        run(
            "interp_mask",
            String.join(
                "\n",
                "MAIN",
                " SET X=42",
                " WRITE \"val={X:9(4)}\",!",
                " QUIT"
            )
        );

        run(
            "kill_local_subscript",
            String.join(
                "\n",
                "MAIN",
                " SET A=1",
                " SET A(1)=\"x\"",
                " SET A(2)=\"y\"",
                " WRITE $DATA(A),\" \",$DATA(A(1)),!",
                " KILL A(1)",
                " WRITE $DATA(A),\" \",$DATA(A(1)),\" \",$DATA(A(2)),!",
                " QUIT"
            )
        );

        run(
            "gget",
            String.join(
                "\n",
                "MAIN",
                " WRITE $GET(NOTDEFINED),\"|\",$GET(NOTDEFINED,\"dflt\"),!",
                " QUIT"
            )
        );
    }

    static void run(String name, String src) throws Exception {
        String dbPath = "/tmp/manualverify_" + name + ".db";
        new File(dbPath).delete();
        PhaseDB db = PhaseDB.open(dbPath);
        StringBuilder out = new StringBuilder();
        Interpreter interp = new Interpreter(db, out);
        Stmt.Routine r = RoutineBuilder.build("MAIN", src);
        interp.runFromTag(r, "MAIN");
        db.close();
        System.out.println("=== " + name + " ===");
        System.out.print(out);
        System.out.println("--- end ---");
    }
}
