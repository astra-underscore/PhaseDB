/**
 * Phase Console API client (TypeScript port).
 *
 * Thin wrapper over com.phase.api.ApiServer's JSON endpoints. Base URL is
 * user-configurable and persisted in localStorage so the same Lovable-hosted
 * console can point at any locally-running Phase server.
 */

export interface TreeNode {
  segment: string;
  numeric: boolean;
  isGlobal: boolean;
  hasValue: boolean;
  hasChildren: boolean;
}

export interface NodeInfo {
  global: string;
  path: string[];
  exists: boolean;
  hasValue: boolean;
  hasChildren: boolean;
  value: string | null;
  tx: number | null;
  ts: string | null;
}

export interface Stats {
  dbPath: string;
  dbFileSizeBytes: number;
  txId: number;
  globalCount: number;
  blobCount: number;
}

export type HistoryEntry =
  | { sentinel: false; tx: number; ts: string; deleted: boolean; value: string | null }
  | { sentinel: true; truncatedAt: number };

export interface CommandResult {
  ok: boolean;
  output: string | null;
  value: string | null;
  error: string | null;
}

export interface PathSeg {
  segment: string;
  numeric?: boolean;
}

// -------------------------------------------------------------------------
// Config
// -------------------------------------------------------------------------

const BASE_STORAGE_KEY = "phase-console.apiBase";
const DEFAULT_BASE = "http://localhost:8080";

export function getApiBase(): string {
  if (typeof window === "undefined") return DEFAULT_BASE;
  return (
    localStorage.getItem(BASE_STORAGE_KEY) ??
    (import.meta.env.VITE_API_BASE as string | undefined) ??
    DEFAULT_BASE
  );
}

export function setApiBase(base: string) {
  const trimmed = base.trim().replace(/\/$/, "");
  localStorage.setItem(BASE_STORAGE_KEY, trimmed);
  window.dispatchEvent(new CustomEvent("phase-console:api-base-changed"));
}

async function request<T>(path: string, opts: RequestInit = {}): Promise<T> {
  const base = getApiBase();
  const res = await fetch(base + path, {
    ...opts,
    headers: opts.body
      ? { "Content-Type": "application/json", ...(opts.headers || {}) }
      : opts.headers,
  });
  const ct = res.headers.get("content-type") || "";
  const isJson = ct.includes("application/json");
  const body = isJson ? await res.json() : await res.text();
  if (!res.ok) {
    const msg =
      (isJson && body && (body as { error?: string }).error) ||
      (typeof body === "string" && body) ||
      `Request failed (${res.status})`;
    throw new Error(msg);
  }
  return body as T;
}

function normalizeHistory(raw: any[]): HistoryEntry[] {
  return (raw || []).map((h) => {
    if (h["truncated-at"] !== undefined) {
      return { sentinel: true as const, truncatedAt: h["truncated-at"] };
    }
    return {
      sentinel: false as const,
      tx: h.tx,
      ts: h.ts,
      deleted: !!h["deleted?"],
      value: h.value ?? null,
    };
  });
}

export const api = {
  stats: () => request<Stats>("/api/stats"),

  globals: async () =>
    (await request<{ globals: string[] }>("/api/globals")).globals,

  children: async (global: string | null, path: PathSeg[] = []) =>
    (
      await request<{ children: TreeNode[] }>("/api/tree/children", {
        method: "POST",
        body: JSON.stringify({ global: global || null, path }),
      })
    ).children,

  childrenAsOf: async (
    global: string | null,
    path: PathSeg[],
    o: { tx?: number | null; ts?: string | null } = {},
  ) =>
    (
      await request<{ children: TreeNode[] }>("/api/tree/children/asof", {
        method: "POST",
        body: JSON.stringify({
          global: global || null,
          path,
          tx: o.tx ?? null,
          ts: o.ts ?? null,
        }),
      })
    ).children,

  node: (global: string, path: PathSeg[] = []) =>
    request<NodeInfo>("/api/node", {
      method: "POST",
      body: JSON.stringify({ global, path }),
    }),

  history: async (global: string, path: PathSeg[] = []) =>
    normalizeHistory(
      (
        await request<{ history: any[] }>("/api/node/history", {
          method: "POST",
          body: JSON.stringify({ global, path }),
        })
      ).history,
    ),

  command: (command: string) =>
    request<CommandResult>("/api/command", {
      method: "POST",
      body: JSON.stringify({ command }),
    }),

  resetSession: () =>
    request<{ ok: true }>("/api/command/reset", { method: "POST" }),
};

// -------------------------------------------------------------------------
// Formatting helpers (mirrors of the JS ones)
// -------------------------------------------------------------------------

export function formatRef(global: string, chain: PathSeg[]) {
  if (!chain || chain.length === 0) return `^${global}`;
  const segs = chain
    .map((c) =>
      c.numeric
        ? c.segment
        : `"${String(c.segment).replace(/"/g, '""')}"`,
    )
    .join(",");
  return `^${global}(${segs})`;
}

export function formatStringLiteral(value: string) {
  return `"${String(value ?? "").replace(/"/g, '""')}"`;
}

export function isValidGlobalName(name: string) {
  return (
    typeof name === "string" &&
    /^_?[A-Za-z][A-Za-z0-9._]*$/.test(name) &&
    name.length <= 128
  );
}

export function isCanonicalNumber(s: string) {
  if (typeof s !== "string" || s.length === 0) return false;
  if (s === "-0") return false;
  return /^-?(0|[1-9]\d*)(\.\d*[1-9])?$/.test(s);
}

export function formatIndexTarget(global: string, starChain: PathSeg[]) {
  const segs = starChain
    .map((c) =>
      c.segment === "*"
        ? "*"
        : c.numeric
          ? c.segment
          : `"${String(c.segment).replace(/"/g, '""')}"`,
    )
    .join(",");
  return `^${global}(${segs})`;
}

// -------------------------------------------------------------------------
// Secondary index helpers (^_IDXMETA, handbook Part IX)
// -------------------------------------------------------------------------

/**
 * Mirrors ApiServer.IndexEntry exactly. globalName/wildcardPosition answer
 * "what does this index cover" (e.g. globalName="ORDERS", wildcardPosition=1
 * for an index declared on ^ORDERS(id,*), position is 0-based over the
 * declared subscript list, per Stmt.IndexDecl); status is
 * BUILDING/READY/CORRUPT; lastPath is the backfill resume point, or null if
 * the index hasn't committed a batch yet.
 */
export interface IndexMeta {
  name: string;
  globalName: string;
  wildcardPosition: number;
  status: string | null;
  lastPath: string | null;
}

export const indexes = {
  // Single round trip: GET /api/indexes walks ^_IDXMETA server-side in one
  // pass (ApiServer.listIndexes), replacing what used to be
  // 1 (list names) + 2*N (status + lastPath per index) separate requests.
  list: (): Promise<IndexMeta[]> =>
    request<{ indexes: IndexMeta[] }>("/api/indexes").then((r) => r.indexes),

  create: (indexName: string, global: string, starChain: PathSeg[]) =>
    api.command(
      `INDEX ON ${formatIndexTarget(global, starChain)} AS ${indexName}`,
    ),

  drop: (indexName: string) => api.command(`INDEX DELETE ${indexName}`),

  rebuild: (indexName: string) => api.command(`REBUILD INDEX ${indexName}`),

  lookup: async (indexName: string, value: string) => {
    const res = await api.command(
      `$INDEXLOOKUP(${formatStringLiteral(indexName)},${formatStringLiteral(value)})`,
    );
    if (!res.ok) return { ok: false as const, error: res.error, keys: [] };
    const raw = (res.value ?? "").toString().trim();
    const keys = raw.length ? raw.split(",") : [];
    return { ok: true as const, keys };
  },
};

// -------------------------------------------------------------------------
// Graph discovery/traversal (handbook §10: EDGE FROM/PATH FROM/SHORTEST FROM)
// -------------------------------------------------------------------------
//
// There is no graph or vertex registry in PhaseDB, and EDGE FROM ^G(...) TO
// dst accepts an arbitrary subscript path before appending "EDGES",dst, a
// graph can be as shallow as ^G(vertex) (a single flat graph occupying the
// whole global) or as deep as ^G(a,b,c,vertex). There is no fixed "graph
// name" level, so discovery is a one-level-at-a-time scan from an arbitrary
// path prefix, not a fixed two-level lookup. `truncated` tells you the scan
// hit its limit; it is never a guarantee of completeness even when false,
// since a vertex with zero outbound edges has nothing in storage to find it
// by (see ApiServer's /api/graph/scan doc for the exact reasoning).

export interface GraphScanEntry {
  segment: string;
  isVertex: boolean;
  canDrillDown: boolean;
}

export interface GraphScanResult {
  entries: GraphScanEntry[];
  truncated: boolean;
}

export interface GraphPathResult {
  ok: boolean;
  error: string | null;
  vertices: string[];
  found: boolean;
}

export interface GraphEdge {
  dst: string;
  weight: string;
}

export interface GraphEdgesResult {
  vertex: string;
  edges: GraphEdge[];
}

export const graph = {
  /**
   * Scan one level under `global(...path)`, classifying each child as
   * isVertex (has a real EDGES child) and/or canDrillDown (has children at
   * all). `path` is the arbitrary-depth prefix scanned so far, [] scans
   * from the global's root.
   */
  scan: (global: string, path: string[] = [], limit = 500) => {
    const params = new URLSearchParams({ global, limit: String(limit) });
    if (path.length) params.set("path", path.join(","));
    return request<GraphScanResult>(`/api/graph/scan?${params.toString()}`);
  },

  /**
   * One vertex's real outbound edges + weights, a direct read, not a
   * traversal. This is what a node-link canvas needs to draw actual
   * connections; scan() only tells you a vertex exists, not what it
   * connects to.
   */
  edges: (global: string, path: string[], vertex: string) => {
    const params = new URLSearchParams({ global, vertex });
    if (path.length) params.set("path", path.join(","));
    return request<GraphEdgesResult>(`/api/graph/edges?${params.toString()}`);
  },

  /**
   * PATH FROM (BFS, unweighted) or SHORTEST FROM (Dijkstra) between two
   * known vertices. `graphPath` is the same arbitrary-depth prefix scan()
   * was called with when the vertex was discovered, [] for a flat graph.
   * `undirected` additionally follows edges pointing INTO the current
   * vertex, not just out of it, meaningfully more expensive per step since
   * there's no reverse-edge index (a sibling scan under the hood, per
   * ApiServer's doc), not a free toggle.
   */
  path: (
    global: string,
    graphPath: string[],
    src: string,
    dst: string,
    opts: { shortest?: boolean; undirected?: boolean; limit?: number } = {},
  ) =>
    request<GraphPathResult>("/api/graph/path", {
      method: "POST",
      body: JSON.stringify({
        global,
        graphPath,
        src,
        dst,
        shortest: !!opts.shortest,
        undirected: !!opts.undirected,
        limit: opts.limit ?? null,
      }),
    }),
};
