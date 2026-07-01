package com.phase.db.lang;

import java.util.*;

/**
 * Builds a {@link Stmt.Routine} from raw multi-line M source text: splits
 * into lines, strips/counts leading {@code '.'} dotted-block markers,
 * tokenizes and parses each line, and builds the tag → line-index map that
 * {@link Interpreter#resolveRef} depends on for {@code DO}/{@code GOTO}.
 *
 * <p>This is the seam described in {@link Tokenizer} class doc ("Multi-line
 * routine source is split into lines by the caller — the future
 * {@code Routine} loader — before reaching this class") and in
 * {@link Parser#parseLine} ("the routine loader owns splitting '....' from
 * the tag/command text"). Per design doc §1.2, routines are ultimately
 * stored as {@code PhaseDB} items keyed by routine name; this class only
 * handles the text→AST half; a thin caller (not yet written — flagged for
 * whoever wires up {@code DO TAG^ROUTINE} storage lookup) would fetch the
 * source text from {@code PhaseDB} and hand it to {@link #build}.
 */
public final class RoutineBuilder {
    private RoutineBuilder() {}

    public static Stmt.Routine build(String routineName, String sourceText) {
        String[] rawLines = (sourceText == null ? "" : sourceText).split("\n", -1);
        List<Stmt.Line> lines = new ArrayList<>(rawLines.length);
        Map<String, Integer> tags = new LinkedHashMap<>();
        String currentNamespace = null;

        for (int i = 0; i < rawLines.length; i++) {
            String raw = rawLines[i];
            int dotDepth = 0;
            int contentStart = 0;
            // Leading dots (and the single space that conventionally follows
            // them) mark bare-DO block nesting depth — see Stmt.Line.doBlockDepth.
            while (contentStart < raw.length() && raw.charAt(contentStart) == '.') {
                dotDepth++;
                contentStart++;
            }
            if (dotDepth > 0 && contentStart < raw.length() && raw.charAt(contentStart) == ' ') {
                contentStart++; // conventional separator space after the dots, not part of SEP grammar proper
            }
            String content = raw.substring(contentStart);

            List<Token> toks = Tokenizer.tokenize(content);
            Stmt.Line line = Parser.parseLine(toks, dotDepth, i + 1);
            
            for (Stmt.Statement stmt : line.statements()) {
                if (stmt instanceof Stmt.Namespace ns) {
                    currentNamespace = ns.name();
                }
            }

            if (line.tag() != null) {
                String fullTag = line.tag();
                if (currentNamespace != null) {
                    fullTag = currentNamespace + "." + fullTag;
                }
                if (tags.containsKey(fullTag)) {
                    throw new Parser.ParseException("duplicate tag '" + fullTag + "' at line " + (i + 1)
                        + " (first defined at line " + (lines.get(tags.get(fullTag)).sourceLineNumber()) + ")");
                }
                tags.put(fullTag, i);
            }
            lines.add(line);
        }
        return new Stmt.Routine(routineName, lines, tags, currentNamespace);
    }
}
