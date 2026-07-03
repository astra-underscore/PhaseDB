/**
 * theme.jsx — Phase Console shared design tokens and UI primitives.
 *
 * Plain inline-style tokens and a handful of hand-rolled components (Btn,
 * Badge, Card, EmptyState) — no Tailwind, no UI kit, nothing else to
 * configure. Kept in its own module so PhaseConsole.jsx can stay focused on
 * the tree view / inspector / command console layout.
 */

import React, { useState, useEffect, useLayoutEffect } from "react";

// ── Palettes ──────────────────────────────────────────────────────────────

export const DARK = {
  bg: "#0A0B22",
  bgPanel: "#111330",
  bgCard: "#161839",
  bgCardHover: "#1D2049",
  bgInset: "#0C0D26",
  border: "rgba(255,255,255,0.08)",
  borderStrong: "rgba(255,255,255,0.16)",
  text: "#F2F1F9",
  textDim: "#9C9DC8",
  textFaint: "#63648F",
  tint1: "rgba(255,255,255,0.05)",
  tint2: "rgba(255,255,255,0.12)",
  tint3: "rgba(255,255,255,0.24)",
  violet: "#8B5CF6",
  violetSoft: "rgba(139,92,246,0.14)",
  violetBorder: "rgba(139,92,246,0.32)",
  focusRing: "rgba(139,92,246,0.22)",
  indigo: "#4F46E5",
  indigoSoft: "rgba(79,70,229,0.12)",
  indigoBorder: "rgba(79,70,229,0.3)",
  indigoText: "#B4ADFB",
  cream: "#F5E7A3",
  creamSoft: "rgba(245,231,163,0.14)",
  creamBorder: "rgba(245,231,163,0.35)",
  success: "#3DD68C",
  successSoft: "rgba(61,214,140,0.12)",
  successBorder: "rgba(61,214,140,0.32)",
  danger: "#F2697A",
  dangerSoft: "rgba(242,105,122,0.12)",
  dangerBorder: "rgba(242,105,122,0.35)",
  accentText: "#15112B",
  dangerText: "#2A0B10",
  codeText: "#C9CBEE",
  scrim: "rgba(5,6,18,0.6)",
  syntaxKeyword: "#22D3EE",
  syntaxDml: "#F472B6",
  syntaxDot: "#10B981",
  syntaxPseudo: "#F5E7A3",
  syntaxOperator: "#F87171",
  syntaxString: "#34D399",
  syntaxNumber: "#60A5FA",
  syntaxControl: "#22D3EE",
};

export const LIGHT = {
  bg: "#F5F4FA",
  bgPanel: "#FFFFFF",
  bgCard: "#FFFFFF",
  bgCardHover: "#F1EEFB",
  bgInset: "#F1EFF8",
  border: "rgba(24,16,64,0.10)",
  borderStrong: "rgba(24,16,64,0.20)",
  text: "#1B1A35",
  textDim: "#5B5B82",
  textFaint: "#8C8CAD",
  tint1: "rgba(20,16,60,0.045)",
  tint2: "rgba(20,16,60,0.09)",
  tint3: "rgba(20,16,60,0.16)",
  violet: "#7C3AED",
  violetSoft: "rgba(124,58,237,0.10)",
  violetBorder: "rgba(124,58,237,0.3)",
  focusRing: "rgba(124,58,237,0.2)",
  indigo: "#4338CA",
  indigoSoft: "rgba(67,56,202,0.09)",
  indigoBorder: "rgba(67,56,202,0.26)",
  indigoText: "#4338CA",
  cream: "#92720A",
  creamSoft: "rgba(202,138,4,0.12)",
  creamBorder: "rgba(202,138,4,0.3)",
  success: "#15803D",
  successSoft: "rgba(21,128,61,0.1)",
  successBorder: "rgba(21,128,61,0.3)",
  danger: "#DC2626",
  dangerSoft: "rgba(220,38,38,0.08)",
  dangerBorder: "rgba(220,38,38,0.3)",
  accentText: "#FFFFFF",
  dangerText: "#FFFFFF",
  codeText: "#3B3A66",
  scrim: "rgba(20,16,50,0.4)",
  syntaxKeyword: "#0891B2",
  syntaxDml: "#C026D3",
  syntaxDot: "#16A34A",
  syntaxPseudo: "#B45309",
  syntaxOperator: "#DC2626",
  syntaxString: "#059669",
  syntaxNumber: "#2563EB",
  syntaxControl: "#0891B2",
};

// ── Helpers ───────────────────────────────────────────────────────────────

export function hexA(hex, alpha) {
  const h = hex.replace("#", "");
  const r = parseInt(h.substring(0, 2), 16);
  const g = parseInt(h.substring(2, 4), 16);
  const b = parseInt(h.substring(4, 6), 16);
  return "rgba(" + r + "," + g + "," + b + "," + alpha + ")";
}

export function systemPrefersDark() {
  return (
    typeof window !== "undefined" &&
    window.matchMedia &&
    window.matchMedia("(prefers-color-scheme: dark)").matches
  );
}

// ── Mutable token object ──────────────────────────────────────────────────
//
// A single shared mutable object seeded at module-evaluation time.
// useTheme() mutates it in place and forces a re-render of the root;
// every other component reads C.xxx at render time and therefore always
// sees the current palette without needing context or prop-drilling.
//
// Because ES modules are singletons, both PhaseDBConsole.jsx and
// QueryBuilder.jsx import the *same* C object — mutations made by
// useTheme() in the root are immediately visible everywhere.

export const C = Object.assign({}, systemPrefersDark() ? DARK : LIGHT);

// ── Theme subscriber registry ─────────────────────────────────────────────
//
// useTheme() is called once at the app root. When C changes it calls
// notifyThemeSubscribers() so every component that called useThemeVersion()
// also re-renders with the new palette — without needing React context.

const _themeListeners = new Set();

function notifyThemeSubscribers() {
  _themeListeners.forEach((fn) => fn());
}

/**
 * Subscribe a component to theme changes.
 * Call once at the top of any component that reads C directly in its render
 * body (e.g. QueryBuilder, which lives outside the PhaseDBConsole tree but
 * still needs to re-render when the user switches between light and dark).
 *
 * Returns nothing — the hook purely forces a re-render when C mutates.
 */
export function useThemeVersion() {
  const [, bump] = useState(0);
  useEffect(() => {
    const fn = () => bump((n) => n + 1);
    _themeListeners.add(fn);
    return () => _themeListeners.delete(fn);
  }, []);
}

// ── Theme hook ────────────────────────────────────────────────────────────

export function useTheme() {
  const [mode, setMode] = useState("system"); // "system" | "light" | "dark"
  const [systemDark, setSystemDark] = useState(systemPrefersDark);
  const [, bump] = useState(0);

  useEffect(() => {
    if (typeof window === "undefined" || !window.matchMedia) return;
    const mq = window.matchMedia("(prefers-color-scheme: dark)");
    const handler = (e) => setSystemDark(e.matches);
    mq.addEventListener
      ? mq.addEventListener("change", handler)
      : mq.addListener(handler);
    return () => {
      mq.removeEventListener
        ? mq.removeEventListener("change", handler)
        : mq.removeListener(handler);
    };
  }, []);

  const resolvedDark = mode === "system" ? systemDark : mode === "dark";

  useLayoutEffect(() => {
    Object.assign(C, resolvedDark ? DARK : LIGHT);
    bump((n) => n + 1);
    notifyThemeSubscribers();
  }, [resolvedDark]);

  return { mode, setMode, resolvedDark };
}

// ── Style objects ─────────────────────────────────────────────────────────
//
// These use ES2015 getter properties so C.xxx is evaluated lazily at
// spread time, not when the object literal is first defined. That means
// spreading { ...inputStyle } in a render call always picks up the
// currently-active palette, even after a theme switch.

export const inputStyle = {
  flex: 1,
  borderRadius: 7,
  padding: "7px 10px",
  fontSize: 13,
  fontFamily: "Inter, sans-serif",
  outline: "none",
  get background() {
    return C.bgInset;
  },
  get border() {
    return "1px solid " + C.border;
  },
  get color() {
    return C.text;
  },
};

export const iconBtnStyle = {
  background: "transparent",
  borderRadius: 7,
  width: 30,
  height: 30,
  display: "flex",
  alignItems: "center",
  justifyContent: "center",
  cursor: "pointer",
  flexShrink: 0,
  get border() {
    return "1px solid " + C.border;
  },
  get color() {
    return C.textFaint;
  },
};

export const thStyle = {
  textAlign: "left",
  padding: "10px 16px",
  fontSize: 11,
  fontWeight: 600,
  textTransform: "uppercase",
  letterSpacing: 0.5,
  get color() {
    return C.textFaint;
  },
};

export const tdStyle = {
  padding: "11px 16px",
  fontSize: 13,
  verticalAlign: "middle",
  get color() {
    return C.text;
  },
};

// ── Shared components ─────────────────────────────────────────────────────

export function Btn({
  children,
  onClick,
  variant = "ghost",
  icon: Icon,
  disabled,
  size = "md",
  style,
  type = "button",
}) {
  const sizes = { sm: "6px 10px", md: "8px 14px" };
  const base = {
    display: "inline-flex",
    alignItems: "center",
    gap: 6,
    fontFamily: "Inter, sans-serif",
    fontSize: size === "sm" ? 12.5 : 13.5,
    fontWeight: 500,
    borderRadius: 8,
    cursor: disabled ? "not-allowed" : "pointer",
    padding: sizes[size],
    border: "1px solid transparent",
    transition: "all 0.15s ease",
    whiteSpace: "nowrap",
    opacity: disabled ? 0.45 : 1,
  };
  const variants = {
    primary: {
      background: C.violet,
      color: C.accentText,
      fontWeight: 600,
      border: "1px solid " + C.violetBorder,
    },
    ghost: {
      background: "transparent",
      color: C.textDim,
      border: "1px solid " + C.border,
    },
    subtle: {
      background: C.bgCard,
      color: C.text,
      border: "1px solid " + C.border,
    },
    danger: {
      background: C.dangerSoft,
      color: C.danger,
      border: "1px solid " + C.dangerBorder,
    },
    dangerSolid: {
      background: C.danger,
      color: C.dangerText,
      fontWeight: 600,
      border: "1px solid " + C.dangerBorder,
    },
  };
  return (
    <button
      type={type}
      disabled={disabled}
      onClick={onClick}
      style={{ ...base, ...variants[variant], ...style }}
      onMouseEnter={(e) => {
        if (!disabled && variant === "ghost") {
          e.currentTarget.style.borderColor = C.borderStrong;
          e.currentTarget.style.color = C.text;
        }
      }}
      onMouseLeave={(e) => {
        if (variant === "ghost") {
          e.currentTarget.style.borderColor = C.border;
          e.currentTarget.style.color = C.textDim;
        }
      }}
    >
      {Icon && <Icon size={size === "sm" ? 13 : 14} strokeWidth={2.25} />}
      {children}
    </button>
  );
}

export function Badge({ children, tone = "neutral" }) {
  const tones = {
    neutral: { bg: C.tint1, fg: C.textDim, bd: C.border },
    cream: { bg: C.creamSoft, fg: C.cream, bd: C.creamBorder },
    violet: { bg: C.violetSoft, fg: C.violet, bd: C.violetBorder },
    success: { bg: C.successSoft, fg: C.success, bd: C.successBorder },
    danger: { bg: C.dangerSoft, fg: C.danger, bd: C.dangerBorder },
  };
  const t = tones[tone];
  return (
    <span
      style={{
        fontFamily: "JetBrains Mono, monospace",
        fontSize: 10.5,
        fontWeight: 500,
        padding: "2px 7px",
        borderRadius: 5,
        background: t.bg,
        color: t.fg,
        border: "1px solid " + t.bd,
        letterSpacing: 0.3,
        display: "inline-block",
      }}
    >
      {children}
    </span>
  );
}

export function Card({ children, style, ...rest }) {
  return (
    <div
      style={{
        background: C.bgCard,
        border: "1px solid " + C.border,
        borderRadius: 12,
        ...style,
      }}
      {...rest}
    >
      {children}
    </div>
  );
}

// logoSrc is optional — callers in PhaseDBConsole.jsx pass their imported PNG;
// QueryBuilder.jsx omits it and the img is simply not rendered.
export function EmptyState({ title, subtitle, action, logoSrc }) {
  return (
    <div
      style={{
        display: "flex",
        flexDirection: "column",
        alignItems: "center",
        justifyContent: "center",
        padding: "64px 24px",
        textAlign: "center",
      }}
    >
      {logoSrc && (
        <img
          src={logoSrc}
          alt=""
          style={{
            width: 44,
            height: 44,
            borderRadius: 12,
            objectFit: "cover",
            opacity: 0.3,
            filter: "grayscale(0.5)",
            marginBottom: 16,
          }}
        />
      )}
      <div
        style={{
          fontFamily: "Space Grotesk, sans-serif",
          fontSize: 16,
          fontWeight: 600,
          color: C.text,
          marginBottom: 6,
        }}
      >
        {title}
      </div>
      <div
        style={{
          fontSize: 13,
          color: C.textFaint,
          maxWidth: 360,
          marginBottom: action ? 18 : 0,
          lineHeight: 1.5,
        }}
      >
        {subtitle}
      </div>
      {action}
    </div>
  );
}

// ── Utility formatters ────────────────────────────────────────────────────

export function fmtBytes(n) {
  if (n < 1024) return n + " B";
  if (n < 1024 * 1024) return (n / 1024).toFixed(1) + " KB";
  if (n < 1024 * 1024 * 1024) return (n / (1024 * 1024)).toFixed(1) + " MB";
  return (n / (1024 * 1024 * 1024)).toFixed(2) + " GB";
}

export function fmtTs(iso) {
  if (!iso) return "—";
  return new Date(iso).toLocaleString(undefined, {
    year: "numeric",
    month: "short",
    day: "numeric",
    hour: "2-digit",
    minute: "2-digit",
  });
}

export function fmtNum(n) {
  return typeof n === "number" ? n.toLocaleString() : n;
}
