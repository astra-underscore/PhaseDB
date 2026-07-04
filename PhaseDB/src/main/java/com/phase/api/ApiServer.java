package com.phase.api;

import com.phase.db.PhaseDB;
import com.phase.db.model.ChildInfo;
import com.phase.db.model.NumericSub;
import com.phase.db.model.StringSub;
import com.phase.db.model.Subscript;
import com.phase.db.model.SubscriptPath;
import io.javalin.Javalin;
import io.javalin.config.RoutesConfig;
import io.javalin.http.staticfiles.Location;
import java.io.File;
import java.io.IOException;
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

            config.bundledPlugins.enableCors(corsPluginConfig -> {
                corsPluginConfig.addRule(it -> {
                    it.allowHost("http://localhost:5173", "http://127.0.0.1:5173");
                });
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
                    children.add(
                        new TreeNode(
                            last.asString(),
                            last instanceof NumericSub,
                            false,
                            c.hasValue(),
                            c.hasChildren()
                        )
                    );
                }
            }
            ctx.json(Map.of("children", children));
        });

        // Time-traveled counterpart to /api/tree/children (handbook Part VII):
        // a node's immediate children as they stood at a past tx/timestamp,
        // backed directly by PhaseDB.listChildrenAsOf. This is what lets the
        // Time Travel dialog's result be drilled into recursively — e.g.
        // browsing ^ORDERS as of tx 100 and seeing customer 4 (since killed)
        // still listed, then expanding into ITS children as of that same tx —
        // rather than only showing one node's own value/existence at a time.
        // global == null/blank lists every global as of that point instead of
        // one node's children, mirroring /api/tree/children's own root case.
        app.post("/api/tree/children/asof", ctx -> {
            TreeAsOfRequest req = ctx.bodyAsClass(TreeAsOfRequest.class);
            if (
                (req.tx == null) == (req.ts == null)
            ) throw new IllegalArgumentException(
                "exactly one of \"tx\" or \"ts\" is required"
            );
            Instant ts = req.ts == null ? null : parseFlexibleInstant(req.ts);
            List<TreeNode> children;
            if (req.global == null || req.global.isBlank()) {
                children = globalRootsAsOf(req.tx, ts);
            } else {
                SubscriptPath path = toPath(req.path);
                children = new ArrayList<>();
                for (ChildInfo c : db.listChildrenAsOf(req.global, path, req.tx, ts)) {
                    Subscript last = c.path().last();
                    children.add(
                        new TreeNode(
                            last.asString(),
                            last instanceof NumericSub,
                            false,
                            c.hasValue(),
                            c.hasChildren()
                        )
                    );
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
            Map<String, Object> meta = hasValue
                ? db.getMeta(req.global, path)
                : null;

            Map<String, Object> out = new LinkedHashMap<>();
            out.put("global", req.global);
            out.put("path", req.path == null ? List.of() : req.path);
            out.put("typedPath", req.path == null ? List.of() : req.path);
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
            if (
                (req.tx == null) == (req.ts == null)
            ) throw new IllegalArgumentException(
                "exactly one of \"tx\" or \"ts\" is required"
            );
            SubscriptPath path = toPath(req.path);
            Instant ts = req.ts == null ? null : parseFlexibleInstant(req.ts);

            int d = db.dataAsOf(req.global, path, req.tx, ts);
            boolean hasValue = (d & 1) != 0;
            boolean hasChildren = d >= 10;
            String value = hasValue
                ? db.getAsOf(req.global, path, req.tx, ts)
                : null;
            Map<String, Object> meta = hasValue
                ? db.getMetaAsOf(req.global, path, req.tx, ts)
                : null;

            Map<String, Object> out = new LinkedHashMap<>();
            out.put("global", req.global);
            out.put("path", req.path == null ? List.of() : req.path);
            out.put("typedPath", req.path == null ? List.of() : req.path);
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

    /**
     * Time-traveled counterpart to {@link #globalRoots}. There is no
     * as-of variant of {@code listGlobals} itself — the set of global
     * *names* PhaseDB knows about is a live-index concept, not something
     * replayed per point in time — so this reuses the current name list
     * and asks {@link PhaseDB#dataAsOf} whether each one had anything live
     * at {@code asOfTx}/{@code asOfTs}. A global with nothing live at that
     * point (e.g. created after the cutoff) is omitted, exactly like
     * {@link PhaseDB#listChildrenAsOf} already omits a dead child — this
     * keeps "browse the forest as of tx 100" from showing roots that
     * didn't exist yet.
     */
    private List<TreeNode> globalRootsAsOf(Long asOfTx, Instant asOfTs) throws IOException {
        List<String> globals = new ArrayList<>(db.listGlobals());
        Collections.sort(globals);
        List<TreeNode> out = new ArrayList<>(globals.size());
        for (String g : globals) {
            int d = db.dataAsOf(g, SubscriptPath.ROOT, asOfTx, asOfTs);
            if (d == 0) continue;
            out.add(new TreeNode(g, false, true, (d & 1) != 0, d >= 10));
        }
        return out;
    }

    private static SubscriptPath toPath(List<PathSegment> segments) {
        if (segments == null || segments.isEmpty()) return SubscriptPath.ROOT;
        List<Subscript> out = new ArrayList<>(segments.size());
        for (PathSegment s : segments) {
            if (s == null) throw new IllegalArgumentException(
                "path segment cannot be null"
            );
            if (s.segment == null) throw new IllegalArgumentException(
                "path segment string cannot be null"
            );
            out.add(
                s.numeric
                    ? new NumericSub(
                          new java.math.BigDecimal(s.segment),
                          s.segment
                      )
                    : new StringSub(s.segment)
            );
        }
        return SubscriptPath.of(out);
    }

    private static void requireGlobal(String global) {
        if (
            global == null || global.isBlank()
        ) throw new IllegalArgumentException("\"global\" is required");
    }

    /**
     * Same normalization {@code Interpreter}'s time-travel bracket applies
     * (space → 'T', append 'Z' if no offset) plus two web-console-friendly
     * allowances:
     *
     * <ul>
     *   <li>{@code datetime-local} values may omit seconds entirely
     *       ({@code 2024-01-01T00:00}); these are interpreted as the END of
     *       that minute, not its start, so a user picking a minute sees every
     *       revision committed during that minute.</li>
     *   <li>Second-precision timestamps with no fractional part are likewise
     *       interpreted as the END of that second, which makes second-granular
     *       UI controls useful against nanosecond-stamped WAL commits.</li>
     * </ul>
     */
    private static Instant parseFlexibleInstant(String s) {
        String t = s.trim();
        if (t.contains(" ") && !t.contains("T")) t = t.replace(" ", "T");

        if (t.matches("\\d{4}-\\d{2}-\\d{2}T\\d{2}:\\d{2}")) {
            t = t + ":59.999999999";
        } else if (t.matches("\\d{4}-\\d{2}-\\d{2}T\\d{2}:\\d{2}:\\d{2}")) {
            t = t + ".999999999";
        }

        if (
            !t.endsWith("Z") &&
            t.contains("T") &&
            !t.matches(".*[+-]\\d{2}:\\d{2}$")
        ) {
            t = t + "Z";
        }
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

    public static final class PathSegment {

        public String segment;
        public boolean numeric;
    }

    /** Body of {@code POST /api/tree/children}. {@code global == null} asks for the list of globals. */
    public static final class TreeRequest {

        public String global;
        public List<PathSegment> path;
    }

    /** Body of {@code POST /api/tree/children/asof}. Exactly one of {@code tx}/{@code ts} must be set; {@code global == null} asks for the list of globals as of that point. */
    public static final class TreeAsOfRequest {

        public String global;
        public List<PathSegment> path;
        public Long tx;
        public String ts;
    }

    /** Body of {@code POST /api/node} and {@code POST /api/node/history}. */
    public static final class NodeRequest {

        public String global;
        public List<PathSegment> path;
    }

    /** Body of {@code POST /api/node/asof}. Exactly one of {@code tx}/{@code ts} must be set. */
    public static final class AsOfRequest {

        public String global;
        public List<PathSegment> path;
        public Long tx;
        public String ts;
    }

    /** Body of {@code POST /api/command}. */
    public static final class CommandRequest {

        public String command;
    }
}
