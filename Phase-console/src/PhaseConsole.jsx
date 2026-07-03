import React, { useEffect, useRef, useState } from "react";
import { api, formatRef } from "./api.js";
import {
  C,
  useTheme,
  Btn,
  Badge,
  Card,
  EmptyState,
  inputStyle,
  iconBtnStyle,
  fmtBytes,
  fmtTs,
  fmtNum,
} from "./theme.jsx";
import {
  NewNodeDialog,
  EditValueDialog,
  KillDialog,
  TimeTravelDialog,
} from "./Dialogs.jsx";
import LOGO_SRC from "./static/PhaseDB_logo.png";
import {
  ChevronRight,
  Database,
  Folder,
  FolderOpen,
  FileText,
  Play,
  RefreshCw,
  Plus,
  Pencil,
  FolderPlus,
  Rewind,
  Trash2,
  History as HistoryIcon,
  Sun,
  Moon,
  Monitor,
  Search,
  Terminal,
} from "lucide-react";

// ── Small shared bits ───────────────────────────────────────────────────────

function ValueDot() {
  return (
    <span
      title="has a value"
      style={{
        width: 6,
        height: 6,
        borderRadius: "50%",
        background: C.violet,
        display: "inline-block",
        flexShrink: 0,
        marginLeft: 6,
      }}
    />
  );
}

function pathsEqual(a, b) {
  if (!a || !b || a.length !== b.length) return false;
  for (let i = 0; i < a.length; i++) if (a[i] !== b[i]) return false;
  return true;
}

// ── Tree view ────────────────────────────────────────────────────────────

function TreeNode({ node, global, chain, depth, selected, onSelect }) {
  const [expanded, setExpanded] = useState(false);
  const [children, setChildren] = useState(null);
  const [loading, setLoading] = useState(false);
  const [error, setError] = useState(null);

  const nodeGlobal = node.isGlobal ? node.segment : global;
  const nodeChain = node.isGlobal
    ? []
    : [...chain, { segment: node.segment, numeric: node.numeric }];
  const path = nodeChain.map((c) => c.segment);
  const isSelected =
    selected &&
    selected.global === nodeGlobal &&
    pathsEqual(selected.path, path);

  async function handleClick() {
    onSelect({
      global: nodeGlobal,
      path,
      chain: nodeChain,
      isGlobal: node.isGlobal,
      hasValue: node.hasValue,
      hasChildren: node.hasChildren,
    });
    if (!node.hasChildren) return;
    if (!expanded && children === null) {
      setLoading(true);
      setError(null);
      try {
        setChildren(await api.children(nodeGlobal, path));
      } catch (e) {
        setError(e.message);
      } finally {
        setLoading(false);
      }
    }
    setExpanded((v) => !v);
  }

  const Icon = node.isGlobal
    ? Database
    : node.hasChildren
      ? expanded
        ? FolderOpen
        : Folder
      : FileText;

  return (
    <div>
      <div
        onClick={handleClick}
        style={{
          display: "flex",
          alignItems: "center",
          gap: 4,
          padding: "4px 8px",
          paddingLeft: depth * 14 + 8,
          cursor: "pointer",
          borderRadius: 6,
          fontSize: 12.5,
          fontFamily: "JetBrains Mono, monospace",
          background: isSelected ? C.violetSoft : "transparent",
          color: isSelected ? C.violet : C.textDim,
          userSelect: "none",
        }}
        onMouseEnter={(e) => {
          if (!isSelected) e.currentTarget.style.background = C.tint1;
        }}
        onMouseLeave={(e) => {
          if (!isSelected) e.currentTarget.style.background = "transparent";
        }}
      >
        {node.hasChildren ? (
          <ChevronRight
            size={12}
            style={{
              flexShrink: 0,
              transform: expanded ? "rotate(90deg)" : "none",
              transition: "transform 0.1s ease",
              color: C.textFaint,
            }}
          />
        ) : (
          <span style={{ width: 12, flexShrink: 0 }} />
        )}
        <Icon
          size={13}
          style={{
            flexShrink: 0,
            color: node.isGlobal ? C.cream : C.textFaint,
          }}
        />
        <span
          style={{
            overflow: "hidden",
            textOverflow: "ellipsis",
            whiteSpace: "nowrap",
            color: node.numeric
              ? C.syntaxNumber
              : isSelected
                ? C.violet
                : C.text,
          }}
        >
          {node.segment}
        </span>
        {node.hasValue && <ValueDot />}
      </div>
      {expanded && (
        <div>
          {loading && (
            <div
              style={{
                paddingLeft: (depth + 1) * 14 + 8,
                fontSize: 12,
                color: C.textFaint,
              }}
            >
              Loading…
            </div>
          )}
          {error && (
            <div
              style={{
                paddingLeft: (depth + 1) * 14 + 8,
                fontSize: 12,
                color: C.danger,
              }}
            >
              {error}
            </div>
          )}
          {children && children.length === 0 && (
            <div
              style={{
                paddingLeft: (depth + 1) * 14 + 8,
                fontSize: 12,
                color: C.textFaint,
                fontStyle: "italic",
              }}
            >
              (no children)
            </div>
          )}
          {children &&
            children.map((child) => (
              <TreeNode
                key={(child.numeric ? "n:" : "s:") + child.segment}
                node={child}
                global={nodeGlobal}
                chain={nodeChain}
                depth={depth + 1}
                selected={selected}
                onSelect={onSelect}
              />
            ))}
        </div>
      )}
    </div>
  );
}

function TreeView({ selected, onSelect, onNewGlobal }) {
  const [roots, setRoots] = useState(null);
  const [error, setError] = useState(null);
  const [filter, setFilter] = useState("");

  useEffect(() => {
    let cancelled = false;
    api
      .children(null, [])
      .then((kids) => {
        if (!cancelled) setRoots(kids);
      })
      .catch((e) => !cancelled && setError(e.message));
    return () => {
      cancelled = true;
    };
  }, []);

  const filtered = roots
    ? roots.filter((r) =>
        r.segment.toLowerCase().includes(filter.toLowerCase()),
      )
    : null;

  return (
    <div
      style={{
        display: "flex",
        flexDirection: "column",
        height: "100%",
        minHeight: 0,
      }}
    >
      <div style={{ padding: 10, display: "flex", gap: 6 }}>
        <div style={{ position: "relative", flex: 1 }}>
          <Search
            size={13}
            style={{
              position: "absolute",
              left: 9,
              top: 9,
              color: C.textFaint,
            }}
          />
          <input
            value={filter}
            onChange={(e) => setFilter(e.target.value)}
            placeholder="Filter globals…"
            style={{ ...inputStyle, paddingLeft: 28, fontSize: 12.5 }}
          />
        </div>
        <button
          title="New global"
          onClick={onNewGlobal}
          style={{
            ...iconBtnStyle,
            color: C.violet,
            borderColor: C.violetBorder,
          }}
        >
          <Plus size={15} />
        </button>
      </div>
      <div
        style={{
          flex: 1,
          overflowY: "auto",
          minHeight: 0,
          padding: "0 4px 8px",
        }}
      >
        {error && (
          <div style={{ color: C.danger, padding: 12, fontSize: 13 }}>
            {error}
          </div>
        )}
        {!roots && !error && (
          <div style={{ color: C.textFaint, padding: 12, fontSize: 13 }}>
            Loading globals…
          </div>
        )}
        {filtered && filtered.length === 0 && (
          <div style={{ color: C.textFaint, padding: 12, fontSize: 13 }}>
            No globals match.
          </div>
        )}
        {filtered &&
          filtered.map((r) => (
            <TreeNode
              key={r.segment}
              node={r}
              global={null}
              chain={[]}
              depth={0}
              selected={selected}
              onSelect={onSelect}
            />
          ))}
      </div>
    </div>
  );
}

// ── Inspector ────────────────────────────────────────────────────────────

function Inspector({
  selected,
  refreshToken,
  onEditValue,
  onAddChild,
  onKill,
  onTimeTravel,
}) {
  const [detail, setDetail] = useState(null);
  const [history, setHistory] = useState(null);
  const [loading, setLoading] = useState(false);
  const [historyLoading, setHistoryLoading] = useState(false);
  const [error, setError] = useState(null);

  const selGlobal = selected && selected.global;
  const selPathKey = selected ? selected.path.join("\u0001") : null;

  useEffect(() => {
    setDetail(null);
    setHistory(null);
    setError(null);
    if (!selected) return;
    setLoading(true);
    api
      .node(selected.global, selected.path)
      .then(setDetail)
      .catch((e) => setError(e.message))
      .finally(() => setLoading(false));
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [selGlobal, selPathKey, refreshToken]);

  if (!selected) {
    return (
      <EmptyState
        title="Nothing selected"
        subtitle="Pick a global or a node in the tree to inspect its value, metadata, and history."
      />
    );
  }

  const ref = formatRef(selected.global, selected.chain);

  function loadHistory() {
    setHistoryLoading(true);
    api
      .history(selected.global, selected.path)
      .then(setHistory)
      .catch((e) => setError(e.message))
      .finally(() => setHistoryLoading(false));
  }

  return (
    <div
      style={{ padding: 20, overflowY: "auto", height: "100%", minHeight: 0 }}
    >
      <div
        style={{
          fontFamily: "JetBrains Mono, monospace",
          fontSize: 15,
          fontWeight: 600,
          marginBottom: 12,
          wordBreak: "break-all",
          color: C.text,
        }}
      >
        {ref}
      </div>

      <div
        style={{ display: "flex", gap: 8, marginBottom: 16, flexWrap: "wrap" }}
      >
        {selected.isGlobal && <Badge tone="cream">global</Badge>}
        <Badge tone={detail?.hasValue ? "success" : "neutral"}>
          {detail?.hasValue ? "has value" : "no value"}
        </Badge>
        <Badge tone={detail?.hasChildren ? "violet" : "neutral"}>
          {detail?.hasChildren ? "has children" : "leaf"}
        </Badge>
      </div>

      {loading && (
        <div style={{ color: C.textFaint, fontSize: 13 }}>Loading…</div>
      )}
      {error && (
        <div style={{ color: C.danger, fontSize: 13, marginBottom: 12 }}>
          {error}
        </div>
      )}

      {detail && detail.hasValue && (
        <Card style={{ padding: 14, marginBottom: 16 }}>
          <div
            style={{
              fontSize: 11,
              color: C.textFaint,
              marginBottom: 6,
              textTransform: "uppercase",
              letterSpacing: 0.5,
            }}
          >
            Value
          </div>
          <div
            style={{
              fontFamily: "JetBrains Mono, monospace",
              fontSize: 13,
              whiteSpace: "pre-wrap",
              wordBreak: "break-all",
              color: C.codeText,
            }}
          >
            {detail.value}
          </div>
          <div style={{ marginTop: 10, fontSize: 12, color: C.textFaint }}>
            tx {detail.tx} · {fmtTs(detail.ts)}
          </div>
        </Card>
      )}

      <div
        style={{ display: "flex", gap: 8, marginBottom: 16, flexWrap: "wrap" }}
      >
        <Btn
          size="sm"
          icon={Pencil}
          onClick={() =>
            onEditValue({
              global: selected.global,
              chain: selected.chain,
              currentValue: detail?.value ?? "",
            })
          }
        >
          Edit value
        </Btn>
        <Btn
          size="sm"
          icon={FolderPlus}
          variant="subtle"
          onClick={() =>
            onAddChild({ global: selected.global, chain: selected.chain })
          }
        >
          Add child
        </Btn>
        <Btn
          size="sm"
          icon={Rewind}
          variant="subtle"
          onClick={() =>
            onTimeTravel({ global: selected.global, chain: selected.chain })
          }
        >
          Time travel
        </Btn>
        {detail?.exists && (
          <Btn
            size="sm"
            icon={Trash2}
            variant="danger"
            onClick={() =>
              onKill({
                global: selected.global,
                chain: selected.chain,
                hasChildren: detail.hasChildren,
              })
            }
          >
            Kill
          </Btn>
        )}
        <Btn
          size="sm"
          icon={HistoryIcon}
          onClick={loadHistory}
          disabled={historyLoading}
        >
          {historyLoading ? "Loading history…" : "Load history"}
        </Btn>
      </div>

      {history && (
        <Card style={{ padding: 14 }}>
          <div
            style={{
              fontSize: 11,
              color: C.textFaint,
              marginBottom: 10,
              textTransform: "uppercase",
              letterSpacing: 0.5,
            }}
          >
            History ({history.length})
          </div>
          {history.length === 0 && (
            <div style={{ color: C.textFaint, fontSize: 13 }}>
              No history recorded.
            </div>
          )}
          <div style={{ display: "flex", flexDirection: "column", gap: 10 }}>
            {history
              .slice()
              .reverse()
              .map((h, i) =>
                h.sentinel ? (
                  <div
                    key={i}
                    style={{
                      borderLeft: "2px dashed " + C.border,
                      paddingLeft: 10,
                      fontSize: 12,
                      color: C.textFaint,
                    }}
                  >
                    history truncated before tx {h.truncatedAt}
                  </div>
                ) : (
                  <div
                    key={i}
                    style={{
                      borderLeft:
                        "2px solid " + (h.deleted ? C.danger : C.violet),
                      paddingLeft: 10,
                    }}
                  >
                    <div
                      style={{
                        fontSize: 12,
                        color: C.textFaint,
                        display: "flex",
                        gap: 8,
                        alignItems: "center",
                      }}
                    >
                      <span>
                        tx {h.tx} · {fmtTs(h.ts)}
                      </span>
                      {h.deleted && <Badge tone="danger">killed</Badge>}
                    </div>
                    {!h.deleted && (
                      <div
                        style={{
                          fontFamily: "JetBrains Mono, monospace",
                          fontSize: 12.5,
                          whiteSpace: "pre-wrap",
                          wordBreak: "break-all",
                          color: C.text,
                          marginTop: 2,
                        }}
                      >
                        {h.value}
                      </div>
                    )}
                  </div>
                ),
              )}
          </div>
        </Card>
      )}
    </div>
  );
}

// ── Command console ──────────────────────────────────────────────────────

function ConsolePanel() {
  const [text, setText] = useState("");
  const [log, setLog] = useState([]);
  const [running, setRunning] = useState(false);
  const textareaRef = useRef(null);
  const logEndRef = useRef(null);

  useEffect(() => {
    logEndRef.current?.scrollIntoView({ block: "nearest" });
  }, [log.length]);

  async function run() {
    const command = text;
    if (!command.trim() || running) return;
    setRunning(true);
    try {
      const result = await api.command(command);
      setLog((l) => [...l, { command, ...result }]);
      setText("");
    } catch (e) {
      setLog((l) => [
        ...l,
        { command, ok: false, output: "", value: null, error: e.message },
      ]);
    } finally {
      setRunning(false);
    }
  }

  async function resetSession() {
    await api.resetSession();
    setLog((l) => [
      ...l,
      {
        command: ".reset",
        ok: true,
        output:
          "(session reset — locals and routine source cleared; database contents untouched)",
        value: null,
        error: null,
      },
    ]);
  }

  function onKeyDown(e) {
    if ((e.metaKey || e.ctrlKey) && e.key === "Enter") {
      e.preventDefault();
      run();
    }
  }

  return (
    <div
      style={{
        display: "flex",
        flexDirection: "column",
        height: "100%",
        minHeight: 0,
      }}
    >
      <div
        style={{
          flex: 1,
          overflowY: "auto",
          minHeight: 0,
          padding: "12px 16px",
          fontFamily: "JetBrains Mono, monospace",
          fontSize: 12.5,
        }}
      >
        {log.length === 0 && (
          <div style={{ color: C.textFaint, lineHeight: 1.6 }}>
            Run Phase source directly against this database — SET, KILL, WRITE,
            FOR, IF, bare expressions, all of it. This is the only way the
            console writes: there is no separate "edit value" form.
            Cmd/Ctrl+Enter to run.
          </div>
        )}
        {log.map((entry, i) => (
          <div key={i} style={{ marginBottom: 14 }}>
            <div style={{ color: C.violet, whiteSpace: "pre-wrap" }}>
              phase# {entry.command}
            </div>
            {entry.output ? (
              <div style={{ color: C.text, whiteSpace: "pre-wrap" }}>
                {entry.output}
              </div>
            ) : null}
            {entry.value !== null && entry.value !== undefined ? (
              <div style={{ color: C.cream }}>- : {entry.value}</div>
            ) : null}
            {entry.error ? (
              <div style={{ color: C.danger, whiteSpace: "pre-wrap" }}>
                {entry.error}
              </div>
            ) : null}
          </div>
        ))}
        <div ref={logEndRef} />
      </div>
      <div
        style={{
          borderTop: "1px solid " + C.border,
          padding: 10,
          display: "flex",
          gap: 8,
          alignItems: "flex-end",
          flexShrink: 0,
        }}
      >
        <textarea
          ref={textareaRef}
          value={text}
          onChange={(e) => setText(e.target.value)}
          onKeyDown={onKeyDown}
          rows={3}
          placeholder='SET ^ORDERS(1)="summary text"'
          style={{
            ...inputStyle,
            resize: "vertical",
            fontFamily: "JetBrains Mono, monospace",
            lineHeight: 1.5,
          }}
        />
        <div style={{ display: "flex", flexDirection: "column", gap: 6 }}>
          <Btn variant="primary" icon={Play} onClick={run} disabled={running}>
            Run
          </Btn>
          <Btn variant="ghost" icon={RefreshCw} onClick={resetSession}>
            Reset
          </Btn>
        </div>
      </div>
    </div>
  );
}

// ── Stats footer ─────────────────────────────────────────────────────────

function StatsFooter({ stats }) {
  if (!stats) return null;

  return (
    <div
      style={{
        padding: "10px 14px",
        borderTop: "1px solid " + C.border,
        fontSize: 11,
        color: C.textFaint,
        display: "flex",
        flexDirection: "column",
        gap: 3,
      }}
    >
      <div style={{ display: "flex", justifyContent: "space-between" }}>
        <span>Globals</span>
        <span>{fmtNum(stats.globalCount)}</span>
      </div>
      <div style={{ display: "flex", justifyContent: "space-between" }}>
        <span>Last tx</span>
        <span>{fmtNum(stats.txId)}</span>
      </div>
      <div style={{ display: "flex", justifyContent: "space-between" }}>
        <span>File size</span>
        <span>{fmtBytes(stats.dbFileSizeBytes)}</span>
      </div>
      <div
        title={stats.dbPath}
        style={{
          overflow: "hidden",
          textOverflow: "ellipsis",
          whiteSpace: "nowrap",
          marginTop: 4,
        }}
      >
        {stats.dbPath}
      </div>
    </div>
  );
}

// ── App shell ────────────────────────────────────────────────────────────

const THEME_ICONS = { system: Monitor, light: Sun, dark: Moon };

function parentSelectionOf(sel) {
  if (!sel || sel.chain.length === 0) return null;
  const parentChain = sel.chain.slice(0, -1);
  return {
    global: sel.global,
    path: parentChain.map((c) => c.segment),
    chain: parentChain,
    isGlobal: parentChain.length === 0,
  };
}

export default function PhaseConsole() {
  const { mode, setMode } = useTheme();
  const [selected, setSelected] = useState(null);
  const [dialog, setDialog] = useState(null);
  const [treeVersion, setTreeVersion] = useState(0);
  const [refreshToken, setRefreshToken] = useState(0);
  const [stats, setStats] = useState(null);
  const ThemeIcon = THEME_ICONS[mode];

  function reloadStats() {
    api
      .stats()
      .then(setStats)
      .catch(() => {});
  }

  useEffect(reloadStats, [treeVersion]);

  function cycleTheme() {
    setMode(mode === "system" ? "light" : mode === "light" ? "dark" : "system");
  }

  function closeDialog() {
    setDialog(null);
  }

  function onNodeCreated(node) {
    setSelected({ ...node, isGlobal: node.chain.length === 0 });
    setTreeVersion((v) => v + 1);
  }

  function onValueSaved() {
    setRefreshToken((v) => v + 1);
  }

  function onNodeKilled() {
    setSelected((sel) => parentSelectionOf(sel));
    setTreeVersion((v) => v + 1);
  }

  return (
    <div
      style={{
        display: "flex",
        height: "100vh",
        width: "100%",
        background: C.bg,
        color: C.text,
        fontFamily: "Inter, sans-serif",
        overflow: "hidden",
      }}
    >
      {/* Sidebar: tree view */}
      <div
        style={{
          width: 300,
          flexShrink: 0,
          display: "flex",
          flexDirection: "column",
          borderRight: "1px solid " + C.border,
          background: C.bgPanel,
        }}
      >
        <div
          style={{
            padding: "14px 16px",
            display: "flex",
            alignItems: "center",
            gap: 10,
            borderBottom: "1px solid " + C.border,
          }}
        >
          <img
            src={LOGO_SRC}
            alt=""
            style={{ width: 28, height: 28, borderRadius: 8, flexShrink: 0 }}
          />
          <div>
            <div
              style={{
                fontFamily: "Space Grotesk, sans-serif",
                fontWeight: 700,
                fontSize: 15,
              }}
            >
              Phase Console
            </div>
            <div style={{ fontSize: 11, color: C.textFaint }}>
              sparse-tree browser
            </div>
          </div>
          <button
            title={"Theme: " + mode}
            onClick={cycleTheme}
            style={{ ...iconBtnStyle, marginLeft: "auto" }}
          >
            <ThemeIcon size={14} />
          </button>
        </div>

        <TreeView
          key={treeVersion}
          selected={selected}
          onSelect={setSelected}
          onNewGlobal={() => setDialog({ type: "new-global" })}
        />
        <StatsFooter stats={stats} />
      </div>

      {/* Main: inspector (top) + command console (bottom) */}
      <div
        style={{
          flex: 1,
          display: "flex",
          flexDirection: "column",
          minWidth: 0,
        }}
      >
        <div
          style={{
            flex: "1 1 55%",
            minHeight: 0,
            borderBottom: "1px solid " + C.border,
          }}
        >
          <Inspector
            selected={selected}
            refreshToken={refreshToken}
            onEditValue={(p) => setDialog({ type: "edit", ...p })}
            onAddChild={(p) => setDialog({ type: "add-child", ...p })}
            onKill={(p) => setDialog({ type: "kill", ...p })}
            onTimeTravel={(p) => setDialog({ type: "time-travel", ...p })}
          />
        </div>
        <div
          style={{
            flex: "1 1 45%",
            minHeight: 0,
            display: "flex",
            flexDirection: "column",
          }}
        >
          <div
            style={{
              padding: "8px 16px",
              borderBottom: "1px solid " + C.border,
              display: "flex",
              alignItems: "center",
              gap: 8,
              fontSize: 12,
              color: C.textFaint,
              flexShrink: 0,
            }}
          >
            <Terminal size={13} />
            Command Console
          </div>
          <div style={{ flex: 1, minHeight: 0 }}>
            <ConsolePanel />
          </div>
        </div>
      </div>

      {dialog?.type === "new-global" && (
        <NewNodeDialog onClose={closeDialog} onCreated={onNodeCreated} />
      )}
      {dialog?.type === "add-child" && (
        <NewNodeDialog
          fixedGlobal={dialog.global}
          prefixChain={dialog.chain}
          onClose={closeDialog}
          onCreated={onNodeCreated}
        />
      )}
      {dialog?.type === "edit" && (
        <EditValueDialog
          global={dialog.global}
          chain={dialog.chain}
          currentValue={dialog.currentValue}
          onClose={closeDialog}
          onSaved={onValueSaved}
        />
      )}
      {dialog?.type === "kill" && (
        <KillDialog
          global={dialog.global}
          chain={dialog.chain}
          hasChildren={dialog.hasChildren}
          onClose={closeDialog}
          onKilled={onNodeKilled}
        />
      )}
      {dialog?.type === "time-travel" && (
        <TimeTravelDialog
          global={dialog.global}
          chain={dialog.chain}
          currentTx={stats?.txId}
          onClose={closeDialog}
        />
      )}
    </div>
  );
}
