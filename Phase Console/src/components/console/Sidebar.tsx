import * as React from "react";
import { useQuery } from "@tanstack/react-query";
import { api, getApiBase } from "../../lib/api";
import { Input } from "../../components/ui/input";
import { Button } from "../../components/ui/button";
import { Badge } from "../../components/ui/badge";
import {
  Database,
  Search,
  Settings,
  RefreshCw,
  Circle,
  Sun,
  Moon,
  Monitor,
} from "lucide-react";
import { useTheme } from "../../lib/theme";
import { cn } from "../../lib/utils";
import logo from "../../static/PhaseDB_icon.png";

interface Props {
  selected: string | null;
  onSelect: (g: string | null) => void;
  onOpenSettings: () => void;
}

export function Sidebar({ selected, onSelect, onOpenSettings }: Props) {
  const [filter, setFilter] = React.useState("");
  const [apiBaseTick, setApiBaseTick] = React.useState(0);
  React.useEffect(() => {
    const on = () => setApiBaseTick((t) => t + 1);
    window.addEventListener("phase-console:api-base-changed", on);
    return () =>
      window.removeEventListener("phase-console:api-base-changed", on);
  }, []);

  const globals = useQuery({
    queryKey: ["globals", apiBaseTick],
    queryFn: () => api.globals(),
    retry: false,
  });

  const stats = useQuery({
    queryKey: ["stats", apiBaseTick],
    queryFn: () => api.stats(),
    retry: false,
    refetchInterval: 15000,
  });

  const filtered = React.useMemo(
    () =>
      (globals.data ?? []).filter((g) =>
        g.toLowerCase().includes(filter.toLowerCase()),
      ),
    [globals.data, filter],
  );

  const { mode, setMode } = useTheme();

  const online = !globals.isError && !stats.isError;

  return (
    <aside className="flex h-full w-72 shrink-0 flex-col border-r border-border bg-card/50 backdrop-blur">
      <div className="flex items-center gap-2 border-b border-border px-4 py-3">
        <div className="grid h-8 w-8 place-items-center rounded-md bg-primary/15 text-primary">
          <img src={logo} style={{ borderRadius: '5px' }}/>
        </div>
        <div className="min-w-0">
          <div className="text-sm font-semibold leading-tight">
            Phase Console
          </div>
          <div className="truncate text-[11px] text-muted-foreground">
            {getApiBase()}
          </div>
        </div>
      </div>

      <div className="flex items-center gap-2 border-b border-border px-3 py-2">
        <span className="flex items-center gap-1.5 text-xs text-muted-foreground">
          <Circle
            className={cn(
              "size-2 fill-current",
              online ? "text-success" : "text-destructive",
            )}
          />
          {online ? "connected" : "offline"}
        </span>
        <span className="ml-auto flex items-center gap-1">
          <Button
            variant="ghost"
            size="icon"
            className="h-7 w-7"
            onClick={() => {
              globals.refetch();
              stats.refetch();
            }}
            title="Refresh"
          >
            <RefreshCw className="size-3.5" />
          </Button>
          <Button
            variant="ghost"
            size="icon"
            className="h-7 w-7"
            onClick={onOpenSettings}
            title="Settings"
          >
            <Settings className="size-3.5" />
          </Button>
        </span>
      </div>

      <div className="grid grid-cols-2 gap-2 border-b border-border px-3 py-2 text-[11px]">
        <StatCell label="tx" value={stats.data?.txId ?? "—"} />
        <StatCell label="globals" value={stats.data?.globalCount ?? "—"} />
        <StatCell label="blobs" value={stats.data?.blobCount ?? "—"} />
        <StatCell
          label="size"
          value={
            stats.data ? fmtBytes(stats.data.dbFileSizeBytes) : "—"
          }
        />
      </div>

      <div className="border-b border-border p-2">
        <div className="relative">
          <Search className="absolute left-2 top-1/2 size-3.5 -translate-y-1/2 text-muted-foreground" />
          <Input
            value={filter}
            onChange={(e) => setFilter(e.target.value)}
            placeholder="Filter globals..."
            className="h-8 pl-7 text-xs"
          />
        </div>
      </div>

      <div className="min-h-0 flex-1 overflow-y-auto p-2">
        <div className="px-2 pb-1.5 pt-1 text-[10px] font-semibold uppercase tracking-wider text-muted-foreground">
          Globals
        </div>
        {globals.isLoading && (
          <div className="px-3 py-2 text-xs text-muted-foreground">
            Loading…
          </div>
        )}
        {globals.isError && (
          <div className="px-3 py-2 text-xs text-destructive">
            {(globals.error as Error).message}
          </div>
        )}
        {!globals.isLoading && filtered.length === 0 && !globals.isError && (
          <div className="px-3 py-2 text-xs text-muted-foreground">
            No globals
          </div>
        )}
        <ul className="space-y-0.5">
          {filtered.map((g) => (
            <li key={g}>
              <button
                onClick={() => onSelect(g)}
                className={cn(
                  "flex w-full items-center gap-2 rounded-md px-2 py-1.5 text-left text-sm transition-colors",
                  selected === g
                    ? "bg-primary/15 text-primary"
                    : "hover:bg-accent/60",
                )}
              >
                <span className="text-syntax-dml">^</span>
                <span className="truncate font-mono text-[13px]">{g}</span>
              </button>
            </li>
          ))}
        </ul>
      </div>

      <div className="flex items-center gap-1 border-t border-border p-2">
        <ThemeButton
          active={mode === "light"}
          onClick={() => setMode("light")}
          icon={<Sun className="size-3.5" />}
          label="Light"
        />
        <ThemeButton
          active={mode === "dark"}
          onClick={() => setMode("dark")}
          icon={<Moon className="size-3.5" />}
          label="Dark"
        />
        <ThemeButton
          active={mode === "system"}
          onClick={() => setMode("system")}
          icon={<Monitor className="size-3.5" />}
          label="Auto"
        />
      </div>
    </aside>
  );
}

function StatCell({ label, value }: { label: string; value: React.ReactNode }) {
  return (
    <div className="rounded-md border border-border/60 bg-background/50 px-2 py-1">
      <div className="text-[9px] uppercase tracking-wider text-muted-foreground">
        {label}
      </div>
      <div className="truncate font-mono text-[12px] font-medium">{value}</div>
    </div>
  );
}

function ThemeButton({
  active,
  onClick,
  icon,
  label,
}: {
  active: boolean;
  onClick: () => void;
  icon: React.ReactNode;
  label: string;
}) {
  return (
    <button
      onClick={onClick}
      className={cn(
        "flex flex-1 items-center justify-center gap-1 rounded-md px-2 py-1.5 text-[11px] transition-colors",
        active
          ? "bg-accent text-accent-foreground"
          : "text-muted-foreground hover:bg-accent/60",
      )}
    >
      {icon}
      {label}
    </button>
  );
}

function fmtBytes(n: number) {
  if (n < 1024) return `${n} B`;
  if (n < 1024 ** 2) return `${(n / 1024).toFixed(1)} KB`;
  if (n < 1024 ** 3) return `${(n / 1024 ** 2).toFixed(1)} MB`;
  return `${(n / 1024 ** 3).toFixed(2)} GB`;
}