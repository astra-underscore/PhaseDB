/* -----------------------------------------------------------------------
 *  Phase Console API client
 *
 *  Talks to com.phase.api.ApiServer (Javalin), launched via `--console` on
 *  the phase-db jar. Every endpoint here is a thin JSON wrapper directly
 *  over PhaseDB's own read primitives — see ApiServer.java for the exact
 *  shapes.
 *
 *    GET  /api/stats                 -> { dbPath, dbFileSizeBytes, txId,
 *                                          globalCount, blobCount }
 *    GET  /api/globals               -> { globals: [ "ORDERS", ... ] }
 *    POST /api/tree/children         { global, path: [...] }
 *                                     -> { children: [ { segment, numeric,
 *                                          isGlobal, hasValue, hasChildren } ] }
 *                                     global omitted/null lists every global
 *                                     as a root node instead of one node's
 *                                     children.
 *    POST /api/node                  { global, path }
 *                                     -> { global, path, exists, hasValue,
 *                                          hasChildren, value, tx, ts }
 *    POST /api/node/history          { global, path } -> { history: [...] }
 *                                     Each entry is EITHER a real revision
 *                                     ({ tx, ts, "deleted?", value? }) or a
 *                                     truncation sentinel ({ "truncated-at" })
 *                                     left behind by TRUNCATE HISTORY.
 *    POST /api/node/asof              { global, path, tx? | ts? }
 *                                     -> { exists, hasValue, hasChildren,
 *                                          value, revTx, revTs } as of a past
 *                                     transaction id or ISO timestamp
 *                                     (handbook Part VII) — read-only.
 *    POST /api/command                { command } -> { ok, output, value, error }
 *                                     Runs real Phase source through a
 *                                     persistent server-side interpreter
 *                                     session — this is the *only* write
 *                                     path the console uses; there is no
 *                                     raw node-write endpoint.
 *    POST /api/command/reset          -> { ok } (clears session locals only)
 * ----------------------------------------------------------------------- */

const BASE = import.meta.env.VITE_API_BASE || "";

async function request(path, opts = {}) {
  const res = await fetch(BASE + path, {
    headers: opts.body
      ? { "Content-Type": "application/json", ...(opts.headers || {}) }
      : opts.headers,
    ...opts,
  });
  const contentType = res.headers.get("content-type") || "";
  const isJson = contentType.includes("application/json");
  const body = isJson ? await res.json() : await res.text();
  if (!res.ok) {
    const msg =
      (isJson && body && body.error) ||
      (typeof body === "string" && body) ||
      `Request failed (${res.status})`;
    throw new Error(msg);
  }
  return body;
}

/* History entries use a Clojure-style key preserved by the Java port: the
 * deleted flag is keyed "deleted?" (literal question mark), and
 * TRUNCATE HISTORY leaves behind a sentinel shaped { "truncated-at": N }
 * with no other fields. This normalizes both into one discriminated shape. */
function normalizeHistory(raw) {
  return (raw || []).map((h) => {
    if (h["truncated-at"] !== undefined) {
      return { sentinel: true, truncatedAt: h["truncated-at"] };
    }
    return {
      sentinel: false,
      tx: h.tx,
      ts: h.ts,
      deleted: !!h["deleted?"],
      value: h.value ?? null,
    };
  });
}

export const api = {
  stats: () => request("/api/stats"),

  globals: async () => (await request("/api/globals")).globals,

  children: async (global, path) =>
    (
      await request("/api/tree/children", {
        method: "POST",
        body: JSON.stringify({ global: global || null, path: path || [] }),
      })
    ).children,

  node: (global, path) =>
    request("/api/node", {
      method: "POST",
      body: JSON.stringify({ global, path: path || [] }),
    }),

  history: async (global, path) =>
    normalizeHistory(
      (
        await request("/api/node/history", {
          method: "POST",
          body: JSON.stringify({ global, path: path || [] }),
        })
      ).history,
    ),

  nodeAsOf: (global, path, { tx, ts } = {}) =>
    request("/api/node/asof", {
      method: "POST",
      body: JSON.stringify({
        global,
        path: path || [],
        tx: tx ?? null,
        ts: ts ?? null,
      }),
    }),

  command: (command) =>
    request("/api/command", {
      method: "POST",
      body: JSON.stringify({ command }),
    }),

  resetSession: () => request("/api/command/reset", { method: "POST" }),
};

/* Formats (global, chain) as the M reference a user would type at the
 * console, e.g. ^ORDERS(1,"LINES",3) — numeric segments unquoted, string
 * segments double-quoted with M's quote-doubling escape (handbook Part IV
 * §1: `""` inside a literal is an escaped `"`, there is no backslash form). */
export function formatRef(global, chain) {
  if (!chain || chain.length === 0) return `^${global}`;
  const segs = chain
    .map((c) =>
      c.numeric ? c.segment : `"${String(c.segment).replace(/"/g, '""')}"`,
    )
    .join(",");
  return `^${global}(${segs})`;
}

/* Formats a plain string as an M string literal: double-quoted, with `"`
 * doubled per M's quote-doubling escape (handbook Part IV §1). Every value
 * the graphical dialogs write goes through this on its way into a SET
 * command, since Phase values are always strings (handbook §2). */
export function formatStringLiteral(value) {
  return `"${String(value ?? "").replace(/"/g, '""')}"`;
}

/* Client-side mirror of PhaseDB's global-name validation (checkGlobal /
 * validGlobal): `_?[A-Za-z][A-Za-z0-9._]*`, ≤128 bytes. Just for immediate
 * form feedback — the server still re-validates on write. */
export function isValidGlobalName(name) {
  return (
    typeof name === "string" &&
    /^_?[A-Za-z][A-Za-z0-9._]*$/.test(name) &&
    name.length <= 128
  );
}

/* Mirrors Subscript.isCanonicalNumber (handbook §3.2): the unique canonical
 * representation of a number — no leading zeros (except a bare "0"), no
 * leading '+', no trailing '.', no trailing zero in the fraction, no
 * exponent notation, no "-0". Used only to decide whether a freshly-typed
 * subscript renders bare or quoted in a generated command preview; it does
 * NOT decide correctness — a quoted "1" and a bare 1 are the identical
 * subscript once evaluated, since classification happens on the resulting
 * string, not the source syntax. */
export function isCanonicalNumber(s) {
  if (typeof s !== "string" || s.length === 0) return false;
  if (s === "-0") return false;
  return /^-?(0|[1-9]\d*)(\.\d*[1-9])?$/.test(s);
}
