import * as React from "react";
import { useQuery, useQueryClient } from "@tanstack/react-query";
import { indexes, isValidGlobalName, type PathSeg } from "../../lib/api";
import { Button } from "../../components/ui/button";
import { Input } from "../../components/ui/input";
import { Badge } from "../../components/ui/badge";
import {
  Dialog,
  DialogContent,
  DialogHeader,
  DialogTitle,
  DialogFooter,
} from "../../components/ui/dialog";
import {
  ListTree,
  Plus,
  Trash2,
  RefreshCw,
  Search,
  Star,
  RotateCw,
} from "lucide-react";
import { toast } from "sonner";
import { cn } from "../../lib/utils";

/**
 * Indexes tab: list ^_IDXMETA entries and provide CRUD via the interpreter
 * (INDEX ON / INDEX DELETE / REBUILD INDEX), plus a $INDEXLOOKUP "explain"
 * panel that shows the composed command and its resulting keys.
 */
export function IndexesView({ activeGlobal }: { activeGlobal: string | null }) {
  const qc = useQueryClient();
  const list = useQuery({
    queryKey: ["indexes"],
    queryFn: () => indexes.list(),
    retry: false,
  });
  const [createOpen, setCreateOpen] = React.useState(false);
  const [lookup, setLookup] = React.useState<{
    name: string;
    value: string;
  } | null>(null);

  return (
    <div className="flex h-full min-h-0 flex-col">
      <div className="flex items-center gap-2 border-b border-border bg-card/40 px-4 py-3">
        <ListTree className="size-4 text-primary" />
        <div className="text-sm font-medium">Secondary indexes</div>
        <Badge variant="outline" className="ml-1 text-[10px]">
          ^_IDXMETA
        </Badge>
        <div className="ml-auto flex items-center gap-2">
          <Button
            size="sm"
            variant="outline"
            onClick={() =>
              qc.invalidateQueries({ queryKey: ["indexes"] })
            }
          >
            <RefreshCw className="size-3.5" />
            Refresh
          </Button>
          <Button size="sm" onClick={() => setCreateOpen(true)}>
            <Plus className="size-3.5" />
            New index
          </Button>
        </div>
      </div>
      <div className="min-h-0 flex-1 overflow-auto p-4">
        {list.isLoading && (
          <div className="text-sm text-muted-foreground">Loading…</div>
        )}
        {list.isError && (
          <div className="text-sm text-destructive">
            {(list.error as Error).message}
          </div>
        )}
        {list.data && list.data.length === 0 && (
          <div className="mx-auto max-w-md rounded-lg border border-dashed border-border p-8 text-center">
            <ListTree className="mx-auto mb-3 size-8 text-muted-foreground" />
            <div className="text-sm font-medium">No indexes defined</div>
            <p className="mt-1 text-xs text-muted-foreground">
              Create one with <span className="font-mono">INDEX ON …</span>{" "}
              (handbook Part IX).
            </p>
          </div>
        )}
        {list.data && list.data.length > 0 && (
          <ul className="space-y-2">
            {list.data.map((idx) => (
              <li
                key={idx.name}
                className="flex items-center gap-3 rounded-lg border border-border bg-card p-3"
              >
                <ListTree className="size-4 text-primary" />
                <div className="min-w-0 flex-1">
                  <div className="font-mono text-sm font-medium">
                    {idx.name}
                  </div>
                  {/* What this index actually covers, e.g. ^ORDERS(*, "STATUS")
                      with the wildcard position rendered as `*`. Previously
                      only status/lastPath were shown, so there was no way to
                      tell what an index was even indexing from this list. */}
                  <div className="mt-0.5 truncate font-mono text-[11px] text-primary/80">
                    ^{idx.globalName}(
                    {Array.from({ length: idx.wildcardPosition + 1 }, (_, i) =>
                      i === idx.wildcardPosition ? "*" : "…",
                    ).join(", ")}
                    )
                  </div>
                  <div className="mt-0.5 truncate font-mono text-[11px] text-muted-foreground">
                    {idx.lastPath ?? "—"}
                  </div>
                </div>
                <Badge
                  variant={idx.status === "READY" ? "default" : "secondary"}
                  className={cn(
                    idx.status === "READY" && "bg-success text-background",
                  )}
                >
                  {idx.status ?? "unknown"}
                </Badge>
                <Button
                  size="sm"
                  variant="outline"
                  onClick={() => setLookup({ name: idx.name, value: "" })}
                  title="$INDEXLOOKUP"
                >
                  <Search className="size-3.5" />
                </Button>
                <Button
                  size="sm"
                  variant="outline"
                  onClick={async () => {
                    const r = await indexes.rebuild(idx.name);
                    if (r.ok) {
                      toast.success(`Rebuilt ${idx.name}`);
                      qc.invalidateQueries({ queryKey: ["indexes"] });
                    } else toast.error(r.error ?? "Rebuild failed");
                  }}
                  title="Rebuild"
                >
                  <RotateCw className="size-3.5" />
                </Button>
                <Button
                  size="sm"
                  variant="outline"
                  onClick={async () => {
                    if (!confirm(`Drop index "${idx.name}"?`)) return;
                    const r = await indexes.drop(idx.name);
                    if (r.ok) {
                      toast.success(`Dropped ${idx.name}`);
                      qc.invalidateQueries({ queryKey: ["indexes"] });
                    } else toast.error(r.error ?? "Drop failed");
                  }}
                  title="Drop"
                >
                  <Trash2 className="size-3.5" />
                </Button>
              </li>
            ))}
          </ul>
        )}
      </div>

      {createOpen && (
        <CreateIndexDialog
          initialGlobal={activeGlobal}
          onClose={() => setCreateOpen(false)}
          onCreated={() =>
            qc.invalidateQueries({ queryKey: ["indexes"] })
          }
        />
      )}
      {lookup && (
        <LookupDialog
          indexName={lookup.name}
          onClose={() => setLookup(null)}
        />
      )}
    </div>
  );
}

function CreateIndexDialog({
  initialGlobal,
  onClose,
  onCreated,
}: {
  initialGlobal: string | null;
  onClose: () => void;
  onCreated: () => void;
}) {
  const [name, setName] = React.useState("");
  const [global, setGlobal] = React.useState(initialGlobal ?? "");
  const [segs, setSegs] = React.useState<PathSeg[]>([{ segment: "*" }]);
  const [starIdx, setStarIdx] = React.useState(0);
  const [error, setError] = React.useState<string | null>(null);
  const [busy, setBusy] = React.useState(false);

  const chain: PathSeg[] = segs.map((s, i) =>
    i === starIdx ? { segment: "*" } : s,
  );
  const preview = `INDEX ON ^${global}(${chain
    .map((c, i) =>
      i === starIdx
        ? "*"
        : c.numeric
          ? c.segment
          : `"${(c.segment || "").replace(/"/g, '""')}"`,
    )
    .join(",")}) AS ${name || "<name>"}`;

  const valid = isValidGlobalName(global) && name.length > 0;

  return (
    <Dialog open onOpenChange={onClose}>
      <DialogContent className="max-w-lg">
        <DialogHeader>
          <DialogTitle>Create secondary index</DialogTitle>
        </DialogHeader>
        <div className="space-y-4 py-2">
          <div>
            <label className="text-xs text-muted-foreground">
              Index name
            </label>
            <Input
              value={name}
              onChange={(e) => setName(e.target.value)}
              placeholder="ORDERS_BY_CUSTOMER"
              className="mt-1 font-mono"
            />
          </div>
          <div>
            <label className="text-xs text-muted-foreground">Global</label>
            <Input
              value={global}
              onChange={(e) => setGlobal(e.target.value)}
              placeholder="ORDERS"
              className="mt-1 font-mono"
            />
          </div>
          <div>
            <label className="text-xs text-muted-foreground">
              Subscript pattern, starred position is indexed
            </label>
            <div className="mt-1 space-y-1.5">
              {segs.map((s, i) => (
                <div key={i} className="flex items-center gap-1.5">
                  <button
                    type="button"
                    onClick={() => setStarIdx(i)}
                    className={cn(
                      "grid size-8 place-items-center rounded-md border font-mono transition-colors",
                      i === starIdx
                        ? "border-primary bg-primary/10 text-primary"
                        : "border-border hover:bg-accent",
                    )}
                    title="Mark as indexed position"
                  >
                    {i === starIdx ? <Star className="size-3.5" /> : "•"}
                  </button>
                  <Input
                    disabled={i === starIdx}
                    value={i === starIdx ? "*" : s.segment}
                    onChange={(e) => {
                      const next = [...segs];
                      next[i] = { ...next[i], segment: e.target.value };
                      setSegs(next);
                    }}
                    className="font-mono text-xs"
                    placeholder="value or *"
                  />
                  <label className="flex items-center gap-1 text-[11px] text-muted-foreground">
                    <input
                      type="checkbox"
                      checked={!!s.numeric}
                      onChange={(e) => {
                        const next = [...segs];
                        next[i] = { ...next[i], numeric: e.target.checked };
                        setSegs(next);
                      }}
                      disabled={i === starIdx}
                    />
                    num
                  </label>
                  <Button
                    variant="ghost"
                    size="icon"
                    className="h-8 w-8"
                    onClick={() => {
                      setSegs(segs.filter((_, idx) => idx !== i));
                      if (starIdx === i) setStarIdx(0);
                      else if (starIdx > i) setStarIdx(starIdx - 1);
                    }}
                  >
                    <Trash2 className="size-3.5" />
                  </Button>
                </div>
              ))}
              <Button
                variant="outline"
                size="sm"
                onClick={() => setSegs([...segs, { segment: "" }])}
              >
                <Plus className="size-3.5" />
                Add subscript
              </Button>
            </div>
          </div>
          <div>
            <div className="mb-1 text-[10px] uppercase tracking-wider text-muted-foreground">
              Command
            </div>
            <pre className="overflow-x-auto rounded-md border border-border bg-code-bg p-2 font-mono text-[11px]">
              {preview}
            </pre>
          </div>
          {error && (
            <div className="rounded border border-destructive/40 bg-destructive/10 px-3 py-2 text-xs text-destructive">
              {error}
            </div>
          )}
        </div>
        <DialogFooter>
          <Button variant="outline" onClick={onClose}>
            Cancel
          </Button>
          <Button
            disabled={!valid || busy}
            onClick={async () => {
              setBusy(true);
              setError(null);
              const res = await indexes.create(name, global, chain);
              setBusy(false);
              if (res.ok) {
                toast.success(`Created index ${name}`);
                onCreated();
                onClose();
              } else setError(res.error);
            }}
          >
            Create
          </Button>
        </DialogFooter>
      </DialogContent>
    </Dialog>
  );
}

function LookupDialog({
  indexName,
  onClose,
}: {
  indexName: string;
  onClose: () => void;
}) {
  const [value, setValue] = React.useState("");
  const [result, setResult] = React.useState<
    { ok: true; keys: string[] } | { ok: false; error: string } | null
  >(null);
  const cmd = `$INDEXLOOKUP("${indexName.replace(/"/g, '""')}","${value.replace(/"/g, '""')}")`;

  return (
    <Dialog open onOpenChange={onClose}>
      <DialogContent>
        <DialogHeader>
          <DialogTitle>
            <span className="font-mono">$INDEXLOOKUP</span> · {indexName}
          </DialogTitle>
        </DialogHeader>
        <div className="space-y-3 py-2">
          <div>
            <label className="text-xs text-muted-foreground">
              Indexed value
            </label>
            <Input
              value={value}
              onChange={(e) => setValue(e.target.value)}
              className="mt-1 font-mono"
              autoFocus
            />
          </div>
          <div>
            <div className="mb-1 text-[10px] uppercase tracking-wider text-muted-foreground">
              Command
            </div>
            <pre className="overflow-x-auto rounded-md border border-border bg-code-bg p-2 font-mono text-[11px]">
              {cmd}
            </pre>
          </div>
          {result && result.ok && (
            <div>
              <div className="mb-1 text-[10px] uppercase tracking-wider text-muted-foreground">
                Matched keys ({result.keys.length})
              </div>
              {result.keys.length === 0 ? (
                <div className="text-xs italic text-muted-foreground">
                  No matches
                </div>
              ) : (
                <ul className="max-h-40 space-y-1 overflow-auto font-mono text-[11px]">
                  {result.keys.map((k, i) => (
                    <li
                      key={i}
                      className="rounded border border-border px-2 py-1"
                    >
                      {k}
                    </li>
                  ))}
                </ul>
              )}
            </div>
          )}
          {result && !result.ok && (
            <div className="rounded border border-destructive/40 bg-destructive/10 px-3 py-2 text-xs text-destructive">
              {result.error}
            </div>
          )}
        </div>
        <DialogFooter>
          <Button variant="outline" onClick={onClose}>
            Close
          </Button>
          <Button
            onClick={async () => {
              const r = await indexes.lookup(indexName, value);
              if (r.ok) setResult({ ok: true, keys: r.keys });
              else setResult({ ok: false, error: r.error ?? "Lookup failed" });
            }}
          >
            <Search className="size-3.5" />
            Look up
          </Button>
        </DialogFooter>
      </DialogContent>
    </Dialog>
  );
}
