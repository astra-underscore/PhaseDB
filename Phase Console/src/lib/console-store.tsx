/**
 * Command history + saved queries, persisted in localStorage. Kept tiny and
 * dependency-free — this is UI polish, not a database.
 */
import * as React from "react";

const HISTORY_KEY = "phase-console.history";
const SAVED_KEY = "phase-console.saved";
const MAX_HISTORY = 200;

export interface HistoryItem {
  id: string;
  command: string;
  ok: boolean;
  ts: number;
  error?: string | null;
}

export interface SavedQuery {
  id: string;
  name: string;
  command: string;
}

function read<T>(key: string, fallback: T): T {
  if (typeof window === "undefined") return fallback;
  try {
    const raw = localStorage.getItem(key);
    return raw ? (JSON.parse(raw) as T) : fallback;
  } catch {
    return fallback;
  }
}

function write<T>(key: string, value: T) {
  localStorage.setItem(key, JSON.stringify(value));
  window.dispatchEvent(new CustomEvent(`phase-console:${key}`));
}

export function useHistory() {
  const [items, setItems] = React.useState<HistoryItem[]>(() =>
    read<HistoryItem[]>(HISTORY_KEY, []),
  );
  React.useEffect(() => {
    const on = () => setItems(read<HistoryItem[]>(HISTORY_KEY, []));
    window.addEventListener(`phase-console:${HISTORY_KEY}`, on);
    return () =>
      window.removeEventListener(`phase-console:${HISTORY_KEY}`, on);
  }, []);
  const push = React.useCallback(
    (item: Omit<HistoryItem, "id" | "ts">) => {
      const next: HistoryItem = {
        ...item,
        id: crypto.randomUUID(),
        ts: Date.now(),
      };
      const list = [next, ...read<HistoryItem[]>(HISTORY_KEY, [])].slice(
        0,
        MAX_HISTORY,
      );
      write(HISTORY_KEY, list);
    },
    [],
  );
  const clear = React.useCallback(() => write(HISTORY_KEY, []), []);
  return { items, push, clear };
}

export function useSaved() {
  const [items, setItems] = React.useState<SavedQuery[]>(() =>
    read<SavedQuery[]>(SAVED_KEY, []),
  );
  React.useEffect(() => {
    const on = () => setItems(read<SavedQuery[]>(SAVED_KEY, []));
    window.addEventListener(`phase-console:${SAVED_KEY}`, on);
    return () => window.removeEventListener(`phase-console:${SAVED_KEY}`, on);
  }, []);
  const save = React.useCallback((name: string, command: string) => {
    const list = [
      { id: crypto.randomUUID(), name, command },
      ...read<SavedQuery[]>(SAVED_KEY, []),
    ];
    write(SAVED_KEY, list);
  }, []);
  const remove = React.useCallback((id: string) => {
    write(
      SAVED_KEY,
      read<SavedQuery[]>(SAVED_KEY, []).filter((q) => q.id !== id),
    );
  }, []);
  return { items, save, remove };
}

export function highlightPhase(source: string): React.ReactNode {
  // Very small syntax highlighter — keeps the console preview lively without
  // pulling in a full grammar. Matches strings, numbers, $/^ pseudos, and a
  // handful of Phase keywords.
  const KEYWORDS =
    /\b(SET|KILL|WRITE|READ|IF|ELSE|FOR|EACH|IN|DO|WHILE|QUIT|NEW|CALL|RETURN|HANDLE|CATCH|RETRY|TRANSACTION|COMMIT|ROLLBACK|MERGE|BREAK|INDEX|ON|DELETE|AS|REBUILD|TRUNCATE|HISTORY|LOCK|UNLOCK)\b/g;
  const tokens: Array<{ type: string; text: string }> = [];
  const re =
    /("(?:[^"]|"")*")|(\$[A-Za-z_]+)|(\^[A-Za-z_][A-Za-z0-9._]*)|(-?\d+(?:\.\d+)?)|(\s+)|([A-Za-z_][A-Za-z0-9_]*)|([^\s])/g;
  let m: RegExpExecArray | null;
  while ((m = re.exec(source)) !== null) {
    if (m[1]) tokens.push({ type: "string", text: m[1] });
    else if (m[2]) tokens.push({ type: "pseudo", text: m[2] });
    else if (m[3]) tokens.push({ type: "dml", text: m[3] });
    else if (m[4]) tokens.push({ type: "number", text: m[4] });
    else if (m[5]) tokens.push({ type: "ws", text: m[5] });
    else if (m[6])
      tokens.push({
        type: KEYWORDS.test(m[6]) ? "keyword" : "ident",
        text: m[6],
      });
    else if (m[7]) tokens.push({ type: "op", text: m[7] });
    KEYWORDS.lastIndex = 0;
  }
  const color: Record<string, string> = {
    string: "text-syntax-string",
    pseudo: "text-syntax-pseudo",
    dml: "text-syntax-dml",
    number: "text-syntax-number",
    keyword: "text-syntax-keyword font-semibold",
    op: "text-syntax-operator",
    ident: "",
    ws: "",
  };
  return tokens.map((t, i) =>
    t.type === "ws" ? (
      t.text
    ) : (
      <span key={i} className={color[t.type]}>
        {t.text}
      </span>
    ),
  );
}