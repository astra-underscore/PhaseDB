package com.phase;

import com.phase.api.ApiServer;
import com.phase.db.PhaseDB;

import java.util.ArrayList;
import java.util.List;

/**
 * Process entry point. By default this is just the REPL (see {@link Repl}).
 * Passing {@code --console} (optionally with {@code --port <n>}) launches
 * the web console's API server (see {@link ApiServer}) against the same
 * {@link PhaseDB} instead:
 *
 * <pre>
 *   java -jar phase-db.jar --console [--port 8080] [dbPath]
 * </pre>
 */
public class Main {

    private static final String DEFAULT_DB_PATH = "/tmp/phasem.db";
    private static final int DEFAULT_PORT = 8080;

    public static void main(String[] args) throws Exception {
        boolean console = false;
        int port = DEFAULT_PORT;
        List<String> rest = new ArrayList<>();

        for (int i = 0; i < args.length; i++) {
            String a = args[i];
            if (a.equals("--console") || a.equals("-c")) {
                console = true;
            } else if (a.equals("--port") || a.equals("-p")) {
                if (i + 1 >= args.length) {
                    System.err.println("--port requires a value");
                    System.exit(1);
                    return;
                }
                port = Integer.parseInt(args[++i]);
            } else if (a.equals("-q") || a.equals("--quiet")) {
                // Recognized here only so it can never be mistaken for a db
                // path below; Repl.main (below) re-parses it for real.
            } else {
                rest.add(a);
            }
        }

        if (!console) {
            Repl.main(args);
            return;
        }

        String dbPath = rest.isEmpty() ? DEFAULT_DB_PATH : rest.get(0);
        PhaseDB db = PhaseDB.open(dbPath);
        new ApiServer(db).start(port);
        System.out.println("PhaseDB console + API listening on http://localhost:" + port);
        System.out.println("Database: " + dbPath);
    }
}
