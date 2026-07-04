import * as React from "react";
import { useQuery, useQueryClient } from "@tanstack/react-query";
import { api, formatRef, type PathSeg, type TreeNode } from "../../lib/api";
import { Input } from "../../components/ui/input";
import { Button } from "../../components/ui/button";
import { Badge } from "../../components/ui/badge";
import {
  ChevronRight,
  ChevronDown,
  Folder,
  FolderOpen,
  FileText,
  Search,
  Copy,
  RefreshCw,
  History as HistoryIcon,
} from "lucide-react";
import { cn } from "../../lib/utils";
import { toast } from "sonner";

interface Props {
  global: string;
}

/**
 * Left tree + right inspector, MongoDB-Compass-ish layout scoped to one
 * global. Nodes lazy-load on expand, filter narrows the visible subscripts
 * at each level by substring match on the segment.
 */
export function DocumentsView({ global }: Props) {
  const [selected, setSelected] = React.useState<PathSeg[]>([]);
  const [filter, setFilter] = React.useState("");

  return (
    <div className="flex h-full min-h-0">
      <div className="flex w-1/2 min-w-0 flex-col border-r border-border">
        <div className="flex items-center gap-2 border-b border-border bg-card/40 px-3 py-2">
          <div className="relative flex-1">
            <Search className="absolute left-2 top-1/2 size-3.5 -translate-y-1/2 text-muted-foreground" />
            <Input
              className="h-8 pl-7 text-xs"
              placeholder="Filter subscripts at each level..."
              value={filter}
              onChange={(e) => setFilter(e.target.value)}
            />
          </div>
        </div>
        <div className="min-h-0 flex-1 overflow-auto p-2 font-mono text-[13px]">
          <TreeRoot
            global={global}
            selected={selected}
            onSelect={setSelected}
            filter={filter}
          />
        </div>
      </div>
      <div className="flex w-1/2 min-w-0 flex-col">
        <NodeInspector global={global} path={selected} />
      </div>
    </div>
  );
}

function TreeRoot({
  global,
  selected,
  onSelect,
  filter,
}: {
  global: string;
  selected: PathSeg[];
  onSelect: (p: PathSeg[]) => void;
  filter: string;
}) {
  return (
    <ul className="space-y-0.5">
      <li>
        <button
          onClick={() => onSelect([])}
          className={cn(
            "flex w-full items-center gap-1 rounded px-1.5 py-1 text-left transition-colors",
            selected.length === 0
              ? "bg-primary/15 text-primary"
              : "hover:bg-accent/60",
          )}
        >
          <FolderOpen className="size-3.5 text-primary" />
          <span className="text-syntax-dml">^{global}</span>
        </button>
      </li>
      <TreeChildren
        global={global}
        path={[]}
        depth={1}
        selected={selected}
        onSelect={onSelect}
        filter={filter}
        forceOpen
      />
    </ul>
  );
}

function TreeChildren({
  global,
  path,
  depth,
  selected,
  onSelect,
  filter,
  forceOpen = false,
}: {
  global: string;
  path: PathSeg[];
  depth: number;
  selected: PathSeg[];
  onSelect: (p: PathSeg[]) => void;
  filter: string;
  forceOpen?: boolean;
}) {
  const enabled = forceOpen;
  const q = useQuery({
    queryKey: ["children", global, path],
    queryFn: () => api.children(global, path),
    enabled,
    retry: false,
  });

  if (!enabled) return null;
  if (q.isLoading)
    return (
      <li
        className="px-1.5 py-1 text-[11px] text-muted-foreground"
        style={{ paddingLeft: depth * 14 + 4 }}
      >
        Loading…
      </li>
    );
  if (q.isError)
    return (
      <li
        className="px-1.5 py-1 text-[11px] text-destructive"
        style={{ paddingLeft: depth * 14 + 4 }}
      >
        {(q.error as Error).message}
      </li>
    );

  const children = (q.data ?? []).filter((c) =>
    filter ? c.segment.toLowerCase().includes(filter.toLowerCase()) : true,
  );

  if (children.length === 0)
    return (
      <li
        className="px-1.5 py-1 text-[11px] italic text-muted-foreground"
        style={{ paddingLeft: depth * 14 + 4 }}
      >
        (no children)
      </li>
    );

  return (
    <>
      {children.map((c) => (
        <TreeItem
          key={`${c.numeric ? "n" : "s"}:${c.segment}`}
          node={c}
          global={global}
          path={path}
          depth={depth}
          selected={selected}
          onSelect={onSelect}
          filter={filter}
        />
      ))}
    </>
  );
}

function segEq(a: PathSeg, b: PathSeg) {
  return a.segment === b.segment && !!a.numeric === !!b.numeric;
}
function pathEq(a: PathSeg[], b: PathSeg[]) {
  return a.length === b.length && a.every((s, i) => segEq(s, b[i]));
}

function TreeItem({
  node,
  global,
  path,
  depth,
  selected,
  onSelect,
  filter,
}: {
  node: TreeNode;
  global: string;
  path: PathSeg[];
  depth: number;
  selected: PathSeg[];
  onSelect: (p: PathSeg[]) => void;
  filter: string;
}) {
  const [open, setOpen] = React.useState(false);
  const myPath: PathSeg[] = [
    ...path,
    { segment: node.segment, numeric: node.numeric },
  ];
  const isSelected = pathEq(myPath, selected);

  return (
    <li>
      <div
        className={cn(
          "group flex items-center gap-1 rounded px-1.5 py-1 transition-colors",
          isSelected ? "bg-primary/15 text-primary" : "hover:bg-accent/60",
        )}
        style={{ paddingLeft: depth * 14 + 4 }}
      >
        {node.hasChildren ? (
          <button
            onClick={() => setOpen((o) => !o)}
            className="grid size-4 place-items-center rounded hover:bg-accent"
          >
            {open ? (
              <ChevronDown className="size-3" />
            ) : (
              <ChevronRight className="size-3" />
            )}
          </button>
        ) : (
          <span className="size-4" />
        )}
        {node.hasChildren ? (
          open ? (
            <FolderOpen className="size-3.5 text-primary" />
          ) : (
            <Folder className="size-3.5 text-muted-foreground" />
          )
        ) : (
          <FileText className="size-3.5 text-muted-foreground" />
        )}
        <button
          onClick={() => onSelect(myPath)}
          className="min-w-0 flex-1 truncate text-left"
        >
          {node.numeric ? (
            <span className="text-syntax-number">{node.segment}</span>
          ) : (
            <span className="text-syntax-string">"{node.segment}"</span>
          )}
        </button>
        {node.hasValue && (
          <span
            title="has value"
            className="size-1.5 rounded-full bg-primary"
          />
        )}
      </div>
      {open && (
        <ul className="space-y-0.5">
          <TreeChildren
            global={global}
            path={myPath}
            depth={depth + 1}
            selected={selected}
            onSelect={onSelect}
            filter={filter}
            forceOpen
          />
        </ul>
      )}
    </li>
  );
}

function NodeInspector({ global, path }: { global: string; path: PathSeg[] }) {
  const qc = useQueryClient();
  const node = useQuery({
    queryKey: ["node", global, path],
    queryFn: () => api.node(global, path),
    retry: false,
  });
  const [showHist, setShowHist] = React.useState(false);
  const history = useQuery({
    queryKey: ["history", global, path],
    queryFn: () => api.history(global, path),
    enabled: showHist,
    retry: false,
  });

  const ref = formatRef(global, path);

  return (
    <>
      <div className="flex items-center gap-2 border-b border-border bg-card/40 px-3 py-2">
        <div className="min-w-0 flex-1">
          <div className="text-[10px] uppercase tracking-wider text-muted-foreground">
            Reference
          </div>
          <div className="truncate font-mono text-xs">{ref}</div>
        </div>
        <Button
          variant="ghost"
          size="icon"
          className="h-7 w-7"
          title="Copy reference"
          onClick={() => {
            navigator.clipboard.writeText(ref);
            toast.success("Copied");
          }}
        >
          <Copy className="size-3.5" />
        </Button>
        <Button
          variant="ghost"
          size="icon"
          className="h-7 w-7"
          title="Refresh"
          onClick={() => {
            qc.invalidateQueries({ queryKey: ["node", global, path] });
            qc.invalidateQueries({ queryKey: ["history", global, path] });
          }}
        >
          <RefreshCw className="size-3.5" />
        </Button>
      </div>
      <div className="min-h-0 flex-1 overflow-auto p-4 text-sm">
        {node.isLoading && (
          <div className="text-muted-foreground">Loading…</div>
        )}
        {node.isError && (
          <div className="text-destructive">
            {(node.error as Error).message}
          </div>
        )}
        {node.data && (
          <div className="space-y-4">
            <div className="flex flex-wrap gap-2">
              <Badge variant={node.data.exists ? "default" : "outline"}>
                {node.data.exists ? "exists" : "does not exist"}
              </Badge>
              {node.data.hasValue && <Badge variant="secondary">value</Badge>}
              {node.data.hasChildren && (
                <Badge variant="secondary">children</Badge>
              )}
            </div>

            {node.data.hasValue && (
              <div>
                <div className="mb-1 text-[10px] uppercase tracking-wider text-muted-foreground">
                  Value
                </div>
                <pre className="max-h-64 overflow-auto rounded-md border border-border bg-code-bg p-3 font-mono text-[12px] leading-relaxed">
                  {node.data.value}
                </pre>
              </div>
            )}

            <div className="grid grid-cols-2 gap-2 text-xs">
              <MetaRow label="tx" value={node.data.tx} />
              <MetaRow label="ts" value={node.data.ts} />
            </div>

            <div>
              <div className="mb-2 flex items-center justify-between">
                <div className="text-[10px] uppercase tracking-wider text-muted-foreground">
                  Revision history
                </div>
                <Button
                  size="sm"
                  variant="outline"
                  className="h-7"
                  onClick={() => setShowHist((s) => !s)}
                >
                  <HistoryIcon className="size-3.5" />
                  {showHist ? "Hide" : "Load"}
                </Button>
              </div>
              {showHist && history.isLoading && (
                <div className="text-xs text-muted-foreground">Loading…</div>
              )}
              {showHist && history.data && (
                <ul className="space-y-1 text-[12px]">
                  {history.data.map((h, i) =>
                    h.sentinel ? (
                      <li
                        key={i}
                        className="rounded border border-dashed border-border px-2 py-1 italic text-muted-foreground"
                      >
                        truncated at tx {h.truncatedAt}
                      </li>
                    ) : (
                      <li
                        key={i}
                        className="flex items-baseline gap-2 rounded border border-border px-2 py-1"
                      >
                        <span className="font-mono text-syntax-number">
                          tx {h.tx}
                        </span>
                        <span className="text-[10px] text-muted-foreground">
                          {h.ts}
                        </span>
                        {h.deleted ? (
                          <Badge variant="destructive" className="ml-auto">
                            deleted
                          </Badge>
                        ) : (
                          <span className="ml-auto truncate font-mono text-syntax-string">
                            "{h.value}"
                          </span>
                        )}
                      </li>
                    ),
                  )}
                </ul>
              )}
            </div>
          </div>
        )}
      </div>
    </>
  );
}

function MetaRow({ label, value }: { label: string; value: React.ReactNode }) {
  return (
    <div className="rounded-md border border-border/60 bg-background/50 px-2 py-1.5">
      <div className="text-[9px] uppercase tracking-wider text-muted-foreground">
        {label}
      </div>
      <div className="font-mono text-[12px]">{value ?? "—"}</div>
    </div>
  );
}