# Phase Console

A web UI for PhaseDB, wired to `com.phase.api.ApiServer`. Plain Vite +
React — no Tailwind, no UI library beyond `lucide-react` for icons,
everything else is hand-rolled inline styles.

Unlike the previous (pre-rewrite) console — which browsed MultiValue-style
files/records/dictionaries — PhaseDB's current data model is a single
forest of **globals**, each an arbitrarily deep sparse tree of subscripted
nodes (see `phase-handbook.md` §3.1). So instead of tables, this console
gives you a file-manager-style **tree view** of that forest, plus a
**command console** that runs real Phase source (`SET`, `KILL`, `WRITE`,
`FOR`, bare expressions, all of it) through a persistent server-side
interpreter session — exactly as if you'd typed it at the REPL.

## How the pieces fit together

- `src/PhaseConsole.jsx` — the app shell: a lazy-loading tree (`TreeView`/
  `TreeNode`), a per-node `Inspector` (value, tx/ts metadata, history,
  actions), and the `ConsolePanel` command runner.
- `src/Dialogs.jsx` — graphical wrappers around Phase's main
  database-editing commands, opened from the Inspector or the sidebar:
  - **New Global** / **Add Child** (`NewNodeDialog`) — builds a fresh
    subscript path with a dynamic `PathBuilder` and issues one `SET`.
  - **Edit Value** (`EditValueDialog`) — `SET` on an existing node,
    prefilled with its current value.
  - **Kill Node** (`KillDialog`) — `KILL`, with a warning about whether
    it'll be a point- or subtree-kill (Phase decides automatically based
    on live descendants, handbook §9).
  - **Time Travel** (`TimeTravelDialog`) — a read-only view of a node as
    of a past transaction id or timestamp (handbook Part VII), including
    one-click jumps to any transaction in that node's recorded history.

  Every one of these composes the exact command/query it's about to run
  and shows it before running it, so the dialogs are strictly a friendlier
  face on the same commands you'd type at the console — never a shortcut
  that bypasses them.
- `src/api.js` — the only file that talks to the Java server. Mirrors
  `ApiServer.java`'s routes exactly; see the comment at the top of each
  file for the JSON shapes.
- `src/theme.jsx` — shared design tokens (dark/light palettes) and a
  handful of hand-rolled components (`Btn`, `Badge`, `Card`, `EmptyState`).
- `src/static/PhaseDB_logo.png` — the console's logo, used as both the
  sidebar brand mark and the favicon.
- `src/index.css` — a small global reset (imported once from `main.jsx`).
  Without it the browser's default `body` margin and lack of a background
  color leave a visible strip of the document's default white background
  around the app.
- `src/main.jsx` / `index.html` — Vite's entry point, mounts the app.

## There is no raw "edit value" endpoint, on purpose

Every *mutation* goes through `POST /api/command`, i.e. through the real
Phase interpreter — `SET ^X(1)="..."` *is* the write, per the language
handbook. The New Global / Add Child / Edit Value / Kill dialogs in
`Dialogs.jsx` all build a command string and run it through that same
endpoint; none of them call a separate write API that bypasses the DML
engine. `POST /api/node/asof` is the one exception worth calling out, and
it's a *read*: it's a structured JSON wrapper directly over `PhaseDB`'s
own `getAsOf`/`dataAsOf` (the same primitives `^[expr]GLOBAL(...)` uses at
the language level), added so the Time Travel dialog doesn't have to
round-trip through the interpreter just to render a value.

## Local development

You need Node 18+ and PhaseDB running separately with `--console`:

```bash
mvn -q compile exec:java -Dexec.mainClass=com.phase.Main -Dexec.args="--console --port 8080 /tmp/phase.db"
```

Then, in this directory:

```bash
npm install
npm run dev
```

This starts Vite on `http://localhost:5173`. Requests to `/api/*` are
proxied to `http://localhost:8080` (configured in `vite.config.js`) — edit
that file if your server runs on a different port. Because it's a proxy,
the browser never sees a different origin, so there's no CORS
configuration needed for local dev either.

## Production: one server, one port, zero CORS

`ApiServer.java` already does this:

```java
config.staticFiles.add("/public", Location.CLASSPATH);
```

That means whatever's in `src/main/resources/public/` in the Java project
gets served by the same Javalin instance, on the same port, as the API.
So the deployment story is just:

```bash
npm run build
cp -r dist/* ../PhaseDB/src/main/resources/public/
```

Rebuild the Java project (`mvn package`) and launch the jar with
`--console`:

```bash
java -jar phase-db-<version>.jar --console --port 8080 /path/to/your.db
```

The console is now at `http://localhost:8080/`, the API at
`http://localhost:8080/api/...`, same origin, same process.
