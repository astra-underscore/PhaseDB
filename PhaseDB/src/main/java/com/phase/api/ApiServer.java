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
 * The web console's HTTP API, a thin JSON layer directly over {@link
 * PhaseDB}'s existing read primitives ({@code listGlobals}, {@code
 * listChildren}, {@code data}, {@code get}, {@code getMeta}, {@code
 * getHistory}) plus one write door, {@code /api/command}, which is the
 * *only* door: every mutation goes through {@link ConsoleSession}, i.e.
 * through the real Phase interpreter, exactly the way a REPL user would
 * type {@code SET}/{@code KILL}. There is deliberately no
 * "PUT /api/node"-style raw value-write endpoint, {@code SET} on a global
 * *is* the write, per the language handbook, and the console shouldn't
 * open a second, DML-engine-bypassing way to do it.
 *
 * <p>Serves the built console UI itself as static files from the classpath
 * ({@code src/main/resources/public}) on the same Javalin instance and
 * port as the API, so there is exactly one process, one port, and no CORS
 * configuration to maintain, see {@code Phase-console/README.md}.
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

        // Secondary indexes (handbook §11): every declared index's durable
        // ^_IDXMETA(name,...) record in one pass, mirroring globalRoots()'s
        // own "walk the reserved bookkeeping global once, build a list"
        // shape. GLOBAL/WILDCARD-POS/STATUS/LAST-PATH are all written
        // unconditionally by Interpreter.execIndexDecl before backfill ever
        // starts (see that method), so every index this lists is guaranteed
        // to have all four, a partially-written record can only exist for
        // an index declaration that crashed mid-write, which is treated the
        // same way loadIndexesFromMetadata treats it: skipped rather than
        // surfaced half-populated.
        app.get("/api/indexes", ctx -> {
            ctx.json(Map.of("indexes", listIndexes()));
        });

        // Graph vertex discovery (handbook §10 / EDGE FROM.../PATH FROM...):
        // there is no vertex or graph registry anywhere in PhaseDB, and
        // EDGE FROM ^G(...) TO dst accepts an arbitrary subscript path
        // before appending "EDGES",dst, a graph can be as shallow as
        // ^G(vertex) (a single flat graph occupying the whole global, e.g.
        // a seed dataset's ^ORGCHART) or as deep as ^G(a,b,c,vertex). There
        // is no fixed "graph name" level, so this cannot be a fixed
        // two-level scan, it walks one level at a time from an arbitrary
        // path prefix and classifies each child independently:
        //   isVertex     -> this child has a real, non-empty EDGES child
        //                    (confirms "this IS a graph vertex with
        //                    outbound edges", not just an adjacent node).
        //   canDrillDown -> this child has children of its own at all, so
        //                    the caller can scan one level deeper from here
        //                    looking for vertices (a node can be neither,
        //                    both, or only one of these).
        // ?global=G&path=a,b,c (path omitted/blank = scan from the root).
        // Always bounded by `limit`; a vertex with zero outbound edges is
        // invisible to this scan by construction regardless of depth or
        // limit, there is nothing in storage to find it by short of
        // scanning every OTHER vertex's edge lists for it as a destination,
        // which this endpoint deliberately does not attempt.
        app.get("/api/graph/scan", ctx -> {
            String global = ctx.queryParam("global");
            requireGlobal(global);
            String pathParam = ctx.queryParam("path");
            List<String> path = (pathParam == null || pathParam.isBlank())
                ? List.of()
                : List.of(pathParam.split(","));
            int limit = 500;
            String limitParam = ctx.queryParam("limit");
            if (limitParam != null && !limitParam.isBlank()) {
                limit = Integer.parseInt(limitParam);
            }
            ctx.json(scanGraph(global, path, limit));
        });

        // A single vertex's real outbound edges + weights, see
        // graphEdges()'s doc. Used by the console's graph canvas to draw
        // actual connections once a vertex has been discovered via
        // /api/graph/scan, one vertex at a time (never a bulk/whole-graph
        // fetch, there is no bulk primitive to build one from, since
        // "the whole graph" isn't an enumerable concept without a
        // registry; the console accumulates a visual picture across
        // repeated calls to this endpoint as vertices are discovered).
        app.get("/api/graph/edges", ctx -> {
            String global = ctx.queryParam("global");
            requireGlobal(global);
            String vertex = ctx.queryParam("vertex");
            if (vertex == null || vertex.isBlank()) {
                throw new IllegalArgumentException("\"vertex\" is required");
            }
            String pathParam = ctx.queryParam("path");
            List<String> path = (pathParam == null || pathParam.isBlank())
                ? List.of()
                : List.of(pathParam.split(","));
            ctx.json(graphEdges(global, path, vertex));
        });

        // Graph traversal (handbook §10: PATH FROM/SHORTEST FROM ... TO ...
        // [LIMIT n]). Composes the exact same expression a REPL user would
        // type and runs it through the shared ConsoleSession, this is NOT
        // a second traversal implementation; Interpreter.bfs/dijkstra are
        // the only path-finding code that exists, this just gives it a
        // typed request/response instead of a raw string round-trip through
        // /api/command. Low session-pollution risk since PATH/SHORTEST are
        // pure expressions (no SET), so a bad vertex/graph name surfaces as
        // the same <SYNTAX>/<UNDEFINED> a console user would see typing it
        // directly, rather than silently no-opping.
        app.post("/api/graph/path", ctx -> {
            GraphPathRequest req = ctx.bodyAsClass(GraphPathRequest.class);
            requireGlobal(req.global);
            requireValidGlobalName(req.global);
            if (req.src == null || req.src.isBlank()) {
                throw new IllegalArgumentException("\"src\" is required");
            }
            if (req.dst == null || req.dst.isBlank()) {
                throw new IllegalArgumentException("\"dst\" is required");
            }
            List<String> graphPath = req.graphPath == null ? List.of() : req.graphPath;
            StringBuilder subs = new StringBuilder();
            for (String seg : graphPath) {
                subs.append(phaseStringLiteral(seg)).append(",");
            }
            subs.append(phaseStringLiteral(req.src));
            String verb = req.shortest ? "SHORTEST" : "PATH";
            String cmd = String.format(
                "%s FROM ^%s(%s) TO %s%s%s",
                verb,
                req.global,
                subs,
                phaseStringLiteral(req.dst),
                req.undirected ? " UNDIRECTED" : "",
                req.limit != null ? " LIMIT " + req.limit : ""
            );
            ConsoleSession.Result result = session.submit(cmd);
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("ok", result.ok());
            out.put("error", result.error());
            if (result.ok()) {
                String raw = result.value() == null ? "" : result.value();
                out.put(
                    "vertices",
                    raw.isEmpty() ? List.of() : List.of(raw.split(","))
                );
                out.put("found", !raw.isEmpty());
            } else {
                out.put("vertices", List.of());
                out.put("found", false);
            }
            ctx.json(out);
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
        // Time Travel dialog's result be drilled into recursively, e.g.
        // browsing ^ORDERS as of tx 100 and seeing customer 4 (since killed)
        // still listed, then expanding into ITS children as of that same tx,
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
        // getAsOf/getMetaAsOf/dataAsOf, the same replay-based primitives that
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
     * as-of variant of {@code listGlobals} itself, the set of global
     * *names* PhaseDB knows about is a live-index concept, not something
     * replayed per point in time, so this reuses the current name list
     * and asks {@link PhaseDB#dataAsOf} whether each one had anything live
     * at {@code asOfTx}/{@code asOfTs}. A global with nothing live at that
     * point (e.g. created after the cutoff) is omitted, exactly like
     * {@link PhaseDB#listChildrenAsOf} already omits a dead child, this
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

    /**
     * Reserved global secondary-index metadata lives under (handbook §11 /
     * Interpreter.IDXMETA_GLOBAL), kept as a literal here rather than
     * imported, since {@code Interpreter} does not expose it as a public
     * constant and this endpoint only ever reads it, never writes it (all
     * writes to {@code ^_IDXMETA} go through {@code INDEX ON}/{@code
     * REBUILD INDEX}/{@code INDEX DELETE} via the interpreter, per this
     * class's own no-bypass-the-DML-engine rule stated above).
     */
    private static final String IDXMETA_GLOBAL = "_IDXMETA";

    /**
     * Every declared index, in one pass over {@code ^_IDXMETA}'s immediate
     * children (each child is one index name). Skips a record missing
     * {@code GLOBAL}, {@code WILDCARD-POS}, or {@code STATUS}, per
     * {@code Interpreter.execIndexDecl}, all three are written together
     * before backfill starts, so an incomplete record only happens if a
     * declaration crashed mid-write; {@code Interpreter.
     * loadIndexesFromMetadata} treats that the same way (silently skipped)
     * rather than surfacing a half-populated index to a caller.
     * @throws IOException 
     */
    private List<IndexEntry> listIndexes() throws IOException {
        List<IndexEntry> out = new ArrayList<>();
        for (ChildInfo c : db.listChildren(IDXMETA_GLOBAL, SubscriptPath.ROOT)) {
            String indexName = c.path().last().asString();
            String globalName = db.get(
                IDXMETA_GLOBAL,
                SubscriptPath.ofStrings(indexName, "GLOBAL")
            );
            String wildcardStr = db.get(
                IDXMETA_GLOBAL,
                SubscriptPath.ofStrings(indexName, "WILDCARD-POS")
            );
            String status = db.get(
                IDXMETA_GLOBAL,
                SubscriptPath.ofStrings(indexName, "STATUS")
            );
            if (globalName == null || wildcardStr == null || status == null) continue;
            String lastPath = db.get(
                IDXMETA_GLOBAL,
                SubscriptPath.ofStrings(indexName, "LAST-PATH")
            );
            out.add(
                new IndexEntry(
                    indexName,
                    globalName,
                    Integer.parseInt(wildcardStr),
                    status,
                    lastPath
                )
            );
        }
        out.sort((a, b) -> a.name().compareTo(b.name()));
        return out;
    }

    /** The literal subscript every graph vertex's edge list is stored under, see Interpreter.edgesPath. */
    private static final String EDGES_SEGMENT = "EDGES";

    /**
     * See {@code /api/graph/scan}'s route comment for the per-child
     * classification and its inherent limits (no registry, so this is
     * pattern-matching over an ordinary global's tree shape at one level,
     * not a lookup).
     */
    private GraphScanResult scanGraph(String global, List<String> path, int limit) {
        List<Subscript> subs = new ArrayList<>(path.size());
        for (String p : path) subs.add(Subscript.of(p));
        SubscriptPath prefix = subs.isEmpty()
            ? SubscriptPath.ROOT
            : SubscriptPath.of(subs);
        List<GraphScanEntry> entries = new ArrayList<>();
        boolean truncated = false;
        for (ChildInfo c : db.listChildren(global, prefix)) {
            if (entries.size() >= limit) { truncated = true; break; }
            boolean canDrillDown = c.hasChildren();
            boolean isVertex = false;
            if (canDrillDown) {
                SubscriptPath edgesPath = c.path().child(Subscript.of(EDGES_SEGMENT));
                isVertex = db.data(global, edgesPath) >= 10; // EDGES itself must have children (the dst list)
            }
            entries.add(
                new GraphScanEntry(c.path().last().asString(), isVertex, canDrillDown)
            );
        }
        return new GraphScanResult(entries, truncated);
    }

    /**
     * One vertex's real outbound edges, with weight, the piece neither
     * {@code /api/graph/scan} (existence only) nor {@code /api/graph/path}
     * (a specific route) exposes, and what a real node-link visualization
     * needs to draw connections rather than just list discovered vertices.
     * Direct subscript read, same cost class as {@code /api/graph/scan},
     * NOT a traversal, and it does not follow inbound edges even if the
     * caller is building an undirected view; the console composes
     * undirectedness itself by also fetching each neighbour's own edges,
     * exactly as {@code Interpreter.neighbours}'s sibling-scan does
     * server-side for {@code PATH ... UNDIRECTED}.
     * @throws IOException 
     */
    private GraphEdgesResult graphEdges(String global, List<String> prefix, String vertex) throws IOException {
        List<Subscript> subs = new ArrayList<>(prefix.size() + 1);
        for (String p : prefix) subs.add(Subscript.of(p));
        subs.add(Subscript.of(vertex));
        subs.add(Subscript.of(EDGES_SEGMENT));
        SubscriptPath edgesPath = SubscriptPath.of(subs);
        List<GraphEdge> edges = new ArrayList<>();
        for (ChildInfo c : db.listChildren(global, edgesPath)) {
            String dst = c.path().last().asString();
            String weight = db.get(global, c.path());
            edges.add(new GraphEdge(dst, weight == null ? "1" : weight));
        }
        return new GraphEdgesResult(vertex, edges);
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
     * Only {@code /api/graph/path} needs this: every other endpoint passes
     * {@code global} to {@code PhaseDB}'s own read primitives, which take a
     * bare string and never re-parse it as source text, so an odd
     * character in a global name is harmless there. This endpoint instead
     * splices {@code global} directly into a composed command string as a
     * bare (unquoted) global reference, the one position in this class
     * where a caller-supplied value is *not* going in through a string
     * literal, so it must be validated against the same grammar {@code
     * api.js}'s client-side {@code isValidGlobalName} already checks,
     * rather than trusting the client to have done so.
     */
    private static void requireValidGlobalName(String global) {
        if (!global.matches("_?[A-Za-z][A-Za-z0-9._]*") || global.length() > 128) {
            throw new IllegalArgumentException(
                "\"global\" is not a valid global name: " + global
            );
        }
    }

    /**
     * M string-literal encoding for a value being spliced into a composed
     * command string (e.g. {@code /api/graph/path}'s PATH FROM/SHORTEST
     * FROM): double-quoted, with a literal {@code "} doubled per M's
     * quote-doubling escape, the same convention {@code api.js}'s own
     * {@code formatStringLiteral} already documents and applies client-side
     * for graphical dialogs writing SET commands. Anything reaching the
     * interpreter as a composed command string, from any endpoint, must
     * escape through here rather than being trusted as already-safe.
     */
    private static String phaseStringLiteral(String value) {
        return "\"" + value.replace("\"", "\"\"") + "\"";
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

    /**
     * One declared secondary index, as returned by {@code GET /api/indexes}.
     * {@code globalName}/{@code wildcardPosition} answer "what does this
     * index cover" (e.g. {@code ^ORDERS(*, "STATUS")}, {@code
     * wildcardPosition} is the zero-based subscript position of the
     * {@code *}, per {@code Stmt.IndexDecl}); {@code status} is
     * {@code BUILDING}/{@code READY}/{@code CORRUPT}; {@code lastPath} is
     * the encoded resume point for an in-progress or interrupted backfill,
     * or {@code null} if the index has none yet (e.g. still on its very
     * first backfill batch).
     */
    public record IndexEntry(
        String name,
        String globalName,
        int wildcardPosition,
        String status,
        String lastPath
    ) {}

    /**
     * One child found at the scanned path level. {@code isVertex} confirms
     * this subscript has a real, non-empty {@code EDGES} child (it IS a
     * graph vertex with outbound edges); {@code canDrillDown} means it has
     * children at all, so the caller may scan one level deeper from here,
     * the two are independent (a node can be neither, either, or,
     * unusually, both).
     */
    public record GraphScanEntry(
        String segment,
        boolean isVertex,
        boolean canDrillDown
    ) {}

    /**
     * Response of {@code GET /api/graph/scan}. {@code truncated} is true if
     * more children existed at this level than {@code limit} allowed, a UI
     * showing this should say so rather than imply the list is exhaustive,
     * since by construction this scan can never be exhaustive over vertices
     * with no outbound edges regardless of {@code limit} (see the route's
     * doc).
     */
    public record GraphScanResult(
        List<GraphScanEntry> entries,
        boolean truncated
    ) {}

    /** One outbound edge from a vertex, as returned by {@code GET /api/graph/edges}. {@code weight} defaults to {@code "1"} for an unweighted edge, mirroring {@code Interpreter.execEdgeCreate}'s own default. */
    public record GraphEdge(String dst, String weight) {}

    /** Response of {@code GET /api/graph/edges}: one vertex's real outbound edges. */
    public record GraphEdgesResult(String vertex, List<GraphEdge> edges) {}

    /** One node in the tree view, either a global root ({@code isGlobal}) or a real subscript. */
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

    /**
     * Body of {@code POST /api/graph/path}. {@code graphPath} is the
     * arbitrary-length subscript prefix before the source vertex (empty for
     * a flat graph like {@code ^ORGCHART(vertex)}; one or more segments for
     * a nested one like {@code ^G(graphName,vertex)}), mirrors
     * {@code Interpreter.evalPathQuery}'s own generalized prefix handling,
     * not a fixed single graph-name level. {@code shortest} selects
     * SHORTEST FROM (Dijkstra) over PATH FROM (BFS). {@code undirected}
     * additionally follows edges pointing INTO the current vertex during
     * traversal, not just ones pointing out of it, this is materially
     * more expensive per step (a sibling scan, since there's no reverse-edge
     * index, see {@code Interpreter.neighbours}'s doc), not a free toggle.
     */
    public static final class GraphPathRequest {

        public String global;
        public List<String> graphPath;
        public String src;
        public String dst;
        public boolean shortest;
        public boolean undirected;
        public Integer limit;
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
