package com.phase.db.lang;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Global, process-wide registry of MACLIB macros (design doc §9.3),
 * mirroring {@link ConditionRegistry}'s own singleton shape. Populated by
 * {@code Interpreter.execDefineMacro}/{@code execDropMacro} whenever a
 * {@code DEFINE MACRO}/{@code DROP MACRO} statement runs (and, once at
 * startup, from whatever is already durably stored in {@code ^MACLIB}), and
 * consulted directly by {@link Parser} — design doc §9.3's stated
 * architectural departure: "parsing a Phase line can now depend on live
 * database state," made tolerable here specifically because the registry is
 * a cheap in-memory mirror kept in lockstep with {@code ^MACLIB} rather than
 * something the parser queries {@code PhaseDB} for directly.
 *
 * <h2>Dispatch</h2>
 * Macros are indexed by their pattern's leading literal keyword
 * (case-insensitive), with same-keyword overloads tried longest-pattern-
 * first (more total pattern tokens matched before a shorter alternative),
 * per §9.3's "longest-pattern-first" rule.
 */
public final class MacroRegistry {

    public static final MacroRegistry GLOBAL = new MacroRegistry();

    /** One token of a macro's pattern: either a literal keyword or a {@code &NAME} parameter slot. */
    public record Token(boolean isParam, String text) {}

    public record MacroDef(
        String patternText,
        List<Token> patternTokens,
        List<String> paramNames,
        Expr body
    ) {}

    private final Map<String, List<MacroDef>> byLeadWord =
        new ConcurrentHashMap<>();
    private final Map<String, MacroDef> byPattern = new ConcurrentHashMap<>();

    public MacroRegistry() {}

    /** Splits a pattern's raw text into literal/param {@link Token}s — one per whitespace-separated word. */
    public static List<Token> tokenizePattern(String patternText) {
        List<Token> tokens = new ArrayList<>();
        for (String word : patternText.trim().split("\\s+")) {
            if (word.isEmpty()) continue;
            if (word.startsWith("&")) {
                tokens.add(new Token(true, word.substring(1)));
            } else {
                tokens.add(new Token(false, word));
            }
        }
        return tokens;
    }

    public static List<String> paramNamesOf(List<Token> tokens) {
        List<String> names = new ArrayList<>();
        for (Token t : tokens) if (t.isParam()) names.add(t.text());
        return names;
    }

    public synchronized void register(MacroDef def) {
        remove(def.patternText());
        byPattern.put(def.patternText(), def);
        String lead = leadWordOf(def);
        byLeadWord
            .computeIfAbsent(lead, k -> new ArrayList<>())
            .add(def);
        byLeadWord
            .get(lead)
            .sort(
                Comparator.comparingInt(
                    (MacroDef d) -> d.patternTokens().size()
                ).reversed()
            );
    }

    public synchronized void remove(String patternText) {
        MacroDef existing = byPattern.remove(patternText);
        if (existing == null) return;
        String lead = leadWordOf(existing);
        List<MacroDef> bucket = byLeadWord.get(lead);
        if (bucket != null) bucket.removeIf(d ->
            d.patternText().equals(patternText)
        );
    }

    public boolean hasPatternStartingWith(String word) {
        List<MacroDef> bucket = byLeadWord.get(normalize(word));
        return bucket != null && !bucket.isEmpty();
    }

    /** Candidates whose pattern's first literal token equals {@code word} (case-insensitive), longest pattern first. */
    public List<MacroDef> candidatesStartingWith(String word) {
        List<MacroDef> bucket = byLeadWord.get(normalize(word));
        return bucket == null ? List.of() : List.copyOf(bucket);
    }

    public MacroDef get(String patternText) {
        return byPattern.get(patternText);
    }

    public List<MacroDef> all() {
        return List.copyOf(byPattern.values());
    }

    /** Test/reload hook: drops every registered macro (used when reloading from {@code ^MACLIB} at startup). */
    public synchronized void clear() {
        byLeadWord.clear();
        byPattern.clear();
    }

    private static String leadWordOf(MacroDef def) {
        return normalize(def.patternTokens().get(0).text());
    }

    private static String normalize(String s) {
        return s.toUpperCase(Locale.ROOT);
    }
}
