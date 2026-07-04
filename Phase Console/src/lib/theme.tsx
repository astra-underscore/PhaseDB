import * as React from "react";

type ThemeMode = "light" | "dark" | "system";

interface ThemeCtx {
  mode: ThemeMode;
  resolved: "light" | "dark";
  setMode: (m: ThemeMode) => void;
}

const Ctx = React.createContext<ThemeCtx | null>(null);

const STORAGE_KEY = "phase-console.theme";

/**
 * Blocking pre-hydration script: reads the stored preference (or system pref)
 * and applies `.dark` on <html> before React renders, so there's no flash.
 */
export const themeInitScript = `
(function(){try{
  var s=localStorage.getItem(${JSON.stringify(STORAGE_KEY)})||'system';
  var m=window.matchMedia('(prefers-color-scheme: dark)').matches;
  var d=s==='dark'||(s==='system'&&m);
  if(d)document.documentElement.classList.add('dark');
  document.documentElement.style.colorScheme=d?'dark':'light';
}catch(e){}})();
`;

function resolve(mode: ThemeMode): "light" | "dark" {
  if (mode !== "system") return mode;
  if (typeof window === "undefined") return "dark";
  return window.matchMedia("(prefers-color-scheme: dark)").matches
    ? "dark"
    : "light";
}

export function ThemeProvider({ children }: { children: React.ReactNode }) {
  const [mode, setModeState] = React.useState<ThemeMode>(() => {
    if (typeof window === "undefined") return "system";
    return (localStorage.getItem(STORAGE_KEY) as ThemeMode) || "system";
  });
  const [resolved, setResolved] = React.useState<"light" | "dark">(() =>
    resolve(mode),
  );

  React.useEffect(() => {
    const r = resolve(mode);
    setResolved(r);
    document.documentElement.classList.toggle("dark", r === "dark");
    document.documentElement.style.colorScheme = r;
  }, [mode]);

  React.useEffect(() => {
    if (mode !== "system") return;
    const mq = window.matchMedia("(prefers-color-scheme: dark)");
    const onChange = () => {
      const r = resolve("system");
      setResolved(r);
      document.documentElement.classList.toggle("dark", r === "dark");
      document.documentElement.style.colorScheme = r;
    };
    mq.addEventListener("change", onChange);
    return () => mq.removeEventListener("change", onChange);
  }, [mode]);

  const setMode = React.useCallback((m: ThemeMode) => {
    localStorage.setItem(STORAGE_KEY, m);
    setModeState(m);
  }, []);

  return (
    <Ctx.Provider value={{ mode, resolved, setMode }}>{children}</Ctx.Provider>
  );
}

export function useTheme() {
  const c = React.useContext(Ctx);
  if (!c) throw new Error("useTheme must be used inside <ThemeProvider>");
  return c;
}