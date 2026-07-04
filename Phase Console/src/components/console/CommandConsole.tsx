import * as React from "react";
import { useQueryClient } from "@tanstack/react-query";
import { api } from "../../lib/api";
import { Button } from "../../components/ui/button";
import { Textarea } from "../../components/ui/textarea";
import { Input } from "../../components/ui/input";
import { Badge } from "../../components/ui/badge";
import {
  Play,
  RotateCcw,
  Star,
  Trash2,
  History as HistoryIcon,
  Terminal,
  Bookmark,
} from "lucide-react";
import { useHistory, useSaved, highlightPhase } from "../../lib/console-store";
import { toast } from "sonner";
import { cn } from "../../lib/utils";

/**
 * REPL console: submit Phase source through /api/command, keep local history
 * + saved queries, and invalidate the tree cache after every successful
 * command so writes visible in the tree immediately.
 */
export function CommandConsole() {
  const qc = useQueryClient();
  const { items: history, push, clear } = useHistory();
  const { items: saved, save, remove } = useSaved();
  const [command, setCommand] = React.useState('WRITE "Hello, ",$HOROLOG,!');
  const [result, setResult] = React.useState<{
    ok: boolean;
    output: string | null;
    value: string | null;
    error: string | null;
  } | null>(null);
  const [busy, setBusy] = React.useState(false);
  const [tab, setTab] = React.useState<"history" | "saved">("history");
  const [saveName, setSaveName] = React.useState("");
  const taRef = React.useRef<HTMLTextAreaElement>(null);

  const run = React.useCallback(async () => {
    if (!command.trim() || busy) return;
    setBusy(true);
    try {
      const r = await api.command(command);
      setResult(r);
      push({ command, ok: r.ok, error: r.error });
      if (r.ok) {
        qc.invalidateQueries({ queryKey: ["children"] });
        qc.invalidateQueries({ queryKey: ["node"] });
        qc.invalidateQueries({ queryKey: ["globals"] });
        qc.invalidateQueries({ queryKey: ["stats"] });
        qc.invalidateQueries({ queryKey: ["indexes"] });
      }
    } catch (e) {
      const err = (e as Error).message;
      setResult({ ok: false, output: null, value: null, error: err });
      push({ command, ok: false, error: err });
    } finally {
      setBusy(false);
    }
  }, [command, busy, qc, push]);

  const onKey = (e: React.KeyboardEvent<HTMLTextAreaElement>) => {
    if ((e.metaKey || e.ctrlKey) && e.key === "Enter") {
      e.preventDefault();
      run();
    }
  };

  return (
    <div className="flex h-full min-h-0">
      {/* Left: history / saved */}
      <div className="flex w-64 shrink-0 flex-col border-r border-border bg-card/40">
        <div className="flex border-b border-border">
          <button
            onClick={() => setTab("history")}
            className={cn(
              "flex flex-1 items-center justify-center gap-1.5 py-2 text-xs transition-colors",
              tab === "history"
                ? "border-b-2 border-primary text-foreground"
                : "text-muted-foreground hover:text-foreground",
            )}
          >
            <HistoryIcon className="size-3.5" />
            History
          </button>
          <button
            onClick={() => setTab("saved")}
            className={cn(
              "flex flex-1 items-center justify-center gap-1.5 py-2 text-xs transition-colors",
              tab === "saved"
                ? "border-b-2 border-primary text-foreground"
                : "text-muted-foreground hover:text-foreground",
            )}
          >
            <Bookmark className="size-3.5" />
            Saved
          </button>
        </div>
        <div className="min-h-0 flex-1 overflow-auto">
          {tab === "history" ? (
            <>
              {history.length === 0 && (
                <div className="p-3 text-xs italic text-muted-foreground">
                  No history yet
                </div>
              )}
              <ul>
                {history.map((h) => (
                  <li key={h.id}>
                    <button
                      onClick={() => setCommand(h.command)}
                      className="group flex w-full items-start gap-2 border-b border-border/50 px-2 py-1.5 text-left transition-colors hover:bg-accent/60"
                    >
                      <span
                        className={cn(
                          "mt-1 size-1.5 shrink-0 rounded-full",
                          h.ok ? "bg-success" : "bg-destructive",
                        )}
                      />
                      <span className="line-clamp-2 min-w-0 flex-1 truncate font-mono text-[11px]">
                        {h.command}
                      </span>
                    </button>
                  </li>
                ))}
              </ul>
              {history.length > 0 && (
                <div className="p-2">
                  <Button
                    size="sm"
                    variant="ghost"
                    className="w-full text-xs text-muted-foreground"
                    onClick={clear}
                  >
                    <Trash2 className="size-3" />
                    Clear history
                  </Button>
                </div>
              )}
            </>
          ) : (
            <>
              {saved.length === 0 && (
                <div className="p-3 text-xs italic text-muted-foreground">
                  No saved queries
                </div>
              )}
              <ul>
                {saved.map((s) => (
                  <li
                    key={s.id}
                    className="border-b border-border/50 px-2 py-1.5"
                  >
                    <div className="flex items-center gap-1">
                      <button
                        onClick={() => setCommand(s.command)}
                        className="min-w-0 flex-1 text-left"
                      >
                        <div className="truncate text-xs font-medium">
                          {s.name}
                        </div>
                        <div className="truncate font-mono text-[10px] text-muted-foreground">
                          {s.command}
                        </div>
                      </button>
                      <Button
                        variant="ghost"
                        size="icon"
                        className="h-6 w-6"
                        onClick={() => remove(s.id)}
                      >
                        <Trash2 className="size-3" />
                      </Button>
                    </div>
                  </li>
                ))}
              </ul>
            </>
          )}
        </div>
      </div>

      {/* Right: composer + result */}
      <div className="flex min-w-0 flex-1 flex-col">
        <div className="flex items-center gap-2 border-b border-border bg-card/40 px-3 py-2">
          <Terminal className="size-4 text-primary" />
          <div className="text-sm font-medium">Command</div>
          <span className="text-[10px] text-muted-foreground">
            ⌘/Ctrl+Enter to run
          </span>
          <div className="ml-auto flex items-center gap-2">
            <Input
              value={saveName}
              onChange={(e) => setSaveName(e.target.value)}
              placeholder="save as…"
              className="h-7 w-32 text-xs"
            />
            <Button
              size="sm"
              variant="outline"
              disabled={!saveName.trim() || !command.trim()}
              onClick={() => {
                save(saveName.trim(), command);
                setSaveName("");
                toast.success("Saved");
              }}
            >
              <Star className="size-3.5" />
              Save
            </Button>
            <Button
              size="sm"
              variant="outline"
              onClick={async () => {
                await api.resetSession();
                toast.success("Session reset");
              }}
              title="Reset interpreter session (clears locals & tags)"
            >
              <RotateCcw className="size-3.5" />
              Reset session
            </Button>
            <Button size="sm" disabled={busy} onClick={run}>
              <Play className="size-3.5" />
              Run
            </Button>
          </div>
        </div>

        <div className="relative border-b border-border">
          <Textarea
            ref={taRef}
            value={command}
            onChange={(e) => setCommand(e.target.value)}
            onKeyDown={onKey}
            spellCheck={false}
            className="min-h-32 resize-none rounded-none border-0 bg-code-bg font-mono text-[13px] focus-visible:ring-0"
          />
        </div>

        <div className="min-h-0 flex-1 overflow-auto p-4">
          {result ? (
            <div className="space-y-3">
              <div className="flex items-center gap-2">
                <Badge
                  variant={result.ok ? "default" : "destructive"}
                  className={cn(result.ok && "bg-success text-background")}
                >
                  {result.ok ? "ok" : "error"}
                </Badge>
              </div>
              {result.error && (
                <pre className="whitespace-pre-wrap rounded-md border border-destructive/40 bg-destructive/10 p-3 font-mono text-[12px] text-destructive">
                  {result.error}
                </pre>
              )}
              {result.output != null && result.output.length > 0 && (
                <div>
                  <div className="mb-1 text-[10px] uppercase tracking-wider text-muted-foreground">
                    Output
                  </div>
                  <pre className="whitespace-pre-wrap rounded-md border border-border bg-code-bg p-3 font-mono text-[12px]">
                    {result.output}
                  </pre>
                </div>
              )}
              {result.value != null && (
                <div>
                  <div className="mb-1 text-[10px] uppercase tracking-wider text-muted-foreground">
                    Value
                  </div>
                  <pre className="whitespace-pre-wrap rounded-md border border-border bg-code-bg p-3 font-mono text-[12px]">
                    {highlightPhase(result.value)}
                  </pre>
                </div>
              )}
            </div>
          ) : (
            <div className="text-center text-xs italic text-muted-foreground">
              Run a command to see output here.
            </div>
          )}
        </div>
      </div>
    </div>
  );
}