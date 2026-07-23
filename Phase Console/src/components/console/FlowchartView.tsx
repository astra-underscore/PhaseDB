import * as React from "react";
import {
  type FlowDiagram,
  type FlowNode,
  type FlowEdge,
  type FlowEdgeKind,
  type FlowPoint,
  type NodeId,
  type JoinClause,
  compileFlowchart,
  validateFlowchart,
  terminalNodesOfLoopBodies,
  defaultFromAnchor,
  defaultToAnchor,
} from "../../lib/flowchart";
import { Button } from "../../components/ui/button";
import { Input } from "../../components/ui/input";
import { Badge } from "../../components/ui/badge";
import { api } from "../../lib/api";
import { toast } from "sonner";
import { cn } from "../../lib/utils";
import {
  Play,
  Square,
  FileText,
  GitBranch,
  Repeat,
  PhoneCall,
  Waypoints as PathIcon,
  Trash2,
  Link2,
  AlertTriangle,
  Copy,
  ListTree,
  FlagTriangleRight,
  Plus,
} from "lucide-react";

/**
 * Flowchart tab: a CASE-style visual editor for writing Phase source by
 * building a node/edge diagram, in the spirit of IEW's COBOL diagramming
 * — scoped to Start/End/Statement/Decision/Loop/TagCall/PathQuery nodes.
 * This is a node/edge graph (rolled back from a Scratch-style nested
 * block tree, which had a hard-to-reproduce data-loss bug around
 * mid-sequence drag-and-drop insertion — going back to this known-shaped
 * model was the safer path than continuing to chase an intermittent bug).
 *
 * Diagram -> source is fully live: every edit recompiles immediately via
 * compileFlowchart. This view does NOT offer "parse existing source back
 * into a diagram" — see lib/flowchart.ts's doc for why.
 */
export function FlowchartView() {
  const [diagram, setDiagram] = React.useState<FlowDiagram>(() => ({
    nodes: [{ id: "start", kind: "start", pos: { x: 60, y: 40 } }],
    edges: [],
  }));
  const [selected, setSelected] = React.useState<NodeId | null>(null);
  const [linking, setLinking] = React.useState<{ from: NodeId; kind: FlowEdgeKind; clauseId?: string; fromOffset?: number } | null>(null);
  const [runResult, setRunResult] = React.useState<{ ok: boolean; output: string | null; error: string | null } | null>(null);
  const [running, setRunning] = React.useState(false);

  const compiled = React.useMemo(() => compileFlowchart(diagram), [diagram]);
  const issues = React.useMemo(() => validateFlowchart(diagram), [diagram]);

  function addNode(kind: FlowNode["kind"]) {
    const id = `${kind}_${Math.random().toString(36).slice(2, 8)}`;
    const pos = { x: 240 + Math.random() * 60, y: 80 + diagram.nodes.length * 70 };
    let node: FlowNode;
    switch (kind) {
      case "start":
        return;
      case "end":
        node = { id, kind: "end", pos };
        break;
      case "statement":
        node = { id, kind: "statement", pos, code: "" };
        break;
      case "decision":
        node = { id, kind: "decision", pos, condition: "" };
        break;
      case "loop":
        node = { id, kind: "loop", pos, varName: "", collection: "", joins: [] };
        break;
      case "tagcall":
        node = { id, kind: "tagcall", pos, form: "do", target: "", args: [] };
        break;
      case "pathquery":
        node = { id, kind: "pathquery", pos, resultVar: "", shortest: false, graphRef: "", dst: "", undirected: false, limit: "" };
        break;
      case "evaluate":
        node = { id, kind: "evaluate", pos, subjects: "", clauses: [], hasOther: false };
        break;
      case "signal":
        node = { id, kind: "signal", pos, name: "", fields: "" };
        break;
    }
    setDiagram((d) => ({ ...d, nodes: [...d.nodes, node] }));
    setSelected(id);
  }

  function updateNode(id: NodeId, patch: Partial<FlowNode>) {
    setDiagram((d) => ({ ...d, nodes: d.nodes.map((n) => (n.id === id ? ({ ...n, ...patch } as FlowNode) : n)) }));
  }

  function moveNode(id: NodeId, pos: FlowPoint) {
    setDiagram((d) => ({ ...d, nodes: d.nodes.map((n) => (n.id === id ? { ...n, pos } : n)) }));
  }

  function deleteNode(id: NodeId) {
    if (id === "start") {
      toast.error("Can't delete the Start node.");
      return;
    }
    setDiagram((d) => ({
      nodes: d.nodes.filter((n) => n.id !== id),
      edges: d.edges.filter((e) => e.from !== id && e.to !== id),
    }));
    if (selected === id) setSelected(null);
  }

  function deleteEdge(id: string) {
    setDiagram((d) => ({ ...d, edges: d.edges.filter((e) => e.id !== id) }));
  }

  function updateEdgeWaypoints(id: string, waypoints: FlowPoint[]) {
    setDiagram((d) => ({ ...d, edges: d.edges.map((e) => (e.id === id ? { ...e, waypoints } : e)) }));
  }

  function updateEdgeAnchor(id: string, end: "from" | "to", anchor: { side: "top" | "bottom" | "left" | "right"; offset: number }) {
    setDiagram((d) => ({
      ...d,
      edges: d.edges.map((e) => (e.id === id ? { ...e, [end === "from" ? "fromAnchor" : "toAnchor"]: anchor } : e)),
    }));
  }

  function handlePortClick(from: NodeId, kind: FlowEdgeKind, clauseId?: string, fromOffset?: number) {
    setLinking({ from, kind, clauseId, fromOffset });
  }

  function handleNodeClickForLink(to: NodeId) {
    if (!linking) return;
    if (linking.from === to && linking.kind !== "loopBack") {
      setLinking(null);
      return;
    }
    setDiagram((d) => ({
      ...d,
      edges: [
        // For an ordinary port, only one edge of that kind may exist from
        // this node — replacing a prior one is correct. For a "clause"
        // port specifically, each clause has its OWN edge distinguished
        // by clauseId, so the replace-filter must also match clauseId, or
        // connecting clause A's body would wrongly delete clause B's.
        ...d.edges.filter(
          (e) =>
            !(
              e.from === linking.from &&
              e.kind === linking.kind &&
              (linking.kind !== "clause" || e.clauseId === linking.clauseId)
            ),
        ),
        {
          id: `${linking.from}-${linking.kind}-${linking.clauseId ?? ""}-${to}-${Date.now()}`,
          from: linking.from,
          to,
          kind: linking.kind,
          waypoints: [],
          // Use the actual port's own horizontal position as the initial
          // anchor offset when known (e.g. each WHEN clause's own port on
          // an Evaluate node) rather than always defaulting to dead-center
          // — otherwise every clause edge would start stacked on top of
          // each other at offset 0.5 regardless of which port was
          // actually clicked, and the user would have to manually drag
          // each one apart before the diagram was even readable.
          fromAnchor: linking.fromOffset !== undefined ? { side: "bottom", offset: linking.fromOffset } : defaultFromAnchor(linking.kind),
          toAnchor: defaultToAnchor(linking.kind),
          clauseId: linking.clauseId,
        },
      ],
    }));
    setLinking(null);
  }

  async function runDiagram() {
    if (!compiled.ok) {
      toast.error("Fix compile errors before running.");
      return;
    }
    setRunning(true);
    setRunResult(null);
    try {
      const res = await api.command(compiled.source);
      setRunResult({ ok: res.ok, output: res.output, error: res.error });
      if (res.ok) toast.success("Ran successfully");
      else toast.error(res.error ?? "Run failed");
    } catch (e) {
      setRunResult({ ok: false, output: null, error: (e as Error).message });
    } finally {
      setRunning(false);
    }
  }

  const selectedNode = diagram.nodes.find((n) => n.id === selected) ?? null;

  return (
    <div className="flex h-full min-h-0 flex-col">
      <div className="flex flex-wrap items-center gap-2 border-b border-border bg-card/40 px-4 py-3">
        <GitBranch className="size-4 text-primary" />
        <div className="text-sm font-medium">Flowchart editor</div>
        <Badge variant="outline" className="text-[10px]">
          diagram → code
        </Badge>
        <div className="ml-auto flex items-center gap-1.5">
          <PaletteButton icon={Square} label="End" onClick={() => addNode("end")} />
          <PaletteButton icon={FileText} label="Statement" onClick={() => addNode("statement")} />
          <PaletteButton icon={GitBranch} label="Decision" onClick={() => addNode("decision")} />
          <PaletteButton icon={Repeat} label="Loop" onClick={() => addNode("loop")} />
          <PaletteButton icon={PhoneCall} label="Tag call" onClick={() => addNode("tagcall")} />
          <PaletteButton icon={PathIcon} label="Path query" onClick={() => addNode("pathquery")} />
          <PaletteButton icon={ListTree} label="Evaluate" onClick={() => addNode("evaluate")} />
          <PaletteButton icon={FlagTriangleRight} label="Signal" onClick={() => addNode("signal")} />
          <Button size="sm" className="ml-2" onClick={runDiagram} disabled={running || !compiled.ok}>
            <Play className="size-3.5" />
            {running ? "Running…" : "Run"}
          </Button>
        </div>
      </div>

      <div className="flex min-h-0 flex-1">
        <div className="min-w-0 flex-1 overflow-auto">
          <FlowchartCanvas
            diagram={diagram}
            selected={selected}
            linking={linking}
            onSelect={setSelected}
            onMove={moveNode}
            onPortClick={handlePortClick}
            onNodeClickForLink={handleNodeClickForLink}
            onDeleteEdge={deleteEdge}
            onUpdateEdgeWaypoints={updateEdgeWaypoints}
            onUpdateEdgeAnchor={updateEdgeAnchor}
          />
        </div>

        <div className="flex w-96 shrink-0 flex-col border-l border-border">
          <div className="min-h-0 flex-1 overflow-auto p-4">
            {selectedNode ? (
              <NodeInspector node={selectedNode} onChange={(patch) => updateNode(selectedNode.id, patch)} onDelete={() => deleteNode(selectedNode.id)} />
            ) : (
              <div className="text-xs text-muted-foreground">
                Select a node to edit it, or use the toolbar above to add one.
                Click a node's colored port dot, then click another node, to
                connect them. Any body node can also connect back to a Loop
                node via its "loop" port to visually close the loop — this
                is purely visual, FOR EACH...DO already repeats
                automatically without it.
              </div>
            )}
            {issues.length > 0 && (
              <div className="mt-4 space-y-1.5">
                {issues.map((iss, i) => (
                  <div key={i} className="flex items-start gap-1.5 rounded border border-destructive/40 bg-destructive/10 px-2 py-1.5 text-[11px] text-destructive">
                    <AlertTriangle className="mt-0.5 size-3 shrink-0" />
                    <span>{iss.message}</span>
                  </div>
                ))}
              </div>
            )}
          </div>

          <div className="border-t border-border p-4">
            <div className="mb-2 flex items-center justify-between">
              <div className="text-[10px] font-semibold uppercase tracking-wider text-muted-foreground">Compiled Phase source</div>
              {compiled.ok && (
                <button
                  className="text-muted-foreground hover:text-foreground"
                  onClick={() => {
                    navigator.clipboard.writeText(compiled.source);
                    toast.success("Copied");
                  }}
                >
                  <Copy className="size-3" />
                </button>
              )}
            </div>
            {compiled.ok ? (
              <pre className="max-h-40 overflow-auto rounded-md border border-border bg-code-bg p-2 font-mono text-[11px]">{compiled.source || "(empty diagram)"}</pre>
            ) : (
              <div className="rounded border border-destructive/40 bg-destructive/10 px-2 py-1.5 text-[11px] text-destructive">{compiled.error}</div>
            )}
            {runResult && (
              <div className="mt-2">
                <div className="mb-1 text-[10px] font-semibold uppercase tracking-wider text-muted-foreground">Result</div>
                {runResult.ok ? (
                  <pre className="max-h-32 overflow-auto rounded-md border border-border bg-code-bg p-2 font-mono text-[11px]">{runResult.output || "(no output)"}</pre>
                ) : (
                  <div className="rounded border border-destructive/40 bg-destructive/10 px-2 py-1.5 text-[11px] text-destructive">{runResult.error}</div>
                )}
              </div>
            )}
          </div>
        </div>
      </div>
    </div>
  );
}

function PaletteButton({ icon: Icon, label, onClick }: { icon: React.ComponentType<{ className?: string }>; label: string; onClick: () => void }) {
  return (
    <Button size="sm" variant="outline" onClick={onClick}>
      <Icon className="size-3.5" />
      {label}
    </Button>
  );
}

function NodeInspector({ node, onChange, onDelete }: { node: FlowNode; onChange: (patch: Partial<FlowNode>) => void; onDelete: () => void }) {
  return (
    <div>
      <div className="mb-3 flex items-center justify-between">
        <div className="text-xs font-semibold uppercase tracking-wider text-muted-foreground">{node.kind}</div>
        {node.kind !== "start" && (
          <button className="text-muted-foreground hover:text-destructive" onClick={onDelete}>
            <Trash2 className="size-3.5" />
          </button>
        )}
      </div>

      {node.kind === "statement" && (
        <Field label="Phase source for this line">
          <textarea
            value={node.code}
            onChange={(e) => onChange({ code: e.target.value } as Partial<FlowNode>)}
            placeholder="SET total=total+amount"
            className="h-20 w-full rounded-md border border-border bg-background p-2 font-mono text-xs"
          />
        </Field>
      )}

      {node.kind === "decision" && (
        <Field label="Condition">
          <Input value={node.condition} onChange={(e) => onChange({ condition: e.target.value } as Partial<FlowNode>)} placeholder="total>1000" className="font-mono text-xs" />
        </Field>
      )}

      {node.kind === "loop" && <LoopInspector node={node} onChange={onChange} />}

      {node.kind === "tagcall" && (
        <>
          <Field label="Form">
            <div className="flex gap-2">
              <Button size="sm" variant={node.form === "do" ? "default" : "outline"} onClick={() => onChange({ form: "do" } as Partial<FlowNode>)}>
                DO
              </Button>
              <Button size="sm" variant={node.form === "call" ? "default" : "outline"} onClick={() => onChange({ form: "call" } as Partial<FlowNode>)}>
                CALL
              </Button>
            </div>
          </Field>
          <Field label="Target tag">
            <Input value={node.target} onChange={(e) => onChange({ target: e.target.value } as Partial<FlowNode>)} placeholder="tag or tag^ROUTINE" className="font-mono text-xs" />
          </Field>
          <Field label="Arguments (one per line)">
            <textarea
              value={node.args.join("\n")}
              onChange={(e) => onChange({ args: e.target.value.split("\n").filter((s) => s.trim().length > 0) } as Partial<FlowNode>)}
              placeholder={'x\n&y\n"literal"'}
              className="h-16 w-full rounded-md border border-border bg-background p-2 font-mono text-xs"
            />
          </Field>
        </>
      )}

      {node.kind === "pathquery" && (
        <>
          <Field label="Result variable">
            <Input value={node.resultVar} onChange={(e) => onChange({ resultVar: e.target.value } as Partial<FlowNode>)} placeholder="route" className="font-mono text-xs" />
          </Field>
          <Field label="Mode">
            <div className="flex gap-2">
              <Button size="sm" variant={!node.shortest ? "default" : "outline"} onClick={() => onChange({ shortest: false } as Partial<FlowNode>)}>
                PATH (BFS)
              </Button>
              <Button size="sm" variant={node.shortest ? "default" : "outline"} onClick={() => onChange({ shortest: true } as Partial<FlowNode>)}>
                SHORTEST
              </Button>
            </div>
          </Field>
          <Field label="Graph reference (with source vertex)">
            <Input value={node.graphRef} onChange={(e) => onChange({ graphRef: e.target.value } as Partial<FlowNode>)} placeholder='^ORGCHART("reporting",src)' className="font-mono text-xs" />
          </Field>
          <Field label="Destination">
            <Input value={node.dst} onChange={(e) => onChange({ dst: e.target.value } as Partial<FlowNode>)} placeholder="dst" className="font-mono text-xs" />
          </Field>
          <label className="mb-3 flex items-center gap-1.5 text-xs text-muted-foreground">
            <input type="checkbox" checked={node.undirected} onChange={(e) => onChange({ undirected: e.target.checked } as Partial<FlowNode>)} />
            Undirected
          </label>
          <Field label="Limit (optional)">
            <Input value={node.limit} onChange={(e) => onChange({ limit: e.target.value } as Partial<FlowNode>)} placeholder="500" className="font-mono text-xs" />
          </Field>
        </>
      )}

      {node.kind === "signal" && (
        <>
          <Field label="Condition name (no brackets — added automatically)">
            <Input value={node.name} onChange={(e) => onChange({ name: e.target.value } as Partial<FlowNode>)} placeholder="CONFLICT" className="font-mono text-xs" />
          </Field>
          <Field label="Fields (one per line, as 'field: expr')">
            <textarea
              value={node.fields}
              onChange={(e) => onChange({ fields: e.target.value } as Partial<FlowNode>)}
              placeholder={"orderId: order\nreason: \"stale write\""}
              className="h-20 w-full rounded-md border border-border bg-background p-2 font-mono text-xs"
            />
          </Field>
        </>
      )}

      {node.kind === "evaluate" && <EvaluateInspector node={node} onChange={onChange} />}

      {(node.kind === "start" || node.kind === "end") && (
        <p className="text-xs text-muted-foreground">
          {node.kind === "start" ? "Every diagram has exactly one Start node — connect its port to the first real step." : "Marks a routine exit point. Nothing to configure."}
        </p>
      )}
    </div>
  );
}

function EvaluateInspector({ node, onChange }: { node: Extract<FlowNode, { kind: "evaluate" }>; onChange: (patch: Partial<FlowNode>) => void }) {
  function updateClause(i: number, patch: Partial<EvaluateClause>) {
    const next = node.clauses.slice();
    next[i] = { ...next[i], ...patch };
    onChange({ clauses: next } as Partial<FlowNode>);
  }
  function addClause() {
    const id = `clause_${Date.now().toString(36)}_${Math.random().toString(36).slice(2, 6)}`;
    onChange({ clauses: [...node.clauses, { id, test: "", guard: "" }] } as Partial<FlowNode>);
  }
  function removeClause(i: number) {
    onChange({ clauses: node.clauses.filter((_, idx) => idx !== i) } as Partial<FlowNode>);
  }

  return (
    <>
      <Field label="Subject(s) — real Phase syntax, e.g. 'status' or 'status ALSO region'">
        <Input value={node.subjects} onChange={(e) => onChange({ subjects: e.target.value } as Partial<FlowNode>)} placeholder="status" className="font-mono text-xs" />
      </Field>
      <div className="mt-3">
        <div className="mb-1.5 flex items-center justify-between">
          <span className="text-[10px] uppercase tracking-wider text-muted-foreground">WHEN clauses</span>
          <Button size="sm" variant="outline" onClick={addClause}>
            <Plus className="size-3" />
            Add
          </Button>
        </div>
        {node.clauses.map((c, i) => (
          <div key={c.id} className="mb-2 space-y-1.5 rounded-md border border-border p-2">
            <div className="flex items-center gap-1.5">
              <Input
                value={c.test}
                onChange={(e) => updateClause(i, { test: e.target.value })}
                placeholder="5, > 500, or ANY"
                className="font-mono text-xs"
              />
              <button className="text-muted-foreground hover:text-destructive" onClick={() => removeClause(i)}>
                <Trash2 className="size-3.5" />
              </button>
            </div>
            <Input value={c.guard} onChange={(e) => updateClause(i, { guard: e.target.value })} placeholder="WHERE guard (optional)" className="font-mono text-xs" />
            <p className="text-[10px] text-muted-foreground">Connect this clause's own port on the node to its body.</p>
          </div>
        ))}
        <label className="mt-2 flex items-center gap-1.5 text-xs text-muted-foreground">
          <input type="checkbox" checked={node.hasOther} onChange={(e) => onChange({ hasOther: e.target.checked } as Partial<FlowNode>)} />
          Include WHEN OTHER (catch-all)
        </label>
      </div>
    </>
  );
}

function LoopInspector({ node, onChange }: { node: Extract<FlowNode, { kind: "loop" }>; onChange: (patch: Partial<FlowNode>) => void }) {
  function updateJoin(i: number, patch: Partial<JoinClause>) {
    const next = node.joins.slice();
    next[i] = { ...next[i], ...patch };
    onChange({ joins: next } as Partial<FlowNode>);
  }
  function addJoin() {
    onChange({ joins: [...node.joins, { varName: "", fromExpr: "", outer: false }] } as Partial<FlowNode>);
  }
  function removeJoin(i: number) {
    onChange({ joins: node.joins.filter((_, idx) => idx !== i) } as Partial<FlowNode>);
  }

  return (
    <>
      <Field label="Loop variable">
        <Input value={node.varName} onChange={(e) => onChange({ varName: e.target.value } as Partial<FlowNode>)} placeholder="order" className="font-mono text-xs" />
      </Field>
      <Field label="Collection">
        <Input value={node.collection} onChange={(e) => onChange({ collection: e.target.value } as Partial<FlowNode>)} placeholder="^ORDERS" className="font-mono text-xs" />
      </Field>
      <div className="mt-3">
        <div className="mb-1.5 flex items-center justify-between">
          <span className="text-[10px] uppercase tracking-wider text-muted-foreground">JOIN clauses</span>
          <Button size="sm" variant="outline" onClick={addJoin}>
            <Link2 className="size-3" />
            Add
          </Button>
        </div>
        {node.joins.map((j, i) => (
          <div key={i} className="mb-2 space-y-1.5 rounded-md border border-border p-2">
            <div className="flex items-center gap-1.5">
              <Input value={j.varName} onChange={(e) => updateJoin(i, { varName: e.target.value })} placeholder="customer" className="font-mono text-xs" />
              <button className="text-muted-foreground hover:text-destructive" onClick={() => removeJoin(i)}>
                <Trash2 className="size-3.5" />
              </button>
            </div>
            <Input value={j.fromExpr} onChange={(e) => updateJoin(i, { fromExpr: e.target.value })} placeholder='^CUSTOMERS(^ORDERS(order,"CUSTOMER"))' className="font-mono text-xs" />
            <label className="flex items-center gap-1.5 text-[11px] text-muted-foreground">
              <input type="checkbox" checked={j.outer} onChange={(e) => updateJoin(i, { outer: e.target.checked })} />
              OUTER (keep row when join misses)
            </label>
          </div>
        ))}
      </div>
    </>
  );
}

function Field({ label, children }: { label: string; children: React.ReactNode }) {
  return (
    <div className="mb-3">
      <label className="text-[10px] uppercase tracking-wider text-muted-foreground">{label}</label>
      <div className="mt-1">{children}</div>
    </div>
  );
}

const NODE_W = 160;
const NODE_H = 56;
const GRID_SIZE = 20;

/** Resolve an Anchor (side + offset along that side) against a node's actual rectangle into a real (x,y) point. */
function anchorPoint(node: FlowNode, anchor: { side: "top" | "bottom" | "left" | "right"; offset: number }): FlowPoint {
  const { x, y } = node.pos;
  const o = Math.max(0, Math.min(1, anchor.offset));
  switch (anchor.side) {
    case "top":
      return { x: x + NODE_W * o, y };
    case "bottom":
      return { x: x + NODE_W * o, y: y + NODE_H };
    case "left":
      return { x, y: y + NODE_H * o };
    case "right":
      return { x: x + NODE_W, y: y + NODE_H * o };
  }
}

/** Inverse of anchorPoint: given a point near a node, find the closest perimeter side + offset to snap an anchor to while dragging it. */
function pointToAnchor(node: FlowNode, p: FlowPoint): { side: "top" | "bottom" | "left" | "right"; offset: number } {
  const { x, y } = node.pos;
  const localX = p.x - x;
  const localY = p.y - y;
  // Distance to each of the four sides (clamped to the segment, not the infinite line).
  const distTop = Math.abs(localY);
  const distBottom = Math.abs(localY - NODE_H);
  const distLeft = Math.abs(localX);
  const distRight = Math.abs(localX - NODE_W);
  const min = Math.min(distTop, distBottom, distLeft, distRight);
  if (min === distTop) return { side: "top", offset: clamp01(localX / NODE_W) };
  if (min === distBottom) return { side: "bottom", offset: clamp01(localX / NODE_W) };
  if (min === distLeft) return { side: "left", offset: clamp01(localY / NODE_H) };
  return { side: "right", offset: clamp01(localY / NODE_H) };
}

function clamp01(v: number): number {
  return Math.max(0, Math.min(1, v));
}

function nodeLabel(n: FlowNode): string {
  switch (n.kind) {
    case "start":
      return "Start";
    case "end":
      return "End";
    case "statement":
      return n.code.trim() || "(empty statement)";
    case "decision":
      return n.condition.trim() ? `IF ${n.condition}` : "(no condition)";
    case "loop": {
      if (!n.varName || !n.collection) return "(loop)";
      const joinText = n.joins
        .filter((j) => j.varName.trim() && j.fromExpr.trim())
        .map((j) => ` JOIN ${j.varName} FROM ${j.fromExpr}${j.outer ? " OUTER" : ""}`)
        .join("");
      return `FOR EACH ${n.varName} IN ${n.collection}${joinText}`;
    }
    case "tagcall":
      return n.target.trim() ? `${n.form.toUpperCase()} ${n.target}` : "(tag call)";
    case "pathquery":
      return n.resultVar.trim() ? `${n.shortest ? "SHORTEST" : "PATH"} → ${n.resultVar}` : "(path query)";
    case "signal":
      return n.name.trim() ? `SIGNAL <${n.name}>` : "(signal)";
    case "evaluate":
      return n.subjects.trim() ? `EVALUATE ${n.subjects}` : "(evaluate)";
  }
}

/** Line stroke color — deliberately subtle so the diagram's structure (branch color-coding) reads at a glance without every line screaming for attention. */
const EDGE_LINE_COLOR: Record<FlowEdgeKind, string> = {
  next: "text-muted-foreground",
  true: "text-success",
  false: "text-destructive",
  body: "text-primary",
  loopExit: "text-muted-foreground",
  loopBack: "text-primary",
  clause: "text-primary",
  clauseOther: "text-muted-foreground",
};

/** Label text color — always a real, readable-in-both-themes token. Using the same subtle tone as the line itself (e.g. `text-border`, meant for hairline separators, not text) was the actual cause of "faint in dark mode": that color is barely visible as a stroke and nearly invisible as text, on top of the earlier missing-fill bug. */
const EDGE_LABEL_COLOR: Record<FlowEdgeKind, string> = {
  next: "text-foreground",
  true: "text-success",
  false: "text-destructive",
  body: "text-primary",
  loopExit: "text-foreground",
  loopBack: "text-primary",
  clause: "text-primary",
  clauseOther: "text-foreground",
};

function FlowchartCanvas({
  diagram,
  selected,
  linking,
  onSelect,
  onMove,
  onPortClick,
  onNodeClickForLink,
  onDeleteEdge,
  onUpdateEdgeWaypoints,
  onUpdateEdgeAnchor,
}: {
  diagram: FlowDiagram;
  selected: NodeId | null;
  linking: { from: NodeId; kind: FlowEdgeKind } | null;
  onSelect: (id: NodeId) => void;
  onMove: (id: NodeId, pos: FlowPoint) => void;
  onPortClick: (from: NodeId, kind: FlowEdgeKind, clauseId?: string, fromOffset?: number) => void;
  onNodeClickForLink: (to: NodeId) => void;
  onDeleteEdge: (id: string) => void;
  onUpdateEdgeWaypoints: (id: string, waypoints: FlowPoint[]) => void;
  onUpdateEdgeAnchor: (id: string, end: "from" | "to", anchor: { side: "top" | "bottom" | "left" | "right"; offset: number }) => void;
}) {
  const byId = new Map(diagram.nodes.map((n) => [n.id, n]));
  const loopBodyTerminals = React.useMemo(() => terminalNodesOfLoopBodies(diagram), [diagram]);
  const dragRef = React.useRef<{ id: NodeId; offsetX: number; offsetY: number } | null>(null);
  const waypointDragRef = React.useRef<{ edgeId: string; index: number } | null>(null);
  const anchorDragRef = React.useRef<{ edgeId: string; end: "from" | "to" } | null>(null);
  const svgRef = React.useRef<SVGSVGElement>(null);

  function toSvgPoint(clientX: number, clientY: number) {
    const svg = svgRef.current;
    if (!svg) return { x: clientX, y: clientY };
    const rect = svg.getBoundingClientRect();
    return { x: clientX - rect.left, y: clientY - rect.top };
  }

  function snap(v: number) {
    return Math.round(v / GRID_SIZE) * GRID_SIZE;
  }

  function onNodePointerDown(e: React.PointerEvent, n: FlowNode) {
    e.stopPropagation();
    if (linking) {
      onNodeClickForLink(n.id);
      return;
    }
    onSelect(n.id);
    const p = toSvgPoint(e.clientX, e.clientY);
    dragRef.current = { id: n.id, offsetX: p.x - n.pos.x, offsetY: p.y - n.pos.y };
  }

  function onWaypointPointerDown(e: React.PointerEvent, edgeId: string, index: number, edge: FlowEdge) {
    e.stopPropagation();
    if (index === -1) {
      const p = toSvgPoint(e.clientX, e.clientY);
      const nextWaypoints = [...edge.waypoints, p];
      onUpdateEdgeWaypoints(edgeId, nextWaypoints);
      waypointDragRef.current = { edgeId, index: nextWaypoints.length - 1 };
    } else {
      waypointDragRef.current = { edgeId, index };
    }
  }

  function onAnchorPointerDown(e: React.PointerEvent, edgeId: string, end: "from" | "to") {
    e.stopPropagation();
    anchorDragRef.current = { edgeId, end };
  }

  function onPointerMove(e: React.PointerEvent) {
    if (anchorDragRef.current) {
      const { edgeId, end } = anchorDragRef.current;
      const edge = diagram.edges.find((ed) => ed.id === edgeId);
      if (!edge) return;
      const targetNode = byId.get(end === "from" ? edge.from : edge.to);
      if (!targetNode) return;
      const p = toSvgPoint(e.clientX, e.clientY);
      onUpdateEdgeAnchor(edgeId, end, pointToAnchor(targetNode, p));
      return;
    }
    if (waypointDragRef.current) {
      const { edgeId, index } = waypointDragRef.current;
      const edge = diagram.edges.find((ed) => ed.id === edgeId);
      if (!edge) return;
      const p = toSvgPoint(e.clientX, e.clientY);
      const next = edge.waypoints.slice();
      next[index] = p;
      onUpdateEdgeWaypoints(edgeId, next);
      return;
    }
    if (!dragRef.current) return;
    const p = toSvgPoint(e.clientX, e.clientY);
    const rawX = Math.max(0, p.x - dragRef.current.offsetX);
    const rawY = Math.max(0, p.y - dragRef.current.offsetY);
    onMove(dragRef.current.id, { x: snap(rawX), y: snap(rawY) });
  }

  function onPointerUp() {
    dragRef.current = null;
    waypointDragRef.current = null;
    anchorDragRef.current = null;
  }

  const width = 1200;
  const height = Math.max(600, diagram.nodes.length * 90 + 200);

  return (
    <svg
      ref={svgRef}
      width="100%"
      viewBox={`0 0 ${width} ${height}`}
      className="min-h-full bg-background"
      onPointerMove={onPointerMove}
      onPointerUp={onPointerUp}
      onPointerLeave={onPointerUp}
    >
      <defs>
        <marker id="flow-arrow" viewBox="0 0 10 10" refX="8" refY="5" markerWidth="6" markerHeight="6" orient="auto-start-reverse">
          <path d="M2 1L8 5L2 9" fill="none" stroke="currentColor" strokeWidth="1.5" className="text-muted-foreground" />
        </marker>
        <pattern id="flow-grid" width={GRID_SIZE} height={GRID_SIZE} patternUnits="userSpaceOnUse">
          <circle cx={1} cy={1} r={1} className="fill-border" />
        </pattern>
      </defs>
      <rect width={width} height={height} fill="url(#flow-grid)" />

      {diagram.edges.map((e) => {
        const a = byId.get(e.from);
        const b = byId.get(e.to);
        if (!a || !b) return null;
        return (
          <EdgeShape
            key={e.id}
            edge={e}
            fromNode={a}
            toNode={b}
            onDelete={() => onDeleteEdge(e.id)}
            onWaypointPointerDown={(index) => (ev: React.PointerEvent) => onWaypointPointerDown(ev, e.id, index, e)}
            onAnchorPointerDown={(end) => (ev: React.PointerEvent) => onAnchorPointerDown(ev, e.id, end)}
          />
        );
      })}

      {linking && (
        <text x={20} y={20} fontSize="11" fill="currentColor" className="fill-primary font-mono">
          Linking {linking.kind} from {linking.from} — click a target node (click same node to cancel)
        </text>
      )}

      {diagram.nodes.map((n) => (
        <FlowNodeShape
          key={n.id}
          node={n}
          isSelected={n.id === selected}
          isLinkSource={linking?.from === n.id}
          canShowLoopBackPort={loopBodyTerminals.has(n.id)}
          onPointerDown={(e) => onNodePointerDown(e, n)}
          onPortClick={(kind, clauseId, fromOffset) => onPortClick(n.id, kind, clauseId, fromOffset)}
        />
      ))}
    </svg>
  );
}

function EdgeShape({
  edge,
  fromNode,
  toNode,
  onDelete,
  onWaypointPointerDown,
  onAnchorPointerDown,
}: {
  edge: FlowEdge;
  fromNode: FlowNode;
  toNode: FlowNode;
  onDelete: () => void;
  onWaypointPointerDown: (index: number) => (e: React.PointerEvent) => void;
  onAnchorPointerDown: (end: "from" | "to") => (e: React.PointerEvent) => void;
}) {
  const [armed, setArmed] = React.useState(false);

  const start = anchorPoint(fromNode, edge.fromAnchor);
  const end = anchorPoint(toNode, edge.toAnchor);
  const points = [start, ...edge.waypoints, end];
  const pathD = points.map((p, i) => `${i === 0 ? "M" : "L"}${p.x},${p.y}`).join(" ");
  const midIdx = Math.max(0, Math.floor(points.length / 2) - 1);

  function handleLineClick(e: React.MouseEvent) {
    e.stopPropagation();
    if (armed) {
      onDelete();
      setArmed(false);
    } else {
      setArmed(true);
    }
  }

  return (
    <g onPointerLeave={() => setArmed(false)}>
      <path
        d={pathD}
        fill="none"
        stroke="currentColor"
        className={armed ? "text-destructive" : EDGE_LINE_COLOR[edge.kind]}
        strokeWidth={armed ? 3 : 2}
        strokeDasharray={edge.kind === "loopBack" ? "5 3" : undefined}
        markerEnd="url(#flow-arrow)"
      />
      {/* Invisible, generously-sized hit target running the length of the
          edge — first click arms deletion (line turns red/thicker as
          feedback), second click within the same hover confirms it. A
          single accidental click while aiming for a waypoint handle no
          longer deletes the edge outright. */}
      <path d={pathD} fill="none" stroke="transparent" strokeWidth={14} className="cursor-pointer" onClick={handleLineClick} />
      {armed && (
        <text
          x={(points[midIdx].x + points[midIdx + 1].x) / 2}
          y={(points[midIdx].y + points[midIdx + 1].y) / 2 + 14}
          textAnchor="middle"
          fontSize="9"
          fill="currentColor"
          className="pointer-events-none fill-destructive font-mono"
        >
          click again to delete
        </text>
      )}
      <text
        x={(points[midIdx].x + points[midIdx + 1].x) / 2}
        y={(points[midIdx].y + points[midIdx + 1].y) / 2 - 6}
        textAnchor="middle"
        fontSize="9"
        fill="currentColor"
        className={cn("pointer-events-none font-mono", EDGE_LABEL_COLOR[edge.kind])}
      >
        {edge.kind}
      </text>

      {/* Anchor handles — draggable to change WHERE on each node's
          perimeter this edge attaches, distinct from the waypoint
          handles below (which bend the line's middle, not its
          endpoints). Diamond-shaped to be visually distinguishable from
          the round waypoint handles at a glance. */}
      <rect
        x={start.x - 4}
        y={start.y - 4}
        width={8}
        height={8}
        transform={`rotate(45 ${start.x} ${start.y})`}
        className={cn("cursor-grab fill-background stroke-2", EDGE_LINE_COLOR[edge.kind])}
        style={{ stroke: "currentColor" }}
        onPointerDown={onAnchorPointerDown("from")}
      />
      <rect
        x={end.x - 4}
        y={end.y - 4}
        width={8}
        height={8}
        transform={`rotate(45 ${end.x} ${end.y})`}
        className={cn("cursor-grab fill-background stroke-2", EDGE_LINE_COLOR[edge.kind])}
        style={{ stroke: "currentColor" }}
        onPointerDown={onAnchorPointerDown("to")}
      />

      {edge.waypoints.map((wp, i) => (
        <circle
          key={i}
          cx={wp.x}
          cy={wp.y}
          r={5}
          className={cn("cursor-grab fill-background stroke-2", EDGE_LINE_COLOR[edge.kind])}
          style={{ stroke: "currentColor" }}
          onPointerDown={onWaypointPointerDown(i)}
        />
      ))}

      {points.slice(0, -1).map((p, i) => {
        const next = points[i + 1];
        const mid = { x: (p.x + next.x) / 2, y: (p.y + next.y) / 2 };
        return (
          <circle
            key={`add-${i}`}
            cx={mid.x}
            cy={mid.y}
            r={6}
            className="cursor-grab fill-transparent opacity-0 transition-opacity hover:fill-primary/30 hover:opacity-100"
            onPointerDown={onWaypointPointerDown(-1)}
          />
        );
      })}
    </g>
  );
}

function FlowNodeShape({
  node,
  isSelected,
  isLinkSource,
  canShowLoopBackPort,
  onPointerDown,
  onPortClick,
}: {
  node: FlowNode;
  isSelected: boolean;
  isLinkSource: boolean;
  canShowLoopBackPort: boolean;
  onPointerDown: (e: React.PointerEvent) => void;
  onPortClick: (kind: FlowEdgeKind, clauseId?: string, fromOffset?: number) => void;
}) {
  const { x, y } = node.pos;
  const label = nodeLabel(node);

  const ports: { kind: FlowEdgeKind; label: string; dx: number; clauseId?: string }[] =
    node.kind === "decision"
      ? [
          { kind: "true", label: "T", dx: NODE_W * 0.3 },
          { kind: "false", label: "F", dx: NODE_W * 0.7 },
          { kind: "next", label: "↓", dx: NODE_W * 0.5 },
        ]
      : node.kind === "loop"
        ? [
            { kind: "body", label: "body", dx: NODE_W * 0.3 },
            { kind: "loopExit", label: "exit", dx: NODE_W * 0.7 },
          ]
        : node.kind === "evaluate"
          ? // One port per WHEN clause, evenly spread, plus an optional
            // WHEN OTHER port and the usual convergence `next` port.
            // Unlike every other node kind, the NUMBER of ports here is
            // dynamic (however many clauses the user has added), so this
            // can't be a fixed literal array the way Decision/Loop's are.
            (() => {
              const slots = node.clauses.length + (node.hasOther ? 1 : 0) + 1; // +1 for next
              const clausePorts = node.clauses.map((c, i) => ({
                kind: "clause" as FlowEdgeKind,
                label: `W${i + 1}`,
                dx: (NODE_W * (i + 1)) / (slots + 1),
                clauseId: c.id,
              }));
              const otherPort = node.hasOther
                ? [{ kind: "clauseOther" as FlowEdgeKind, label: "OTHER", dx: (NODE_W * (node.clauses.length + 1)) / (slots + 1) }]
                : [];
              const nextPort = [{ kind: "next" as FlowEdgeKind, label: "↓", dx: (NODE_W * slots) / (slots + 1) }];
              return [...clausePorts, ...otherPort, ...nextPort];
            })()
          : node.kind === "end"
            ? []
            : [{ kind: "next", label: "↓", dx: NODE_W * 0.5 }];

  // Only the TERMINAL (dead-end) node of some loop's body chain gets a
  // loop port — canShowLoopBackPort now comes from
  // terminalNodesOfLoopBodies, not every reachable body member. Showing
  // it on every body member (an earlier version's behavior) let a node in
  // the MIDDLE of a loop's body claim to close the loop even though its
  // own `next` edge already said where control goes next; only the
  // last-most block genuinely has nowhere else to go but back to the top
  // of the loop.
  const showLoopBackPort =
    canShowLoopBackPort && (node.kind === "statement" || node.kind === "tagcall" || node.kind === "pathquery");

  const shape =
    node.kind === "decision" ? (
      <polygon
        points={`${NODE_W / 2},0 ${NODE_W},${NODE_H / 2} ${NODE_W / 2},${NODE_H} 0,${NODE_H / 2}`}
        className={cn("fill-card stroke-2", isSelected ? "stroke-primary" : "stroke-border")}
      />
    ) : node.kind === "loop" ? (
      // Classic flowchart "loop/repeat" hexagon: notched corners on the
      // top and bottom edges, distinct from Decision's full diamond and
      // from an ordinary Statement's plain rectangle — this was
      // previously a plain rounded rect, indistinguishable at a glance
      // from a Statement/TagCall/PathQuery node.
      <polygon
        points={`${NODE_W * 0.15},0 ${NODE_W * 0.85},0 ${NODE_W},${NODE_H / 2} ${NODE_W * 0.85},${NODE_H} ${NODE_W * 0.15},${NODE_H} 0,${NODE_H / 2}`}
        className={cn("fill-primary/10 stroke-2", isSelected ? "stroke-primary" : "stroke-border")}
      />
    ) : node.kind === "evaluate" ? (
      // Parallelogram — a real, if less universal, flowchart convention
      // for multi-way/data constructs, and simple to draw regardless of
      // how many WHEN clauses this particular node has (still just a
      // 4-point polygon, unlike a shape that would need to scale with
      // clause count).
      <polygon
        points={`${NODE_W * 0.12},0 ${NODE_W},0 ${NODE_W * 0.88},${NODE_H} 0,${NODE_H}`}
        className={cn("fill-primary/10 stroke-2", isSelected ? "stroke-primary" : "stroke-border")}
      />
    ) : node.kind === "start" || node.kind === "end" ? (
      <rect
        width={NODE_W}
        height={NODE_H}
        rx={NODE_H / 2}
        className={cn("stroke-2", node.kind === "start" ? "fill-success/20" : "fill-destructive/20", isSelected ? "stroke-primary" : "stroke-border")}
      />
    ) : (
      <rect width={NODE_W} height={NODE_H} rx={8} className={cn("fill-card stroke-2", isSelected ? "stroke-primary" : "stroke-border")} />
    );

  return (
    <g transform={`translate(${x},${y})`}>
      <g onPointerDown={onPointerDown} className="cursor-grab active:cursor-grabbing">
        {shape}
        <text x={NODE_W / 2} y={NODE_H / 2} textAnchor="middle" dominantBaseline="central" fontSize="10" fill="currentColor" className="pointer-events-none fill-foreground font-mono">
          {label.length > 22 ? label.slice(0, 21) + "…" : label}
        </text>
      </g>
      {isLinkSource && <rect width={NODE_W} height={NODE_H} rx={8} fill="none" className="stroke-primary" strokeWidth={2} strokeDasharray="4 3" />}
      {ports.map((p, i) => (
        <g
          key={p.clauseId ?? `${p.kind}-${i}`}
          transform={`translate(${p.dx},${NODE_H})`}
          className="cursor-pointer"
          onPointerDown={(e) => {
            e.stopPropagation();
            onPortClick(p.kind, p.clauseId, p.dx / NODE_W);
          }}
        >
          <circle r={6} className={cn("stroke-2 fill-background", EDGE_LINE_COLOR[p.kind])} style={{ stroke: "currentColor" }} />
          <text y={16} textAnchor="middle" fontSize="8" fill="currentColor" className={cn("font-mono", EDGE_LABEL_COLOR[p.kind])}>
            {p.label}
          </text>
        </g>
      ))}
      {showLoopBackPort && (
        <g
          transform={`translate(${NODE_W},${NODE_H / 2})`}
          className="cursor-pointer"
          onPointerDown={(e) => {
            e.stopPropagation();
            onPortClick("loopBack");
          }}
        >
          <circle r={5} className={cn("stroke-2 fill-background", EDGE_LINE_COLOR.loopBack)} style={{ stroke: "currentColor" }} />
          <text x={12} y={3} fontSize="8" fill="currentColor" className={cn("font-mono", EDGE_LABEL_COLOR.loopBack)}>
            loop
          </text>
        </g>
      )}
    </g>
  );
}
