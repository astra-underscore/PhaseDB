/**
 * flowchart.ts — CASE-tool data model and compiler for the Phase Console's
 * visual flowchart editor (console/FlowchartView.tsx).
 *
 * Node/edge graph model (rolled back from a Scratch-style nested-block
 * tree after that version turned out to have a hard-to-reproduce
 * data-loss bug specifically around mid-sequence drag-and-drop insertion
 * — rather than keep chasing an intermittent bug blind, going back to
 * this known-shaped model was the more solid path forward). Nodes have
 * free (x,y) positions and snap to a grid on drag; edges are explicit,
 * with optional user-added waypoints so a diagram can be tidied up
 * without every line being a straight segment.
 *
 * Scope (deliberately, not an oversight): Phase routines are NOT a tree
 * internally — RoutineBuilder.build produces a flat List<Stmt.Line>, with
 * control flow expressed via IF's "rest-of-line" postcondition semantics,
 * dot-depth for bare-DO nesting, and explicit line-index jump targets for
 * EVALUATE/HANDLE/TRANSACTION blocks. A flowchart's natural shape (nodes +
 * edges) maps cleanly onto the first three constructs (sequence, IF/ELSE,
 * FOR, dot-depth nesting) but NOT onto EVALUATE/HANDLE/TRANSACTION's
 * line-index-reference scheme, which this module does not attempt to
 * reconstruct from source — see this file's history for why.
 *
 * Diagram -> source (compileFlowchart) is the fully-supported, live
 * direction. Source -> diagram (parsing existing Phase back into a
 * diagram) remains out of scope.
 */

// -------------------------------------------------------------------------
// Node model
// -------------------------------------------------------------------------

export type NodeId = string;

export interface FlowPoint {
  x: number;
  y: number;
}

/** One JOIN clause attached to a Loop node — mirrors Stmt.JoinBind's grammar exactly (handbook / Interpreter.execJoinBind). */
export interface JoinClause {
  varName: string;
  /** The FROM target, written as literal Phase source for the join's global reference, e.g. `^CUSTOMERS(^ORDERS(order,"CUSTOMER"))`. Free-text: subscript expressions are too varied to model as their own node type. */
  fromExpr: string;
  outer: boolean;
}

export type FlowNode =
  | { id: NodeId; kind: "start"; pos: FlowPoint }
  | { id: NodeId; kind: "end"; pos: FlowPoint }
  | {
      id: NodeId;
      kind: "statement";
      pos: FlowPoint;
      /** Raw Phase source for this line's statement(s), e.g. `SET total=total+amount` or `WRITE "Hello",!`. Free-text by design — SET/WRITE/KILL's argument grammar is too varied for individual field editors to cover without becoming a worse editor than text. */
      code: string;
    }
  | {
      id: NodeId;
      kind: "decision";
      pos: FlowPoint;
      /** The IF condition expression, e.g. `total>1000`. Compiles to `IF cond DO` gating a bare-DO block for the true branch; the false branch is `ELSE  DO`. */
      condition: string;
    }
  | {
      id: NodeId;
      kind: "loop";
      pos: FlowPoint;
      /** FOR EACH's loop variable name, e.g. `order`. */
      varName: string;
      /** The collection expression, e.g. `^ORDERS` or `^ORDERS(custId,"LINES")`. */
      collection: string;
      joins: JoinClause[];
    }
  | {
      id: NodeId;
      kind: "tagcall";
      pos: FlowPoint;
      /** DO vs CALL — DO is a statement (no return value used), CALL is expression-position (design doc §4.2); this node always compiles to a standalone DO/CALL statement line. */
      form: "do" | "call";
      /** Tag name, optionally `tag^ROUTINE` or bare `^ROUTINE`. */
      target: string;
      /** Actual parameters, written as literal Phase source per argument (e.g. `x`, `&y`, `"literal"`); empty list = no parens emitted. */
      args: string[];
    }
  | {
      id: NodeId;
      kind: "pathquery";
      pos: FlowPoint;
      /** Which variable receives the result, e.g. `route` — compiles to `SET route=PATH FROM ...`. */
      resultVar: string;
      shortest: boolean;
      /** The graph global reference including its full subscript prefix + source vertex, e.g. `^ORGCHART("reporting",src)`. */
      graphRef: string;
      /** Destination vertex expression, e.g. `dst` or `"106"`. */
      dst: string;
      undirected: boolean;
      /** Optional LIMIT value expression; empty = omitted. */
      limit: string;
    }
  | {
      id: NodeId;
      kind: "evaluate";
      pos: FlowPoint;
      /** One or more subject expressions, typed verbatim as real Phase EVALUATE syntax — a single subject (e.g. `status`), or multiple ALSO-joined ones (e.g. `status ALSO region`, with the literal ALSO keyword and no commas — EvaluateHeader's actual grammar). */
      subjects: string;
      /** Each clause's own test text (verbatim Phase syntax the user types directly — `5`, `> 500`, `ANY`, or ALSO-joined `5 ALSO > 10`), an optional WHERE guard, and an id used to look up this clause's own outgoing edge (kind `"clause"`, with a `clauseId` matching this). */
      clauses: EvaluateClause[];
      /** Whether this EVALUATE has a trailing `WHEN OTHER` catch-all — if true, a `"clauseOther"` edge is expected. */
      hasOther: boolean;
    }
  | {
      id: NodeId;
      kind: "signal";
      pos: FlowPoint;
      /** The condition name, e.g. CONFLICT — typed WITHOUT brackets here; compileFlowchart adds the required <NAME> source syntax (Parser.parseConditionName expects a leading '<', unlike Condition.java's in-memory representation which stores just the bare name — these are two different things). */
      name: string;
      /** field: expr pairs, one per line as `field: expr` — e.g. `orderId: order` — free-text per pair since expr syntax is arbitrary. */
      fields: string;
    };

/** One WHEN clause on an Evaluate node. `id` is referenced by that clause's own outgoing edge (kind "clause", carrying this same id) so multiple clauses on one Evaluate node can each have an independent body target. */
export interface EvaluateClause {
  id: string;
  test: string;
  guard: string;
}

/**
 * `body` — Loop → first body node. `loopExit` — Loop → whatever runs
 * after the loop. `loopBack` — a body node → the SAME Loop node it
 * belongs to, drawn deliberately (rather than requiring a separate End
 * node the body chain dead-ends into) so the diagram visually reads as an
 * actual loop closing on itself. `loopBack` compiles to NOTHING extra —
 * FOR EACH...DO's body already implicitly repeats every iteration in real
 * Phase, this edge is a pure visual affordance for "this is where the
 * body ends and control returns to the top of the loop," not a construct
 * that emits its own source line.
 *
 * `clause` — Evaluate → one WHEN clause's body, distinguished from every
 * OTHER clause on the SAME Evaluate node by the edge's own `clauseId`
 * (matching one of that Evaluate node's `clauses[].id`) — this is why
 * Evaluate can't reuse Decision's fixed true/false shape: it has an
 * arbitrary NUMBER of clauses, not exactly two. `clauseOther` — the same
 * idea for a trailing `WHEN OTHER`, which has no test/guard of its own so
 * it doesn't need a clauseId to disambiguate (an Evaluate node has at
 * most one).
 */
export type FlowEdgeKind = "next" | "true" | "false" | "body" | "loopExit" | "loopBack" | "clause" | "clauseOther";

/** Which side of a node's rectangle an edge attaches to, and how far along that side (0 = one corner, 1 = the other) — this is what lets an edge's attachment point be dragged along a node's perimeter, rather than always landing at a fixed top/bottom-center port. */
export interface Anchor {
  side: "top" | "bottom" | "left" | "right";
  offset: number;
}

export function defaultFromAnchor(kind: FlowEdgeKind): Anchor {
  return { side: "bottom", offset: 0.5 };
}

export function defaultToAnchor(kind: FlowEdgeKind): Anchor {
  return kind === "loopBack" ? { side: "right", offset: 0.5 } : { side: "top", offset: 0.5 };
}

export interface FlowEdge {
  id: string;
  from: NodeId;
  to: NodeId;
  kind: FlowEdgeKind;
  /** User-added bend points, in order from `from` to `to` — an empty array renders as a straight line, same as before bendable-edge support existed. */
  waypoints: FlowPoint[];
  /** Where on `from`'s perimeter this edge starts. Defaults per defaultFromAnchor when an edge is first created, then freely draggable afterward. */
  fromAnchor: Anchor;
  /** Where on `to`'s perimeter this edge ends. */
  toAnchor: Anchor;
  /** Only meaningful when `kind === "clause"`: which of the Evaluate node's `clauses[].id` this edge is that clause's body for. Undefined/ignored for every other edge kind. */
  clauseId?: string;
}

export interface FlowDiagram {
  nodes: FlowNode[];
  edges: FlowEdge[];
}

/**
 * Every node id that is genuinely part of some Loop's body — reachable by
 * following `body` edges and then `next`/`true`/`false` edges onward,
 * WITHOUT crossing back out through a `loopExit` edge belonging to THIS
 * loop, but CONTINUING PAST a nested loop's own exit (see below).
 *
 * Implementation: for each Loop node, BFS forward from its `body` edge
 * along next/true/false edges (branch bodies count as still "inside" the
 * loop). Reaching a NESTED Loop node does not recurse into that inner
 * loop's own body — that inner sequence belongs to the inner loop's own
 * loopBack, not the outer one's — but the outer scan DOES continue from
 * the inner loop's `loopExit` edge, since whatever runs after the nested
 * loop exits is still part of the outer loop's own body. An earlier
 * version of this function stopped at a nested loop entirely, which
 * incorrectly excluded everything after a nested loop from the outer
 * loop's membership — a node placed right after an inner loop's exit,
 * still logically inside the outer loop, could never show a loopBack port
 * for the OUTER loop as a result.
 */
export function nodesInsideAnyLoopBody(diagram: FlowDiagram): Set<NodeId> {
  const result = new Set<NodeId>();
  const loops = diagram.nodes.filter((n): n is Extract<FlowNode, { kind: "loop" }> => n.kind === "loop");
  for (const loop of loops) {
    const bodyEdge = diagram.edges.find((e) => e.from === loop.id && e.kind === "body");
    if (!bodyEdge) continue;
    const queue: NodeId[] = [bodyEdge.to];
    const visited = new Set<NodeId>();
    while (queue.length) {
      const id = queue.shift()!;
      if (visited.has(id)) continue;
      visited.add(id);
      result.add(id);
      const node = diagram.nodes.find((n) => n.id === id);
      if (!node || node.kind === "end") continue;
      if (node.kind === "loop" && id !== loop.id) {
        // A nested loop is itself "inside" the outer loop's body. Do NOT
        // descend into the nested loop's own body edge — but DO continue
        // the outer scan from its loopExit edge, since that's where
        // control resumes (still inside the outer loop) once the inner
        // loop finishes.
        const nestedExit = diagram.edges.find((e) => e.from === id && e.kind === "loopExit");
        if (nestedExit) queue.push(nestedExit.to);
        continue;
      }
      for (const e of diagram.edges) {
        if (e.from !== id) continue;
        if (e.kind === "next" || e.kind === "true" || e.kind === "false" || e.kind === "clause" || e.kind === "clauseOther") {
          queue.push(e.to);
        }
        // Deliberately NOT following loopExit (leaves THIS loop) or body
        // (would only apply to a Loop node, already handled above) or
        // loopBack (visual-only, never a real forward edge to follow).
      }
    }
  }
  return result;
}

/**
 * Narrows {@link nodesInsideAnyLoopBody}'s membership set down to only the
 * TERMINAL nodes of each loop's body — i.e. a body member with no
 * outgoing `next`/`true`/`false` edge of its own, meaning "closing the
 * loop" is genuinely the next logical step from here, not a mid-chain
 * node that already has somewhere else to go. This is what the editor
 * actually uses to decide which nodes show a loopBack port: every
 * reachable body member used to qualify, which let a node in the MIDDLE
 * of a loop's body claim to close the loop even though its own `next`
 * edge already says where control goes next — only a true dead end of the
 * body chain makes sense as "the last-most block of the loop."
 *
 * A Decision node counts as terminal here only if BOTH of its branches
 * (or its single branch, if only one exists) are themselves fully
 * terminal — i.e. every path through it dead-ends — since a Decision with
 * a live `next` convergence edge is not actually the end of anything.
 */
export function terminalNodesOfLoopBodies(diagram: FlowDiagram): Set<NodeId> {
  const members = nodesInsideAnyLoopBody(diagram);
  const result = new Set<NodeId>();
  for (const id of members) {
    const node = diagram.nodes.find((n) => n.id === id);
    if (!node || node.kind === "end" || node.kind === "start") continue;
    const outgoingFlow = diagram.edges.filter(
      (e) => e.from === id && (e.kind === "next" || e.kind === "true" || e.kind === "false"),
    );
    if (node.kind === "loop") {
      // A nested loop counts as terminal (for the OUTER loop's purposes)
      // only if its own loopExit has nowhere further to go — otherwise
      // whatever's after its exit is the real terminal node, not the
      // nested loop itself.
      const exitEdge = diagram.edges.find((e) => e.from === id && e.kind === "loopExit");
      if (!exitEdge) result.add(id);
      continue;
    }
    if (outgoingFlow.length === 0) result.add(id);
  }
  return result;
}

// -------------------------------------------------------------------------
// Diagram -> Phase source
// -------------------------------------------------------------------------

/**
 * Compile a diagram into Phase source. Walks from the Start node,
 * following `next`/`true`/`false`/`body`/`loopExit` edges (NOT
 * `loopBack` — see FlowEdgeKind's doc, it's visual-only and the walk
 * simply stops there rather than treating it as "continue to the loop
 * node again," which would either infinite-loop the compiler itself or
 * require a cycle-detection special-case for exactly one edge kind;
 * skipping it entirely is simpler and correct, since FOR EACH...DO's
 * repetition is already implicit in the emitted source with no help
 * needed from this edge).
 *
 * Decision nodes compile to `IF cond DO` / `ELSE  DO` — a bare DO
 * trailing the IF/ELSE on the same physical line, whose body is the
 * following dot-indented block. This is NOT "IF's own body" (M76's IF has
 * no body at all — it governs only the rest of its own physical line);
 * it's a bare DO block gated by the IF/ELSE that happens to precede it on
 * that line, the exact same mechanism FOR EACH...DO already uses for its
 * loop body. Convergence after the whole IF/ELSE is the Decision node's
 * own optional `next` edge — NOT something each branch independently
 * routes to, since two branches separately reaching the same downstream
 * node would emit it twice; real Phase doesn't need an edge for this
 * either, control simply resumes at the next physical line once both
 * branches' dot-indented blocks end.
 *
 * This performs a bounded DFS with a visited-set guard: a diagram that
 * accidentally creates a true graph cycle via `next`/`true`/`false`/
 * `body`/`loopExit` (as opposed to the intentionally-ignored `loopBack`)
 * will stop rather than recurse forever, and reports which node closed
 * the cycle so the editor can point the user at it instead of hanging.
 */
export function compileFlowchart(diagram: FlowDiagram): { ok: true; source: string } | { ok: false; error: string } {
  const byId = new Map(diagram.nodes.map((n) => [n.id, n]));
  const outgoing = (id: NodeId, kind?: FlowEdgeKind) =>
    diagram.edges.filter((e) => e.from === id && (kind === undefined || e.kind === kind) && e.kind !== "loopBack");

  const start = diagram.nodes.find((n) => n.kind === "start");
  if (!start) return { ok: false, error: "Diagram has no Start node." };

  const lines: string[] = [];
  const visiting = new Set<NodeId>();

  function emit(depth: number, text: string) {
    lines.push(".".repeat(depth) + (depth > 0 ? " " : "") + text);
  }

  function walk(id: NodeId, depth: number): { ok: true } | { ok: false; error: string } {
    if (visiting.has(id)) {
      return { ok: false, error: `Cycle detected at "${id}" via next/true/false/body/loopExit edges — only the dedicated loopBack edge (drawn back to a Loop node) may revisit earlier code.` };
    }
    const node = byId.get(id);
    if (!node) return { ok: false, error: `Edge points at unknown node "${id}".` };

    if (node.kind === "end") return { ok: true };

    visiting.add(id);
    try {
      switch (node.kind) {
        case "start": {
          const [nextEdge] = outgoing(id, "next");
          if (!nextEdge) return { ok: true };
          return walk(nextEdge.to, depth);
        }
        case "statement": {
          if (node.code.trim().length === 0) {
            return { ok: false, error: `Statement node "${id}" has no code.` };
          }
          emit(depth, node.code.trim());
          const [nextEdge] = outgoing(id, "next");
          if (!nextEdge) return { ok: true };
          return walk(nextEdge.to, depth);
        }
        case "tagcall": {
          if (node.target.trim().length === 0) {
            return { ok: false, error: `Tag call node "${id}" has no target.` };
          }
          const argsText = node.args.length ? `(${node.args.join(",")})` : "";
          const verb = node.form === "call" ? "CALL" : "DO";
          emit(depth, `${verb} ${node.target.trim()}${argsText}`);
          const [nextEdge] = outgoing(id, "next");
          if (!nextEdge) return { ok: true };
          return walk(nextEdge.to, depth);
        }
        case "pathquery": {
          if (node.resultVar.trim().length === 0) {
            return { ok: false, error: `Path query node "${id}" has no result variable.` };
          }
          if (node.graphRef.trim().length === 0 || node.dst.trim().length === 0) {
            return { ok: false, error: `Path query node "${id}" is missing its graph reference or destination.` };
          }
          const verb = node.shortest ? "SHORTEST" : "PATH";
          const undirected = node.undirected ? " UNDIRECTED" : "";
          const limit = node.limit.trim() ? ` LIMIT ${node.limit.trim()}` : "";
          emit(depth, `SET ${node.resultVar.trim()}=${verb} FROM ${node.graphRef.trim()} TO ${node.dst.trim()}${undirected}${limit}`);
          const [nextEdge] = outgoing(id, "next");
          if (!nextEdge) return { ok: true };
          return walk(nextEdge.to, depth);
        }
        case "signal": {
          if (node.name.trim().length === 0) {
            return { ok: false, error: `Signal node "${id}" has no condition name.` };
          }
          const fieldPairs = node.fields
            .split("\n")
            .map((l) => l.trim())
            .filter((l) => l.length > 0);
          const fieldsText = `(${fieldPairs.join(", ")})`;
          // Real Phase syntax requires the <NAME> bracket form here — see
          // Parser.parseConditionName, which literally expects a leading
          // '<' token; SIGNAL cannot use a bare name. (Condition.java's
          // own in-memory representation stores just the bare name, which
          // is a different thing from what the SOURCE TEXT requires — an
          // earlier version of this compiler conflated the two and would
          // have emitted invalid syntax here.)
          emit(depth, `SIGNAL <${node.name.trim()}>${fieldsText}`);
          const [nextEdge] = outgoing(id, "next");
          if (!nextEdge) return { ok: true };
          return walk(nextEdge.to, depth);
        }
        case "evaluate": {
          if (node.subjects.trim().length === 0) {
            return { ok: false, error: `Evaluate node "${id}" has no subject.` };
          }
          if (node.clauses.length === 0 && !node.hasOther) {
            return { ok: false, error: `Evaluate node "${id}" has no WHEN clauses.` };
          }
          emit(depth, `EVALUATE ${node.subjects.trim()}`);
          for (const clause of node.clauses) {
            if (clause.test.trim().length === 0) {
              return { ok: false, error: `A WHEN clause on Evaluate node "${id}" has no test.` };
            }
            const clauseEdge = diagram.edges.find((e) => e.from === id && e.kind === "clause" && e.clauseId === clause.id);
            if (!clauseEdge) {
              return { ok: false, error: `WHEN clause "${clause.test.trim()}" on Evaluate node "${id}" has no body connected.` };
            }
            const guardText = clause.guard.trim() ? ` WHERE ${clause.guard.trim()}` : "";
            emit(depth, `WHEN ${clause.test.trim()}${guardText} DO`);
            const r = walk(clauseEdge.to, depth + 1);
            if (!r.ok) return r;
          }
          if (node.hasOther) {
            const otherEdge = diagram.edges.find((e) => e.from === id && e.kind === "clauseOther");
            if (!otherEdge) {
              return { ok: false, error: `Evaluate node "${id}" is marked as having WHEN OTHER but it has no body connected.` };
            }
            emit(depth, "WHEN OTHER DO");
            const r = walk(otherEdge.to, depth + 1);
            if (!r.ok) return r;
          }
          emit(depth, "END EVALUATE");
          const [nextEdge] = outgoing(id, "next");
          if (!nextEdge) return { ok: true };
          return walk(nextEdge.to, depth);
        }
        case "decision": {
          if (node.condition.trim().length === 0) {
            return { ok: false, error: `Decision node "${id}" has no condition.` };
          }
          const trueEdge = outgoing(id, "true")[0];
          const falseEdge = outgoing(id, "false")[0];
          if (!trueEdge) {
            return { ok: false, error: `Decision node "${id}" has no true-branch edge.` };
          }
          emit(depth, `IF ${node.condition.trim()} DO`);
          {
            const r = walk(trueEdge.to, depth + 1);
            if (!r.ok) return r;
          }
          if (falseEdge) {
            emit(depth, "ELSE  DO");
            const r = walk(falseEdge.to, depth + 1);
            if (!r.ok) return r;
          }
          const afterEdge = outgoing(id, "next")[0];
          if (!afterEdge) return { ok: true };
          return walk(afterEdge.to, depth);
        }
        case "loop": {
          if (node.varName.trim().length === 0 || node.collection.trim().length === 0) {
            return { ok: false, error: `Loop node "${id}" is missing its variable or collection.` };
          }
          const bodyEdge = outgoing(id, "body")[0];
          if (!bodyEdge) {
            return { ok: false, error: `Loop node "${id}" has no body edge (it would compile to an empty FOR EACH).` };
          }
          const joinText = node.joins
            .filter((j) => j.varName.trim() && j.fromExpr.trim())
            .map((j) => ` JOIN ${j.varName.trim()} FROM ${j.fromExpr.trim()}${j.outer ? " OUTER" : ""}`)
            .join("");
          emit(depth, `FOR EACH ${node.varName.trim()} IN ${node.collection.trim()}${joinText} DO`);
          {
            const r = walk(bodyEdge.to, depth + 1);
            if (!r.ok) return r;
          }
          const exitEdge = outgoing(id, "loopExit")[0];
          if (!exitEdge) return { ok: true };
          return walk(exitEdge.to, depth);
        }
      }
    } finally {
      visiting.delete(id);
    }
  }

  const result = walk(start.id, 0);
  if (!result.ok) return result;
  return { ok: true, source: lines.join("\n") + (lines.length ? "\n" : "") };
}

// -------------------------------------------------------------------------
// Diagram validation (surfaced live in the editor, not just at compile time)
// -------------------------------------------------------------------------

export interface FlowIssue {
  nodeId: NodeId | null;
  message: string;
}

/** Structural checks independent of compileFlowchart's own walk, so the editor can show problems inline without needing a full compile pass on every keystroke. */
export function validateFlowchart(diagram: FlowDiagram): FlowIssue[] {
  const issues: FlowIssue[] = [];
  const starts = diagram.nodes.filter((n) => n.kind === "start");
  if (starts.length === 0) issues.push({ nodeId: null, message: "Diagram has no Start node." });
  if (starts.length > 1) issues.push({ nodeId: null, message: "Diagram has more than one Start node." });

  for (const n of diagram.nodes) {
    const out = diagram.edges.filter((e) => e.from === n.id);
    if (n.kind === "decision") {
      if (!out.some((e) => e.kind === "true")) issues.push({ nodeId: n.id, message: "Decision has no true-branch edge." });
      if (out.filter((e) => e.kind === "true").length > 1) issues.push({ nodeId: n.id, message: "Decision has more than one true-branch edge." });
      if (out.filter((e) => e.kind === "false").length > 1) issues.push({ nodeId: n.id, message: "Decision has more than one false-branch edge." });
      if (out.filter((e) => e.kind === "next").length > 1) issues.push({ nodeId: n.id, message: "Decision has more than one convergence (next) edge." });
    } else if (n.kind === "loop") {
      if (!out.some((e) => e.kind === "body")) issues.push({ nodeId: n.id, message: "Loop has no body edge (it would compile to an empty FOR EACH)." });
      if (out.filter((e) => e.kind === "body").length > 1) issues.push({ nodeId: n.id, message: "Loop has more than one body edge." });
      if (out.filter((e) => e.kind === "loopExit").length > 1) issues.push({ nodeId: n.id, message: "Loop has more than one exit edge." });
    } else if (n.kind === "evaluate") {
      if (n.clauses.length === 0 && !n.hasOther) issues.push({ nodeId: n.id, message: "Evaluate has no WHEN clauses." });
      for (const clause of n.clauses) {
        const clauseEdges = out.filter((e) => e.kind === "clause" && e.clauseId === clause.id);
        if (clauseEdges.length === 0) issues.push({ nodeId: n.id, message: `WHEN clause "${clause.test || "(empty test)"}" has no body connected.` });
        if (clauseEdges.length > 1) issues.push({ nodeId: n.id, message: `WHEN clause "${clause.test || "(empty test)"}" has more than one body edge.` });
        if (clause.test.trim().length === 0) issues.push({ nodeId: n.id, message: "A WHEN clause is missing its test." });
      }
      if (n.hasOther) {
        const otherEdges = out.filter((e) => e.kind === "clauseOther");
        if (otherEdges.length === 0) issues.push({ nodeId: n.id, message: "WHEN OTHER has no body connected." });
        if (otherEdges.length > 1) issues.push({ nodeId: n.id, message: "WHEN OTHER has more than one body edge." });
      }
      if (out.filter((e) => e.kind === "next").length > 1) issues.push({ nodeId: n.id, message: "Evaluate has more than one convergence (next) edge." });
    } else if (n.kind !== "end") {
      const nextCount = out.filter((e) => e.kind === "next").length;
      const hasLoopBack = out.some((e) => e.kind === "loopBack");
      // A loopBack edge is a valid terminator, same as `next` or reaching
      // an End node — compileFlowchart already treats "no next edge"
      // as a clean stop regardless of whether a loopBack edge is present
      // (loopBack is never followed; it's purely the visual "this is
      // where the loop closes" marker), so requiring a next edge on TOP
      // of an existing loopBack would be enforcing something the compiler
      // itself doesn't need.
      if (nextCount === 0 && !hasLoopBack) issues.push({ nodeId: n.id, message: "Node has no outgoing edge — connect it to something, to an End node, or to a Loop via its loop port." });
      if (nextCount > 1) issues.push({ nodeId: n.id, message: "Node has more than one outgoing edge; only Decision/Loop nodes branch." });
      if (nextCount >= 1 && hasLoopBack) issues.push({ nodeId: n.id, message: "Node has both a next edge and a loopBack edge — pick one; a loopBack edge already ends this path." });
    }
  }
  return issues;
}
