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

const IDXMETA_GLOBAL = "_IDXMETA";

export interface IndexMeta {
  name: string;
  status: string | null;
  lastPath: string | null;
}

async function readIndexMeta(name: string): Promise<IndexMeta> {
  const [statusRes, lastPathRes] = await Promise.allSettled([
    api.node(IDXMETA_GLOBAL, [{ segment: name }, { segment: "STATUS" }]),
    api.node(IDXMETA_GLOBAL, [{ segment: name }, { segment: "LAST-PATH" }]),
  ]);
  return {
    name,
    status:
      statusRes.status === "fulfilled" && statusRes.value.hasValue
        ? statusRes.value.value
        : null,
    lastPath:
      lastPathRes.status === "fulfilled" && lastPathRes.value.hasValue
        ? lastPathRes.value.value
        : null,
  };
}

export const indexes = {
  list: async (): Promise<IndexMeta[]> => {
    let names: TreeNode[];
    try {
      names = await api.children(IDXMETA_GLOBAL, []);
    } catch (e) {
      if (/undefined|not found/i.test((e as Error).message)) return [];
      throw e;
    }
    return Promise.all(names.map((n) => readIndexMeta(n.segment)));
  },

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