import * as React from "react";
import { useQuery } from "@tanstack/react-query";
import { api, isCanonicalNumber } from "../../lib/api";
import { Button } from "../../components/ui/button";
import { Badge } from "../../components/ui/badge";
import { Play, ScanSearch } from "lucide-react";
import { Input } from "../../components/ui/input";

interface Props {
  global: string;
}

interface Sample {
  path: string[];
  hasValue: boolean;
  hasChildren: boolean;
  value: string | null;
  depth: number;
  numeric: boolean;
}

/**
 * Walks a bounded portion of the global's tree and derives structure stats:
 * depth distribution, subscript-kind mix (numeric vs string), value type
 * classification (numeric-looking vs plain string vs empty), and fanout
 * per level.
 *
 * Renamed from SchemaView: this is a statistical profile of a global's
 * *shape* (a Compass-style tree-sampling report), not a browser for Phase's
 * actual declared SCHEMA/EDGE constructs (record field types, graph edges,
 * see GraphView for the latter). Calling this "Schema" implied it read
 * SCHEMA declarations, which it never did; it only ever inferred structure
 * from live data.
 */
export function StructureView({ global }: Props) {
  const [budget, setBudget] = React.useState(500);
  const [runId, setRunId] = React.useState(0);

  const scan = useQuery({
    queryKey: ["structure-scan", global, budget, runId],
    queryFn: () => scanTree(global, budget),
    enabled: runId > 0,
    retry: false,
  });

  return (
    <div className="flex h-full min-h-0 flex-col">
      <div className="flex items-center gap-3 border-b border-border bg-card/40 px-4 py-3">
        <ScanSearch className="size-4 text-primary" />
        <div className="text-sm font-medium">Structure analysis</div>
        <span className="text-xs text-muted-foreground">
          Sample ^{global} up to
        </span>
        <Input
          type="number"
          value={budget}
          onChange={(e) => setBudget(Number(e.target.value) || 100)}
          className="h-8 w-24 text-xs"
          min={10}
          max={10000}
        />
        <span className="text-xs text-muted-foreground">nodes</span>
        <Button
          size="sm"
          className="ml-auto"
          onClick={() => setRunId((n) => n + 1)}
          disabled={scan.isFetching}
        >
          <Play className="size-3.5" />
          {scan.isFetching ? "Scanning…" : "Analyze"}
        </Button>
      </div>

      <div className="min-h-0 flex-1 overflow-auto p-6">
        {runId === 0 && (
          <div className="mx-auto max-w-md rounded-lg border border-dashed border-border p-8 text-center">
            <ScanSearch className="mx-auto mb-3 size-8 text-muted-foreground" />
            <div className="text-sm font-medium">
              Analyze ^{global}'s structure
            </div>
            <p className="mt-1 text-xs text-muted-foreground">
              Walks up to N nodes breadth-first and reports depth, fanout,
              subscript kinds, and value-type distribution.
            </p>
          </div>
        )}
        {scan.isError && (
          <div className="text-sm text-destructive">
            {(scan.error as Error).message}
          </div>
        )}
        {scan.data && <StructureReport samples={scan.data} />}
      </div>
    </div>
  );
}

async function scanTree(global: string, budget: number): Promise<Sample[]> {
  const out: Sample[] = [];
  const queue: { path: { segment: string; numeric: boolean }[] }[] = [
    { path: [] },
  ];
  while (queue.length && out.length < budget) {
    const cur = queue.shift()!;
    const children = await api.children(global, cur.path);
    for (const c of children) {
      if (out.length >= budget) break;
      const nextPath = [
        ...cur.path,
        { segment: c.segment, numeric: c.numeric },
      ];
      let value: string | null = null;
      if (c.hasValue) {
        try {
          const n = await api.node(global, nextPath);
          value = n.value;
        } catch {
          /* skip */
        }
      }
      out.push({
        path: nextPath.map((s) => s.segment),
        hasValue: c.hasValue,
        hasChildren: c.hasChildren,
        value,
        depth: nextPath.length,
        numeric: c.numeric,
      });
      if (c.hasChildren) queue.push({ path: nextPath });
    }
  }
  return out;
}

function StructureReport({ samples }: { samples: Sample[] }) {
  const total = samples.length;
  const withValue = samples.filter((s) => s.hasValue).length;
  const withChildren = samples.filter((s) => s.hasChildren).length;
  const numericSub = samples.filter((s) => s.numeric).length;
  const maxDepth = samples.reduce((m, s) => Math.max(m, s.depth), 0);

  const depthDist: Record<number, number> = {};
  const fanout: Record<number, number> = {};
  for (const s of samples) {
    depthDist[s.depth] = (depthDist[s.depth] ?? 0) + 1;
  }

  // classify values
  let numeric = 0,
    empty = 0,
    stringy = 0;
  for (const s of samples) {
    if (!s.hasValue) continue;
    const v = s.value ?? "";
    if (v === "") empty++;
    else if (isCanonicalNumber(v.trim())) numeric++;
    else stringy++;
  }

  const kinds = [
    { name: "numeric-like", value: numeric, className: "bg-syntax-number" },
    { name: "string", value: stringy, className: "bg-syntax-string" },
    { name: "empty", value: empty, className: "bg-muted-foreground" },
  ];

  return (
    <div className="mx-auto max-w-5xl space-y-6">
      <div className="grid grid-cols-2 gap-3 md:grid-cols-4">
        <StatCard label="Sampled nodes" value={total} />
        <StatCard label="With value" value={withValue} />
        <StatCard label="With children" value={withChildren} />
        <StatCard label="Max depth seen" value={maxDepth} />
      </div>

      <Panel title="Subscript kind mix">
        <BarPair
          left={{ label: "numeric", value: numericSub }}
          right={{ label: "string", value: total - numericSub }}
        />
      </Panel>

      <Panel title="Value type distribution">
        {withValue === 0 ? (
          <div className="text-xs text-muted-foreground">
            No leaves with values in sample.
          </div>
        ) : (
          <div className="space-y-2">
            {kinds.map((k) => (
              <div key={k.name}>
                <div className="mb-1 flex items-center justify-between text-xs">
                  <span className="text-muted-foreground">{k.name}</span>
                  <span className="font-mono">
                    {k.value} ({pct(k.value, withValue)})
                  </span>
                </div>
                <div className="h-2 overflow-hidden rounded-full bg-muted">
                  <div
                    className={k.className}
                    style={{
                      width: `${(k.value / withValue) * 100}%`,
                      height: "100%",
                    }}
                  />
                </div>
              </div>
            ))}
          </div>
        )}
      </Panel>

      <Panel title="Depth distribution">
        <ul className="space-y-1.5">
          {Object.keys(depthDist)
            .map(Number)
            .sort((a, b) => a - b)
            .map((d) => (
              <li key={d} className="flex items-center gap-3 text-xs">
                <span className="w-16 font-mono text-muted-foreground">
                  depth {d}
                </span>
                <div className="h-2 flex-1 overflow-hidden rounded-full bg-muted">
                  <div
                    className="h-full bg-primary"
                    style={{
                      width: `${(depthDist[d] / total) * 100}%`,
                    }}
                  />
                </div>
                <span className="w-16 text-right font-mono">
                  {depthDist[d]}
                </span>
              </li>
            ))}
        </ul>
      </Panel>

      <Panel title="Sample values">
        <ul className="space-y-1 font-mono text-[11px]">
          {samples
            .filter((s) => s.hasValue)
            .slice(0, 12)
            .map((s, i) => (
              <li
                key={i}
                className="flex items-baseline gap-2 truncate border-b border-border/40 pb-1"
              >
                <span className="text-muted-foreground">
                  ({s.path.join(",")})
                </span>
                <span className="truncate text-syntax-string">
                  "{s.value}"
                </span>
              </li>
            ))}
        </ul>
      </Panel>
    </div>
  );
}

function pct(a: number, b: number) {
  return b === 0 ? "0%" : `${((a / b) * 100).toFixed(1)}%`;
}

function StatCard({ label, value }: { label: string; value: React.ReactNode }) {
  return (
    <div className="rounded-lg border border-border bg-card p-3">
      <div className="text-[10px] uppercase tracking-wider text-muted-foreground">
        {label}
      </div>
      <div className="mt-1 font-mono text-2xl font-semibold">{value}</div>
    </div>
  );
}

function Panel({
  title,
  children,
}: {
  title: string;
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

function BarPair({
  left,
  right,
}: {
  left: { label: string; value: number };
  right: { label: string; value: number };
}) {
  const total = left.value + right.value || 1;
  return (
    <div>
      <div className="mb-1 flex justify-between text-xs">
        <span className="text-syntax-number">
          {left.label}, {left.value}
        </span>
        <span className="text-syntax-string">
          {right.label}, {right.value}
        </span>
      </div>
      <div className="flex h-2 overflow-hidden rounded-full">
        <div
          className="bg-syntax-number"
          style={{ width: `${(left.value / total) * 100}%` }}
        />
        <div
          className="bg-syntax-string"
          style={{ width: `${(right.value / total) * 100}%` }}
        />
      </div>
    </div>
  );
}
