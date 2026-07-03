package com.phase.api;

import com.phase.db.PhaseDB;
import com.phase.db.model.ChildInfo;
import com.phase.db.model.NumericSub;
import com.phase.db.model.Subscript;
import com.phase.db.model.SubscriptPath;

import io.javalin.Javalin;
import io.javalin.config.RoutesConfig;
import io.javalin.http.staticfiles.Location;

import java.io.File;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * The web console's HTTP API — a thin JSON layer directly over {@link
 * PhaseDB}'s existing read primitives ({@code listGlobals}, {@code
 * listChildren}, {@code data}, {@code get}, {@code getMeta}, {@code
 * getHistory}) plus one write door, {@code /api/command}, which is the
 * *only* door: every mutation goes through {@link ConsoleSession}, i.e.
 * through the real Phase interpreter, exactly the way a REPL user would
 * type {@code SET}/{@code KILL}. There is deliberately no
 * "PUT /api/node"-style raw value-write endpoint — {@code SET} on a global
 * *is* the write, per the language handbook, and the console shouldn't
 * open a second, DML-engine-bypassing way to do it.
 *
 * <p>Serves the built console UI itself as static files from the classpath
 * ({@code src/main/resources/public}) on the same Javalin instance and
 * port as the API, so there is exactly one process, one port, and no CORS
 * configuration to maintain — see {@code Phase-console/README.md}.
 */
public final class ApiServer {

    private final PhaseDB db;
    private final ConsoleSession session;
    private Javalin app;

    public ApiServer(PhaseDB db) {
        this.db = db;
        this.session = new ConsoleSession(db);
    }

    public ApiServer start(int port) {
        app = Javalin.create(config -> {
            config.staticFiles.add("/public", Location.CLASSPATH);

            config.routes.exception(Exception.class, (e, ctx) -> {
                ctx.status(400);
                ctx.json(Map.of("error", String.valueOf(e.getMessage())));
            });

            registerRoutes(config.routes);
        });

        app.start(port);
        return this;
    }

    public void stop() {
        if (app != null) app.stop();
    }

    // -----------------------------------------------------------------------
    // Routes
    // -----------------------------------------------------------------------

    private void registerRoutes(RoutesConfig app) {
        app.get("/api/stats", ctx -> {
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("dbPath", db.filePath);
            out.put("dbFileSizeBytes", new File(db.filePath).length());
            out.put("txId", db.currentTxId());
            out.put("globalCount", db.listGlobals().size());
            out.put("blobCount", db.listBlobsDetailed().size());
            ctx.json(out);
        });

        app.get("/api/globals", ctx -> {
            List<String> globals = new ArrayList<>(db.listGlobals());
            Collections.sort(globals);
            ctx.json(Map.of("globals", globals));
        });

        // Tree browsing: a single endpoint doubles as both "list every global"
        // (global == null, the forest's roots) and "list a node's immediate
        // children" (global set, path optional/ROOT), so the frontend's tree
        // widget can treat both cases as one recursive "expand this node" call.
        app.post("/api/tree/children", ctx -> {
            TreeRequest req = ctx.bodyAsClass(TreeRequest.class);
            List<TreeNode> children;
            if (req.global == null || req.global.isBlank()) {
                children = globalRoots();
            } else {
                SubscriptPath path = toPath(req.path);
                children = new ArrayList<>();
                for (ChildInfo c : db.listChildren(req.global, path)) {
                    Subscript last = c.path().last();
                    children.add(new TreeNode(
                        last.asString(),
                        last instanceof NumericSub,
                        false,
                        c.hasValue(),
                        c.hasChildren()
                    ));
                }
            }
            ctx.json(Map.of("children", children));
        });

        app.post("/api/node", ctx -> {
            NodeRequest req = ctx.bodyAsClass(NodeRequest.class);
            requireGlobal(req.global);
            SubscriptPath path = toPath(req.path);
            int d = db.data(req.global, path);
            boolean hasValue = (d & 1) != 0;
            boolean hasChildren = d >= 10;
            String value = hasValue ? db.get(req.global, path) : null;
            Map<String, Object> meta = hasValue ? db.getMeta(req.global, path) : null;

            Map<String, Object> out = new LinkedHashMap<>();
            out.put("global", req.global);
            out.put("path", req.path == null ? List.of() : req.path);
            out.put("exists", d != 0);
            out.put("hasValue", hasValue);
            out.put("hasChildren", hasChildren);
            out.put("value", value);
            out.put("tx", meta == null ? null : meta.get("tx"));
            out.put("ts", meta == null ? null : meta.get("ts"));
            ctx.json(out);
        });

        app.post("/api/node/history", ctx -> {
            NodeRequest req = ctx.bodyAsClass(NodeRequest.class);
            requireGlobal(req.global);
            SubscriptPath path = toPath(req.path);
            List<Map<String, Object>> history = db.getHistory(req.global, path);
            ctx.json(Map.of("history", history));
        });

        // Time travel (handbook Part VII): a read-only snapshot of one node as of
        // a past transaction id or timestamp, backed directly by PhaseDB's own
        // getAsOf/getMetaAsOf/dataAsOf — the same replay-based primitives that
        // back `^[expr]GLOBAL(...)` at the language level, just exposed as
        // structured JSON instead of requiring the caller to build M source.
        app.post("/api/node/asof", ctx -> {
            AsOfRequest req = ctx.bodyAsClass(AsOfRequest.class);
            requireGlobal(req.global);
            if ((req.tx == null) == (req.ts == null)) throw new IllegalArgumentException(
                "exactly one of \"tx\" or \"ts\" is required"
            );
            SubscriptPath path = toPath(req.path);
            Instant ts = req.ts == null ? null : parseFlexibleInstant(req.ts);

            int d = db.dataAsOf(req.global, path, req.tx, ts);
            boolean hasValue = (d & 1) != 0;
            boolean hasChildren = d >= 10;
            String value = hasValue ? db.getAsOf(req.global, path, req.tx, ts) : null;
            Map<String, Object> meta = hasValue ? db.getMetaAsOf(req.global, path, req.tx, ts) : null;

            Map<String, Object> out = new LinkedHashMap<>();
            out.put("global", req.global);
            out.put("path", req.path == null ? List.of() : req.path);
            out.put("asOfTx", req.tx);
            out.put("asOfTs", req.ts);
            out.put("exists", d != 0);
            out.put("hasValue", hasValue);
            out.put("hasChildren", hasChildren);
            out.put("value", value);
            out.put("revTx", meta == null ? null : meta.get("tx"));
            out.put("revTs", meta == null ? null : meta.get("ts"));
            ctx.json(out);
        });

        app.post("/api/command", ctx -> {
            CommandRequest req = ctx.bodyAsClass(CommandRequest.class);
            ConsoleSession.Result result = session.submit(req.command);
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("ok", result.ok());
            out.put("output", result.output());
            out.put("value", result.value());
            out.put("error", result.error());
            ctx.json(out);
        });

        app.post("/api/command/reset", ctx -> {
            session.reset();
            ctx.json(Map.of("ok", true));
        });
    }

    // -----------------------------------------------------------------------
    // Helpers
    // -----------------------------------------------------------------------

    /** The forest's roots: every global, dressed as a {@link TreeNode} so the
     *  tree widget doesn't need a special case for the top level. */
    private List<TreeNode> globalRoots() {
        List<String> globals = new ArrayList<>(db.listGlobals());
        Collections.sort(globals);
        List<TreeNode> out = new ArrayList<>(globals.size());
        for (String g : globals) {
            int d = db.data(g, SubscriptPath.ROOT);
            out.add(new TreeNode(g, false, true, (d & 1) != 0, d >= 10));
        }
        return out;
    }

    private static SubscriptPath toPath(List<String> segments) {
        if (segments == null || segments.isEmpty()) return SubscriptPath.ROOT;
        return SubscriptPath.ofStrings(segments.toArray(new String[0]));
    }

    private static void requireGlobal(String global) {
        if (global == null || global.isBlank()) throw new IllegalArgumentException(
            "\"global\" is required"
        );
    }

    /**
     * Same normalization {@code Interpreter}'s time-travel bracket applies
     * (space → 'T', append 'Z' if no offset) plus one extra allowance for
     * an HTML {@code <input type="datetime-local">} value, which omits
     * seconds entirely ("2024-01-01T00:00").
     */
    private static Instant parseFlexibleInstant(String s) {
        String t = s.trim();
        if (t.contains(" ") && !t.contains("T")) t = t.replace(" ", "T");
        if (t.matches("\\d{4}-\\d{2}-\\d{2}T\\d{2}:\\d{2}")) t = t + ":00";
        if (!t.endsWith("Z") && t.contains("T")) t = t + "Z";
        try {
            return Instant.parse(t);
        } catch (DateTimeParseException ex) {
            throw new IllegalArgumentException("Invalid timestamp: " + s);
        }
    }

    // -----------------------------------------------------------------------
    // Request/response shapes
    // -----------------------------------------------------------------------

    /** One node in the tree view — either a global root ({@code isGlobal}) or a real subscript. */
    public record TreeNode(
        String segment,
        boolean numeric,
        boolean isGlobal,
        boolean hasValue,
        boolean hasChildren
    ) {}

    /** Body of {@code POST /api/tree/children}. {@code global == null} asks for the list of globals. */
    public static final class TreeRequest {
        public String global;
        public List<String> path;
    }

    /** Body of {@code POST /api/node} and {@code POST /api/node/history}. */
    public static final class NodeRequest {
        public String global;
        public List<String> path;
    }

    /** Body of {@code POST /api/node/asof}. Exactly one of {@code tx}/{@code ts} must be set. */
    public static final class AsOfRequest {
        public String global;
        public List<String> path;
        public Long tx;
        public String ts;
    }

    /** Body of {@code POST /api/command}. */
    public static final class CommandRequest {
        public String command;
    }
}
