import * as React from "react";
import { useQuery } from "@tanstack/react-query";
import { graph, isValidGlobalName, type GraphScanEntry } from "../../lib/api";
import { Button } from "../../components/ui/button";
import { Input } from "../../components/ui/input";
import { Badge } from "../../components/ui/badge";
import {
  Waypoints,
  ArrowRight,
  RefreshCw,
  Route,
  Zap,
  ChevronRight,
  CornerDownRight,
  ScanEye,
  Eraser,
} from "lucide-react";

/** A vertex's identity within the accumulated canvas, path + segment, since the same segment name can recur at different graph-name levels. */
type VertexRef = { path: string[]; segment: string };

function vKey(v: VertexRef) {
  return [...v.path, v.segment].join("\u0000");
}

type CanvasNode = {
  key: string;
  ref: VertexRef;
  x: number;
  y: number;
  vx: number;
  vy: number;
};

type CanvasEdge = {
  srcKey: string;
  dstKey: string;
  weight: string;
};

/**
 * Graph tab: read-only discovery + traversal over PATH FROM/SHORTEST FROM
 * (handbook §10), PLUS an accumulating node-link canvas. Unlike
 * DocumentsView/StructureView this is NOT scoped to the sidebar's active
 * global, a graph is just a storage convention inside *some* global,
 * unrelated to which global happens to be selected in the tree, so the
 * global to scan is chosen here, independently.
 *
 * There is no graph/vertex registry anywhere in PhaseDB, and EDGE FROM
 * accepts an arbitrary subscript depth before EDGES,dst, a graph can be as
 * shallow as ^G(vertex) (single flat graph, e.g. a seed dataset's
 * ^ORGCHART) or as deep as ^G(a,b,c,vertex). So discovery here is a
 * breadcrumb-style drill-down, one level at a time, rather than a fixed
 * "pick a graph name, then pick a vertex" two-step, each level's entries
 * are independently classified as isVertex (has real outbound edges) and/or
 * canDrillDown (has children worth scanning one level deeper).
 *
 * The canvas is "whole graph so far", not "the whole graph", there is no
 * registry to know a graph's true full extent, so it can only ever show
 * what's been discovered (via scan) and explicitly added (via "Add to
 * canvas" / following an edge), accumulating across drill-downs in the
 * session rather than attempting an unbounded crawl.
 */
export function GraphView() {
  const [global, setGlobal] = React.useState("");
  const [committedGlobal, setCommittedGlobal] = React.useState<string | null>(
    null,
  );
  const [crumbs, setCrumbs] = React.useState<string[]>([]);
  const [src, setSrc] = React.useState<VertexRef | null>(null);
  const [dst, setDst] = React.useState<VertexRef | null>(null);
  const [shortest, setShortest] = React.useState(false);
  const [undirected, setUndirected] = React.useState(false);
  const [runId, setRunId] = React.useState(0);

  const [canvasNodes, setCanvasNodes] = React.useState<Map<string, CanvasNode>>(
    new Map(),
  );
  const [canvasEdges, setCanvasEdges] = React.useState<CanvasEdge[]>([]);
  const edgesFetchedFor = React.useRef<Set<string>>(new Set());

  const scan = useQuery({
    queryKey: ["graph-scan", committedGlobal, crumbs],
    queryFn: () => graph.scan(committedGlobal!, crumbs),
    enabled: !!committedGlobal,
    retry: false,
  });

  const path = useQuery({
    queryKey: [
      "graph-path",
      committedGlobal,
      src,
      dst,
      shortest,
      undirected,
      runId,
    ],
    queryFn: () =>
      graph.path(committedGlobal!, src!.path, src!.segment, dst!.segment, {
        shortest,
        undirected,
      }),
    enabled: runId > 0 && !!committedGlobal && !!src && !!dst,
    retry: false,
  });

  const canScan = isValidGlobalName(global);

  function resetScan() {
    setCrumbs([]);
    setSrc(null);
    setDst(null);
    setCanvasNodes(new Map());
    setCanvasEdges([]);
    edgesFetchedFor.current = new Set();
  }

  /**
   * Add a vertex to the canvas and fetch its real outbound edges. Every
   * vertex this discovers as a destination also gets its own edges
   * fetched, recursively, with no depth limit, a vertex reached only as
   * someone else's destination previously never got its own edges
   * fetched beyond one hop, so a genuine direct edge between two
   * already-on-canvas vertices (e.g. 103->105, both already visible via
   * other paths) could still fail to render just because 103 happened to
   * arrive as a grandchild of an explicit click rather than the click
   * itself.
   *
   * This still terminates and stays bounded: `edgesFetchedFor` guarantees
   * each vertex's edges are fetched at most once, so the recursion is a
   * flood-fill over exactly the vertices reachable from what the user
   * explicitly added, never a crawl of the whole database, since nothing
   * here discovers a vertex the user didn't, directly or transitively,
   * ask to see by adding one of its ancestors.
   */
  async function addToCanvas(ref: VertexRef) {
    const key = vKey(ref);
    setCanvasNodes((prev) => {
      if (prev.has(key)) return prev;
      const next = new Map(prev);
      const angle = Math.random() * Math.PI * 2;
      const r = 40 + Math.random() * 40;
      next.set(key, {
        key,
        ref,
        x: 340 + r * Math.cos(angle),
        y: 200 + r * Math.sin(angle),
        vx: 0,
        vy: 0,
      });
      return next;
    });
    if (edgesFetchedFor.current.has(key)) return;
    edgesFetchedFor.current.add(key);
    try {
      const result = await graph.edges(committedGlobal!, ref.path, ref.segment);
      setCanvasEdges((prev) => [
        ...prev,
        ...result.edges.map((e) => ({
          srcKey: key,
          dstKey: vKey({ path: ref.path, segment: e.dst }),
          weight: e.weight,
        })),
      ]);
      let baseNode: CanvasNode | undefined;
      setCanvasNodes((prev) => {
        const next = new Map(prev);
        baseNode = next.get(key);
        for (const e of result.edges) {
          const dstKey = vKey({ path: ref.path, segment: e.dst });
          if (!next.has(dstKey) && baseNode) {
            const angle = Math.random() * Math.PI * 2;
            const r = 60 + Math.random() * 60;
            next.set(dstKey, {
              key: dstKey,
              ref: { path: ref.path, segment: e.dst },
              x: baseNode.x + r * Math.cos(angle),
              y: baseNode.y + r * Math.sin(angle),
              vx: 0,
              vy: 0,
            });
          }
        }
        return next;
      });
      for (const e of result.edges) {
        const dstRef = { path: ref.path, segment: e.dst };
        if (!edgesFetchedFor.current.has(vKey(dstRef))) {
          addToCanvas(dstRef);
        }
      }
    } catch {
      // A vertex with no outbound edges (or a transient fetch error) just
      // stays a dot with no fanned-out edges, /api/graph/scan already
      // confirmed vertex-ness before this was ever clickable.
    }
  }

  function clearCanvas() {
    setCanvasNodes(new Map());
    setCanvasEdges([]);
    edgesFetchedFor.current = new Set();
  }

  // Ordered path highlighting: /api/graph/path's result is authoritative
  // and sequential, so the canvas draws it as its own explicit polyline
  // rather than inferring "is this edge on the path" from set membership
  // (see the long comment on the overlay itself for why that was buggy).
  //
  // Key resolution: prefer whatever prefix a segment ALREADY has on the
  // canvas (a vertex may have been added under its own path, e.g. via
  // "Add to canvas" while drilled into a different crumb than the one
  // src/dst happen to share), falling back to src's path only for a
  // segment that isn't on canvas at all yet. Blindly assuming every
  // vertex in the route shares src's exact path was fragile, correct
  // only by coincidence when every vertex happened to live under the same
  // prefix, and silently unmatchable otherwise.
  const highlightedPath = React.useMemo(() => {
    if (!path.data?.ok || !path.data.found) return null;
    const p = src?.path ?? [];
    return path.data.vertices.map((seg) => {
      const guessedKey = vKey({ path: p, segment: seg });
      if (canvasNodes.has(guessedKey)) return guessedKey;
      // Fall back to searching existing nodes for a matching segment under
      // ANY prefix already on canvas, in case it was added under a
      // different (but equally valid) path than src's.
      for (const n of canvasNodes.values()) {
        if (n.ref.segment === seg) return n.key;
      }
      return guessedKey;
    });
  }, [path.data, src, canvasNodes]);

  // Any vertex the path passes through that isn't already a canvas node
  // under ANY path (see highlightedPath's resolution above) still needs a
  // position to draw the highlight line to, add it as a bare node (no
  // edge fetch; this is just for placement) under src's path as a last
  // resort, rather than silently failing to render part of the route.
  React.useEffect(() => {
    if (!path.data?.ok || !path.data.found || !src) return;
    const p = src.path;
    setCanvasNodes((prev) => {
      let changed = false;
      const next = new Map(prev);
      for (const seg of path.data!.vertices) {
        const alreadyExists = Array.from(next.values()).some(
          (n) => n.ref.segment === seg,
        );
        if (alreadyExists) continue;
        const key = vKey({ path: p, segment: seg });
        changed = true;
        const angle = Math.random() * Math.PI * 2;
        const r = 80 + Math.random() * 40;
        next.set(key, {
          key,
          ref: { path: p, segment: seg },
          x: 340 + r * Math.cos(angle),
          y: 200 + r * Math.sin(angle),
          vx: 0,
          vy: 0,
        });
      }
      return changed ? next : prev;
    });
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [path.data, src]);

  return (
    <div className="flex h-full min-h-0 flex-col">
      <div className="flex flex-wrap items-center gap-2 border-b border-border bg-card/40 px-4 py-3">
        <Waypoints className="size-4 text-primary" />
        <div className="text-sm font-medium">Graph traversal</div>
        <Badge variant="outline" className="text-[10px]">
          read-only
        </Badge>
        <div className="ml-auto flex items-center gap-2">
          <Input
            value={global}
            onChange={(e) => {
              setGlobal(e.target.value);
              setCommittedGlobal(null);
              resetScan();
            }}
            placeholder="Global to scan, e.g. ORGCHART"
            className="h-8 w-52 font-mono text-xs"
          />
          <Button
            size="sm"
            disabled={!canScan}
            onClick={() => {
              setCommittedGlobal(global);
              resetScan();
            }}
          >
            <RefreshCw className="size-3.5" />
            Scan
          </Button>
        </div>
      </div>

      <div className="min-h-0 flex-1 overflow-auto p-6">
        {!committedGlobal && (
          <div className="mx-auto max-w-md rounded-lg border border-dashed border-border p-8 text-center">
            <Waypoints className="mx-auto mb-3 size-8 text-muted-foreground" />
            <div className="text-sm font-medium">
              Point this at a global to begin
            </div>
            <p className="mt-1 text-xs text-muted-foreground">
              There's no graph registry in PhaseDB, a graph is just{" "}
              <span className="font-mono">^G(..., vertex, "EDGES", dst)</span>{" "}
              inside an ordinary global, at any subscript depth. Enter that
              global's name and scan to start browsing.
            </p>
          </div>
        )}

        {committedGlobal && (
          <div className="mx-auto max-w-3xl space-y-6">
            {canvasNodes.size > 0 && (
              <Panel
                title={
                  <span className="flex items-center justify-between">
                    <span>Graph canvas ({canvasNodes.size} vertices)</span>
                    <button
                      className="flex items-center gap-1 normal-case text-muted-foreground hover:text-foreground"
                      onClick={clearCanvas}
                    >
                      <Eraser className="size-3" />
                      Clear
                    </button>
                  </span>
                }
              >
                <GraphCanvas
                  nodes={canvasNodes}
                  edges={canvasEdges}
                  highlightedPath={highlightedPath}
                  onNodeClick={(ref) => {
                    if (!src || (src && dst)) {
                      setSrc(ref);
                      setDst(null);
                    } else {
                      setDst(ref);
                    }
                  }}
                  srcKey={src ? vKey(src) : null}
                  dstKey={dst ? vKey(dst) : null}
                />
                <p className="mt-2 text-[11px] text-muted-foreground">
                  Click a node to set it as From, click another for To. This
                  shows what's been discovered so far, not the whole graph,
                  there's no registry to know its true extent.
                </p>
              </Panel>
            )}

            <Panel
              title={
                <span className="flex items-center gap-1 font-mono">
                  ^{committedGlobal}
                  {crumbs.map((c, i) => (
                    <React.Fragment key={i}>
                      <ChevronRight className="size-3 text-muted-foreground" />
                      <button
                        className="hover:underline"
                        onClick={() => setCrumbs(crumbs.slice(0, i + 1))}
                      >
                        {c}
                      </button>
                    </React.Fragment>
                  ))}
                </span>
              }
            >
              {crumbs.length > 0 && (
                <button
                  className="mb-3 flex items-center gap-1 text-xs text-muted-foreground hover:text-foreground"
                  onClick={() => setCrumbs(crumbs.slice(0, -1))}
                >
                  <CornerDownRight className="size-3 rotate-180" />
                  Back up one level
                </button>
              )}
              {scan.isLoading && (
                <div className="text-xs text-muted-foreground">
                  Scanning…
                </div>
              )}
              {scan.isError && (
                <div className="text-xs text-destructive">
                  {(scan.error as Error).message}
                </div>
              )}
              {scan.data && scan.data.entries.length === 0 && (
                <div className="text-xs italic text-muted-foreground">
                  No children found at this level.
                </div>
              )}
              {scan.data && scan.data.entries.length > 0 && (
                <ul className="space-y-1.5">
                  {scan.data.entries.map((e) => (
                    <EntryRow
                      key={e.segment}
                      entry={e}
                      onDrillDown={() => setCrumbs([...crumbs, e.segment])}
                      onSetSrc={() =>
                        setSrc({ path: crumbs, segment: e.segment })
                      }
                      onSetDst={() =>
                        setDst({ path: crumbs, segment: e.segment })
                      }
                      onAddToCanvas={() =>
                        addToCanvas({ path: crumbs, segment: e.segment })
                      }
                      isSrc={
                        src?.segment === e.segment &&
                        src.path.join(",") === crumbs.join(",")
                      }
                      isDst={
                        dst?.segment === e.segment &&
                        dst.path.join(",") === crumbs.join(",")
                      }
                      onCanvas={canvasNodes.has(
                        vKey({ path: crumbs, segment: e.segment }),
                      )}
                    />
                  ))}
                </ul>
              )}
              {scan.data?.truncated && (
                <div className="mt-2 text-[11px] text-muted-foreground">
                  Truncated, more children exist at this level than shown.
                </div>
              )}
            </Panel>

            {(src || dst) && (
              <Panel title="Selected vertices">
                <div className="grid grid-cols-2 gap-4 text-xs">
                  <div>
                    <div className="text-muted-foreground">From</div>
                    <div className="mt-1 font-mono">
                      {src
                        ? `^${committedGlobal}(${[...src.path, src.segment].join(",")})`
                        : "— pick a vertex below,"}
                    </div>
                  </div>
                  <div>
                    <div className="text-muted-foreground">To</div>
                    <div className="mt-1 font-mono">
                      {dst
                        ? `^${committedGlobal}(${[...dst.path, dst.segment].join(",")})`
                        : "— pick a vertex below,"}
                    </div>
                  </div>
                </div>
              </Panel>
            )}

            {src && dst && (
              <Panel title="Traversal">
                <div className="mb-3 flex flex-wrap items-center gap-2">
                  <Button
                    size="sm"
                    variant={shortest ? "outline" : "default"}
                    onClick={() => setShortest(false)}
                  >
                    <Route className="size-3.5" />
                    PATH (BFS)
                  </Button>
                  <Button
                    size="sm"
                    variant={shortest ? "default" : "outline"}
                    onClick={() => setShortest(true)}
                  >
                    <Zap className="size-3.5" />
                    SHORTEST (weighted)
                  </Button>
                  <label className="ml-2 flex items-center gap-1.5 text-xs text-muted-foreground">
                    <input
                      type="checkbox"
                      checked={undirected}
                      onChange={(e) => setUndirected(e.target.checked)}
                    />
                    Undirected
                  </label>
                  <Button
                    size="sm"
                    className="ml-auto"
                    onClick={() => setRunId((n) => n + 1)}
                    disabled={path.isFetching}
                  >
                    {path.isFetching ? "Running…" : "Run"}
                  </Button>
                </div>
                {undirected && (
                  <p className="mb-2 text-[11px] text-muted-foreground">
                    Undirected traversal also follows edges pointing INTO
                    each vertex, not just out of it. There's no reverse-edge
                    index, so this scans every other vertex at each step,
                    slower than the default directed traversal.
                  </p>
                )}
                <pre className="mb-3 overflow-x-auto rounded-md border border-border bg-code-bg p-2 font-mono text-[11px]">
                  {shortest ? "SHORTEST" : "PATH"} FROM ^{committedGlobal}(
                  {[...src.path, src.segment]
                    .map((s) => JSON.stringify(s))
                    .join(",")}
                  ) TO {JSON.stringify(dst.segment)}
                  {undirected ? " UNDIRECTED" : ""}
                </pre>
                {path.isError && (
                  <div className="text-xs text-destructive">
                    {(path.error as Error).message}
                  </div>
                )}
                {path.data && !path.data.ok && (
                  <div className="rounded border border-destructive/40 bg-destructive/10 px-3 py-2 text-xs text-destructive">
                    {path.data.error}
                  </div>
                )}
                {path.data && path.data.ok && !path.data.found && (
                  <div className="text-xs italic text-muted-foreground">
                    No path found between these vertices.
                  </div>
                )}
                {path.data && path.data.ok && path.data.found && (
                  <div className="flex flex-wrap items-center gap-2">
                    {path.data.vertices.map((v, i) => (
                      <React.Fragment key={i}>
                        {i > 0 && (
                          <ArrowRight className="size-3.5 text-muted-foreground" />
                        )}
                        <span className="rounded-md border border-border bg-card px-2 py-1 font-mono text-xs">
                          {v}
                        </span>
                      </React.Fragment>
                    ))}
                  </div>
                )}
              </Panel>
            )}
          </div>
        )}
      </div>
    </div>
  );
}

function EntryRow({
  entry,
  onDrillDown,
  onSetSrc,
  onSetDst,
  onAddToCanvas,
  isSrc,
  isDst,
  onCanvas,
}: {
  entry: GraphScanEntry;
  onDrillDown: () => void;
  onSetSrc: () => void;
  onSetDst: () => void;
  onAddToCanvas: () => void;
  isSrc: boolean;
  isDst: boolean;
  onCanvas: boolean;
}) {
  return (
    <li className="flex flex-wrap items-center gap-2 rounded-md border border-border bg-card px-3 py-2">
      <span className="flex-1 font-mono text-xs">{entry.segment}</span>
      {entry.isVertex && (
        <Badge variant="secondary" className="text-[10px]">
          vertex
        </Badge>
      )}
      {entry.canDrillDown && (
        <Button size="sm" variant="outline" onClick={onDrillDown}>
          Drill in
          <ChevronRight className="size-3.5" />
        </Button>
      )}
      {entry.isVertex && (
        <>
          <Button
            size="sm"
            variant={onCanvas ? "secondary" : "outline"}
            onClick={onAddToCanvas}
            disabled={onCanvas}
          >
            <ScanEye className="size-3.5" />
            {onCanvas ? "On canvas" : "Add to canvas"}
          </Button>
          <Button
            size="sm"
            variant={isSrc ? "default" : "outline"}
            onClick={onSetSrc}
          >
            Set From
          </Button>
          <Button
            size="sm"
            variant={isDst ? "default" : "outline"}
            onClick={onSetDst}
          >
            Set To
          </Button>
        </>
      )}
    </li>
  );
}

/**
 * A lightweight force-directed node-link canvas: nodes repel each other,
 * edges pull their endpoints together, all clamped to the SVG viewport.
 * No physics library, this is a small, dependency-free simulation
 * (O(n^2) repulsion, fine at the vertex counts this tab realistically
 * accumulates, since every vertex was explicitly added by a click, not
 * bulk-loaded).
 */
function GraphCanvas({
  nodes,
  edges,
  highlightedPath,
  onNodeClick,
  srcKey,
  dstKey,
}: {
  nodes: Map<string, CanvasNode>;
  edges: CanvasEdge[];
  highlightedPath: string[] | null;
  onNodeClick: (ref: VertexRef) => void;
  srcKey: string | null;
  dstKey: string | null;
}) {
  const highlightedSet = React.useMemo(
    () => new Set(highlightedPath ?? []),
    [highlightedPath],
  );
  const [, forceRerender] = React.useState(0);
  const nodesRef = React.useRef(nodes);
  nodesRef.current = nodes;
  const width = 640;
  const height = 380;

  React.useEffect(() => {
    let frame: number;
    let stopped = false;
    function tick() {
      if (stopped) return;
      const list = Array.from(nodesRef.current.values());
      for (const a of list) {
        let fx = 0;
        let fy = 0;
        for (const b of list) {
          if (a === b) continue;
          const dx = a.x - b.x;
          const dy = a.y - b.y;
          const distSq = Math.max(dx * dx + dy * dy, 1);
          const force = 1800 / distSq;
          fx += (dx / Math.sqrt(distSq)) * force;
          fy += (dy / Math.sqrt(distSq)) * force;
        }
        for (const e of edges) {
          let other: CanvasNode | undefined;
          if (e.srcKey === a.key) other = nodesRef.current.get(e.dstKey);
          else if (e.dstKey === a.key) other = nodesRef.current.get(e.srcKey);
          if (!other) continue;
          const dx = other.x - a.x;
          const dy = other.y - a.y;
          const dist = Math.sqrt(dx * dx + dy * dy) || 1;
          const targetDist = 110;
          const force = (dist - targetDist) * 0.02;
          fx += (dx / dist) * force;
          fy += (dy / dist) * force;
        }
        fx += (width / 2 - a.x) * 0.002;
        fy += (height / 2 - a.y) * 0.002;
        a.vx = (a.vx + fx) * 0.75;
        a.vy = (a.vy + fy) * 0.75;
      }
      for (const a of list) {
        a.x = Math.min(width - 30, Math.max(30, a.x + a.vx));
        a.y = Math.min(height - 30, Math.max(30, a.y + a.vy));
      }
      forceRerender((n) => n + 1);
      frame = requestAnimationFrame(tick);
    }
    frame = requestAnimationFrame(tick);
    return () => {
      stopped = true;
      cancelAnimationFrame(frame);
    };
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [nodes.size, edges.length]);

  const nodeList = Array.from(nodes.values());

  return (
    <svg
      width="100%"
      viewBox={`0 0 ${width} ${height}`}
      className="rounded-md border border-border bg-background"
      role="img"
      aria-label="Graph canvas showing discovered vertices and edges"
    >
      <defs>
        <marker
          id="graph-canvas-arrow"
          viewBox="0 0 10 10"
          refX="8"
          refY="5"
          markerWidth="6"
          markerHeight="6"
          orient="auto-start-reverse"
        >
          <path
            d="M2 1L8 5L2 9"
            fill="none"
            stroke="currentColor"
            strokeWidth="1.5"
            className="text-muted-foreground"
          />
        </marker>
      </defs>
      {edges.map((e, i) => {
        const a = nodes.get(e.srcKey);
        const b = nodes.get(e.dstKey);
        if (!a || !b) return null;
        return (
          <g key={i}>
            <line
              x1={a.x}
              y1={a.y}
              x2={b.x}
              y2={b.y}
              stroke="currentColor"
              className="text-border"
              strokeWidth={1}
              markerEnd="url(#graph-canvas-arrow)"
            />
            {e.weight !== "1" && (
              <text
                x={(a.x + b.x) / 2}
                y={(a.y + b.y) / 2 - 4}
                textAnchor="middle"
                fontSize="9"
                className="fill-muted-foreground font-mono"
              >
                {e.weight}
              </text>
            )}
          </g>
        );
      })}
      {/* Explicit path overlay, drawn from the ordered PATH/SHORTEST result
          itself rather than inferred from which accumulated edges happen
          to connect two vertices that are both somewhere in the route,
          that inference previously highlighted the wrong edges whenever
          the canvas had accumulated OTHER connections between the same
          vertex set. Drawn on top of (and independent from) canvasEdges so
          it renders correctly even for a hop the canvas never fetched
          (e.g. an UNDIRECTED step walking a stored edge backward). */}
      {highlightedPath &&
        highlightedPath.slice(0, -1).map((key, i) => {
          const a = nodes.get(key);
          const b = nodes.get(highlightedPath[i + 1]);
          if (!a || !b) return null;
          return (
            <line
              key={`path-${i}`}
              x1={a.x}
              y1={a.y}
              x2={b.x}
              y2={b.y}
              stroke="hsl(var(--primary))"
              strokeWidth={2.5}
              markerEnd="url(#graph-canvas-arrow)"
            />
          );
        })}
      {nodeList.map((n) => {
        const isSrc = n.key === srcKey;
        const isDst = n.key === dstKey;
        const isHighlighted = highlightedSet.has(n.key);
        return (
          <g
            key={n.key}
            transform={`translate(${n.x},${n.y})`}
            className="cursor-pointer"
            onClick={() => onNodeClick(n.ref)}
          >
            <circle
              r={16}
              className={
                isSrc || isDst
                  ? "fill-primary"
                  : isHighlighted
                    ? "fill-primary/30"
                    : "fill-card"
              }
              stroke={
                isSrc || isDst || isHighlighted
                  ? "hsl(var(--primary))"
                  : "currentColor"
              }
              strokeWidth={isSrc || isDst ? 2 : 1}
              style={
                !(isSrc || isDst || isHighlighted)
                  ? { color: "hsl(var(--border))" }
                  : undefined
              }
            />
            <text
              textAnchor="middle"
              dominantBaseline="central"
              fontSize="9"
              className={
                isSrc || isDst
                  ? "fill-primary-foreground font-mono"
                  : "fill-foreground font-mono"
              }
            >
              {n.ref.segment.length > 6
                ? n.ref.segment.slice(0, 5) + "…"
                : n.ref.segment}
            </text>
          </g>
        );
      })}
    </svg>
  );
}

function Panel({
  title,
  children,
}: {
  title: React.ReactNode;
  children: React.ReactNode;
}) {
  return (
    <div className="rounded-lg border border-border bg-card p-4">
      <div className="mb-3 text-[10px] font-semibold uppercase tracking-wider text-muted-foreground">
        {title}
      </div>
      {children}
    </div>
  );
}
