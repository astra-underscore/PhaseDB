/**
 * Dialogs.jsx — graphical wrappers around Phase's main database-editing
 * commands: SET (create/edit), KILL (delete), and time-traveled reads
 * (handbook Part VII). Every dialog composes the exact command text it's
 * about to run and shows it before running it — none of them talk to a
 * raw write endpoint; they all go through `api.command()`, i.e. through
 * the real interpreter, same as typing at the console (see api.js and
 * ApiServer.java's class doc for why that's a deliberate, not incidental,
 * design choice).
 */
import React, { useEffect, useState } from "react";
import {
  api,
  formatRef,
  formatStringLiteral,
  isValidGlobalName,
  isCanonicalNumber,
} from "./api.js";
import {
  C,
  Btn,
  Badge,
  Card,
  inputStyle,
  iconBtnStyle,
  fmtTs,
} from "./theme.jsx";
import {
  X,
  Plus,
  Minus,
  Check,
  Pencil,
  Trash2,
  FolderPlus,
  Database,
  Rewind,
  Eye,
} from "lucide-react";

// ── Shared dialog chrome ─────────────────────────────────────────────────

export function Modal({ title, icon: Icon, onClose, width = 480, children }) {
  useEffect(() => {
    function onKey(e) {
      if (e.key === "Escape") onClose();
    }
    window.addEventListener("keydown", onKey);
    return () => window.removeEventListener("keydown", onKey);
  }, [onClose]);

  return (
    <div
      onClick={onClose}
      style={{
        position: "fixed",
        inset: 0,
        background: C.scrim,
        display: "flex",
        alignItems: "center",
        justifyContent: "center",
        zIndex: 1000,
        padding: 20,
      }}
    >
      <div
        onClick={(e) => e.stopPropagation()}
        style={{
          width,
          maxWidth: "100%",
          maxHeight: "85vh",
          overflowY: "auto",
          background: C.bgPanel,
          border: "1px solid " + C.border,
          borderRadius: 14,
          boxShadow: "0 20px 60px rgba(0,0,0,0.45)",
        }}
      >
        <div
          style={{
            display: "flex",
            alignItems: "center",
            gap: 10,
            padding: "14px 18px",
            borderBottom: "1px solid " + C.border,
            position: "sticky",
            top: 0,
            background: C.bgPanel,
            borderRadius: "14px 14px 0 0",
          }}
        >
          {Icon && <Icon size={16} color={C.violet} />}
          <div
            style={{
              fontFamily: "Space Grotesk, sans-serif",
              fontWeight: 700,
              fontSize: 15,
              flex: 1,
            }}
          >
            {title}
          </div>
          <button onClick={onClose} style={iconBtnStyle}>
            <X size={14} />
          </button>
        </div>
        <div style={{ padding: 20 }}>{children}</div>
      </div>
    </div>
  );
}

function Field({ label, children, hint }) {
  return (
    <div style={{ marginBottom: 14 }}>
      <div
        style={{
          fontSize: 11,
          fontWeight: 600,
          textTransform: "uppercase",
          letterSpacing: 0.5,
          color: C.textFaint,
          marginBottom: 6,
        }}
      >
        {label}
      </div>
      {children}
      {hint && (
        <div style={{ fontSize: 11, color: C.textFaint, marginTop: 5 }}>
          {hint}
        </div>
      )}
    </div>
  );
}

function CommandPreview({ command }) {
  return (
    <div
      style={{
        background: C.bgInset,
        border: "1px solid " + C.border,
        borderRadius: 8,
        padding: "10px 12px",
        fontFamily: "JetBrains Mono, monospace",
        fontSize: 12.5,
        color: C.violet,
        whiteSpace: "pre-wrap",
        wordBreak: "break-all",
        marginBottom: 16,
      }}
    >
      {command}
    </div>
  );
}

function ErrorBanner({ message }) {
  if (!message) return null;
  return (
    <div
      style={{
        background: C.dangerSoft,
        border: "1px solid " + C.dangerBorder,
        color: C.danger,
        borderRadius: 8,
        padding: "8px 12px",
        fontSize: 12.5,
        marginBottom: 14,
        whiteSpace: "pre-wrap",
      }}
    >
      {message}
    </div>
  );
}

function DialogFooter({ children }) {
  return (
    <div style={{ display: "flex", justifyContent: "flex-end", gap: 8 }}>
      {children}
    </div>
  );
}

/**
 * A dynamic list of subscript segments. Phase doesn't ask you to *declare*
 * whether a subscript is numeric or a string — that's decided purely by
 * whether the text you write is a canonical number (handbook §3.2), so
 * this is just a flat list of plain-text fields; `isCanonicalNumber` below
 * decides display/quoting, not the user.
 */
function PathBuilder({ segments, onChange, minSegments = 0 }) {
  function update(i, v) {
    const next = segments.slice();
    next[i] = v;
    onChange(next);
  }
  function add() {
    onChange([...segments, ""]);
  }
  function remove(i) {
    onChange(segments.filter((_, idx) => idx !== i));
  }

  return (
    <div>
      {segments.map((seg, i) => (
        <div key={i} style={{ display: "flex", gap: 6, marginBottom: 6 }}>
          <input
            value={seg}
            onChange={(e) => update(i, e.target.value)}
            placeholder={`subscript ${i + 1} — e.g. 1 or PRICE`}
            style={{
              ...inputStyle,
              fontFamily: "JetBrains Mono, monospace",
              fontSize: 12.5,
            }}
          />
          <button
            onClick={() => remove(i)}
            disabled={segments.length <= minSegments}
            style={{
              ...iconBtnStyle,
              opacity: segments.length <= minSegments ? 0.35 : 1,
              cursor:
                segments.length <= minSegments ? "not-allowed" : "pointer",
            }}
            title="Remove subscript"
          >
            <Minus size={13} />
          </button>
        </div>
      ))}
      <Btn size="sm" icon={Plus} variant="subtle" onClick={add}>
        Add subscript
      </Btn>
    </div>
  );
}

// ── Create: New Global / Add Child (both are just SET on a fresh path) ──

export function NewNodeDialog({
  fixedGlobal,
  prefixChain = [],
  onClose,
  onCreated,
}) {
  const [globalName, setGlobalName] = useState(fixedGlobal || "");
  const [segments, setSegments] = useState(fixedGlobal ? [""] : []);
  const [value, setValue] = useState("");
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState(null);

  const trimmed = segments.map((s) => s.trim());
  const segmentsFilled = trimmed.every((s) => s.length > 0);
  const globalTrimmed = (fixedGlobal || globalName).trim();
  const globalValid = isValidGlobalName(globalTrimmed);
  const minSegments = fixedGlobal ? 1 : 0;
  const canSubmit =
    globalValid && segmentsFilled && trimmed.length >= minSegments && !busy;

  const newChain = trimmed
    .filter((s) => s.length > 0)
    .map((s) => ({ segment: s, numeric: isCanonicalNumber(s) }));
  const fullChain = [...prefixChain, ...newChain];
  const ref = formatRef(globalTrimmed || "GLOBAL", fullChain);
  const command = `SET ${ref}=${formatStringLiteral(value)}`;

  async function submit() {
    if (!canSubmit) return;
    setBusy(true);
    setError(null);
    try {
      const result = await api.command(command);
      if (!result.ok) {
        setError(result.error || "Command failed.");
        return;
      }
      onCreated({
        global: globalTrimmed,
        path: fullChain.map((c) => c.segment),
        chain: fullChain,
      });
      onClose();
    } catch (e) {
      setError(e.message);
    } finally {
      setBusy(false);
    }
  }

  return (
    <Modal
      title={fixedGlobal ? "Add Child Node" : "New Global"}
      icon={fixedGlobal ? FolderPlus : Database}
      onClose={onClose}
    >
      {!fixedGlobal && (
        <Field
          label="Global name"
          hint={
            globalName && !globalValid
              ? "Must match _?[A-Za-z][A-Za-z0-9._]*, \u2264128 bytes."
              : "A brand-new global starts existing the moment you SET a value into it — there's no separate \u201ccreate\u201d step in the language."
          }
        >
          <input
            autoFocus
            value={globalName}
            onChange={(e) => setGlobalName(e.target.value)}
            placeholder="ORDERS"
            style={{ ...inputStyle, fontFamily: "JetBrains Mono, monospace" }}
          />
        </Field>
      )}
      {fixedGlobal && (
        <Field label="Under">
          <div
            style={{
              fontFamily: "JetBrains Mono, monospace",
              fontSize: 13,
              color: C.textDim,
            }}
          >
            {formatRef(fixedGlobal, prefixChain)}
          </div>
        </Field>
      )}
      <Field
        label={fixedGlobal ? "New subscript(s)" : "Subscripts (optional)"}
        hint='Each row is one deeper level of the sparse tree — e.g. 1, then "LINES", then 3 builds ^ORDERS(1,"LINES",3).'
      >
        <PathBuilder
          segments={segments}
          onChange={setSegments}
          minSegments={minSegments}
        />
      </Field>
      <Field label="Value">
        <textarea
          rows={3}
          value={value}
          onChange={(e) => setValue(e.target.value)}
          placeholder="summary text"
          style={{
            ...inputStyle,
            fontFamily: "JetBrains Mono, monospace",
            resize: "vertical",
          }}
        />
      </Field>
      <CommandPreview command={command} />
      <ErrorBanner message={error} />
      <DialogFooter>
        <Btn variant="ghost" onClick={onClose}>
          Cancel
        </Btn>
        <Btn
          variant="primary"
          icon={Check}
          onClick={submit}
          disabled={!canSubmit}
        >
          {busy ? "Creating…" : "Create"}
        </Btn>
      </DialogFooter>
    </Modal>
  );
}

// ── Edit: SET on an existing node ────────────────────────────────────────

export function EditValueDialog({
  global,
  chain,
  currentValue,
  onClose,
  onSaved,
}) {
  const [value, setValue] = useState(currentValue ?? "");
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState(null);

  const ref = formatRef(global, chain);
  const command = `SET ${ref}=${formatStringLiteral(value)}`;

  async function submit() {
    setBusy(true);
    setError(null);
    try {
      const result = await api.command(command);
      if (!result.ok) {
        setError(result.error || "Command failed.");
        return;
      }
      onSaved();
      onClose();
    } catch (e) {
      setError(e.message);
    } finally {
      setBusy(false);
    }
  }

  return (
    <Modal title="Edit Value" icon={Pencil} onClose={onClose}>
      <Field label="Node">
        <div
          style={{
            fontFamily: "JetBrains Mono, monospace",
            fontSize: 14,
            fontWeight: 600,
          }}
        >
          {ref}
        </div>
      </Field>
      <Field label="Value">
        <textarea
          autoFocus
          rows={6}
          value={value}
          onChange={(e) => setValue(e.target.value)}
          style={{
            ...inputStyle,
            fontFamily: "JetBrains Mono, monospace",
            resize: "vertical",
          }}
        />
      </Field>
      <CommandPreview command={command} />
      <ErrorBanner message={error} />
      <DialogFooter>
        <Btn variant="ghost" onClick={onClose}>
          Cancel
        </Btn>
        <Btn variant="primary" icon={Check} onClick={submit} disabled={busy}>
          {busy ? "Saving…" : "Save"}
        </Btn>
      </DialogFooter>
    </Modal>
  );
}

// ── Delete: KILL (point- or subtree-kill, decided server-side) ──────────

export function KillDialog({ global, chain, hasChildren, onClose, onKilled }) {
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState(null);

  const ref = formatRef(global, chain);
  const command = `KILL ${ref}`;

  async function submit() {
    setBusy(true);
    setError(null);
    try {
      const result = await api.command(command);
      if (!result.ok) {
        setError(result.error || "Command failed.");
        return;
      }
      onKilled();
      onClose();
    } catch (e) {
      setError(e.message);
    } finally {
      setBusy(false);
    }
  }

  return (
    <Modal title="Kill Node" icon={Trash2} onClose={onClose}>
      <div
        style={{
          fontFamily: "JetBrains Mono, monospace",
          fontSize: 14,
          fontWeight: 600,
          marginBottom: 12,
        }}
      >
        {ref}
      </div>
      <div
        style={{
          fontSize: 13,
          color: C.textDim,
          marginBottom: 16,
          lineHeight: 1.55,
        }}
      >
        {hasChildren
          ? "This node has live descendants, so KILL will remove it and everything beneath it (Phase decides point- vs. subtree-kill automatically, based on whether live descendants exist — handbook §9)."
          : "This node's value will be removed."}{" "}
        Nothing is shredded from disk immediately — every prior revision stays
        reachable through History and Time Travel until a later{" "}
        <code>COMPACT TOMBSTONES</code> or <code>TRUNCATE HISTORY</code>.
      </div>
      <CommandPreview command={command} />
      <ErrorBanner message={error} />
      <DialogFooter>
        <Btn variant="ghost" onClick={onClose}>
          Cancel
        </Btn>
        <Btn
          variant="dangerSolid"
          icon={Trash2}
          onClick={submit}
          disabled={busy}
        >
          {busy ? "Killing…" : "Kill"}
        </Btn>
      </DialogFooter>
    </Modal>
  );
}

// ── Time travel: read-only, as of a past tx or timestamp (handbook Part VII) ──

export function TimeTravelDialog({ global, chain, currentTx, onClose }) {
  const [mode, setMode] = useState("tx");
  const [tx, setTx] = useState(currentTx != null ? String(currentTx) : "");
  const [ts, setTs] = useState("");
  const [history, setHistory] = useState(null);
  const [result, setResult] = useState(null);
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState(null);

  const ref = formatRef(global, chain);
  const path = chain.map((c) => c.segment);

  useEffect(() => {
    api
      .history(global, path)
      .then(setHistory)
      .catch(() => {});
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, []);

  async function view(opts) {
    const effective = opts || (mode === "tx" ? { tx: Number(tx) } : { ts });
    setBusy(true);
    setError(null);
    try {
      const res = await api.nodeAsOf(global, path, effective);
      setResult(res);
    } catch (e) {
      setError(e.message);
    } finally {
      setBusy(false);
    }
  }

  const bracketRef = (() => {
    const bracket = mode === "tx" ? `[${tx || "…"}]` : `["${ts || "…"}"]`;
    const segs = chain
      .map((c) =>
        c.numeric ? c.segment : `"${String(c.segment).replace(/"/g, '""')}"`,
      )
      .join(",");
    return `^${bracket}${global}${chain.length ? `(${segs})` : ""}`;
  })();

  const revisions = (history || []).filter((h) => !h.sentinel);

  return (
    <Modal title="Time Travel" icon={Rewind} onClose={onClose} width={540}>
      <div
        style={{
          fontFamily: "JetBrains Mono, monospace",
          fontSize: 14,
          fontWeight: 600,
          marginBottom: 4,
        }}
      >
        {ref}
      </div>
      <div
        style={{
          fontSize: 12,
          color: C.textFaint,
          marginBottom: 16,
          lineHeight: 1.5,
        }}
      >
        Read-only, exactly like <code>{bracketRef}</code> at the console
        (handbook Part VII) — there is no way to write through a time-traveled
        reference.
      </div>

      <div style={{ display: "flex", gap: 8, marginBottom: 14 }}>
        <Btn
          size="sm"
          variant={mode === "tx" ? "primary" : "subtle"}
          onClick={() => setMode("tx")}
        >
          By transaction
        </Btn>
        <Btn
          size="sm"
          variant={mode === "ts" ? "primary" : "subtle"}
          onClick={() => setMode("ts")}
        >
          By timestamp
        </Btn>
      </div>

      {mode === "tx" ? (
        <Field
          label="Transaction id"
          hint={currentTx != null ? `Current: tx ${currentTx}` : undefined}
        >
          <input
            type="number"
            value={tx}
            onChange={(e) => setTx(e.target.value)}
            style={{ ...inputStyle, fontFamily: "JetBrains Mono, monospace" }}
          />
        </Field>
      ) : (
        <Field label="Timestamp (UTC)">
          <input
            type="datetime-local"
            value={ts}
            onChange={(e) => setTs(e.target.value)}
            style={{ ...inputStyle, fontFamily: "JetBrains Mono, monospace" }}
          />
        </Field>
      )}

      {revisions.length > 0 && (
        <Field label="Jump to a recorded revision">
          <div style={{ display: "flex", flexWrap: "wrap", gap: 6 }}>
            {revisions
              .slice()
              .reverse()
              .map((h, i) => (
                <Btn
                  key={i}
                  size="sm"
                  variant="subtle"
                  onClick={() => {
                    setMode("tx");
                    setTx(String(h.tx));
                    view({ tx: h.tx });
                  }}
                >
                  tx {h.tx}
                  {h.deleted ? " (killed)" : ""}
                </Btn>
              ))}
          </div>
        </Field>
      )}

      <Btn
        variant="primary"
        icon={Eye}
        onClick={() => view()}
        disabled={busy || (mode === "tx" ? !tx : !ts)}
      >
        {busy ? "Loading…" : "View"}
      </Btn>

      <div style={{ marginTop: 14 }}>
        <ErrorBanner message={error} />
      </div>

      {result && (
        <Card style={{ padding: 14, marginTop: error ? 0 : 14 }}>
          <div
            style={{
              display: "flex",
              gap: 8,
              marginBottom: 10,
              flexWrap: "wrap",
            }}
          >
            <Badge tone={result.hasValue ? "success" : "neutral"}>
              {result.hasValue ? "had a value" : "no value"}
            </Badge>
            <Badge tone={result.hasChildren ? "violet" : "neutral"}>
              {result.hasChildren ? "had children" : "no children"}
            </Badge>
          </div>
          {result.hasValue ? (
            <div
              style={{
                fontFamily: "JetBrains Mono, monospace",
                fontSize: 13,
                whiteSpace: "pre-wrap",
                wordBreak: "break-all",
                color: C.codeText,
              }}
            >
              {result.value}
            </div>
          ) : (
            <div style={{ fontSize: 13, color: C.textFaint }}>
              Undefined at this point in time.
            </div>
          )}
          {result.revTx != null && (
            <div style={{ marginTop: 10, fontSize: 12, color: C.textFaint }}>
              last written at tx {result.revTx}
              {result.revTs ? ` · ${fmtTs(result.revTs)}` : ""}
            </div>
          )}
        </Card>
      )}
    </Modal>
  );
}
