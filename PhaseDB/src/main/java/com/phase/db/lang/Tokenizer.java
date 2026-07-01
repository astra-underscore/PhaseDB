package com.phase.db.lang;

import java.util.ArrayList;
import java.util.List;

/**
 * Tokenizes one logical M76 source line into a flat {@link Token} list.
 *
 * <h2>Scope: one line at a time</h2>
 * M's grammar (design doc §1) is fundamentally line-oriented — {@code IF}/
 * {@code FOR} scope is "rest of the current line," {@code DO}/{@code GOTO}
 * targets are line-tag-relative — so this tokenizer deliberately operates on
 * one line of source text per call. Multi-line routine source (§1.2) is
 * split into lines by the caller (the future {@code Routine} loader) before
 * reaching this class; this keeps "where does a line end" a trivial,
 * unambiguous decision made once, rather than something the tokenizer has
 * to reconstruct from embedded newlines.
 *
 * <h2>Case</h2>
 * M commands and intrinsic names are case-insensitive in real M76
 * (`WRITE` = `Write` = `write`), but local/global variable names ARE
 * case-sensitive. The tokenizer does not normalize case on any
 * {@code NAME}/{@code INTRINSIC} token — it preserves exactly what was
 * written. Case-insensitive matching of command keywords against their full
 * and abbreviated forms is the parser's job (it already has to do
 * abbreviation matching, e.g. {@code S} for {@code SET}, {@code W} for
 * {@code WRITE}, so folding case into that same lookup is the natural
 * place, not a separate lexer-level decision).
 *
 * <h2>What's NOT handled here</h2>
 * Indirection ({@code @}) is lexed as a single {@link Token.Type#AT} token
 * but not expanded — per design doc §1.3, deferred features are tracked
 * explicitly rather than silently mishandled; {@code @} just isn't
 * evaluated by anything downstream yet. Routine line-tags/labels at the
 * start of a line are NOT tokenized specially here either — a label is
 * lexically just a {@code NAME} at column 0 with no leading space; the
 * routine loader (§1.2) is what gives that position meaning.
 */
public final class Tokenizer {

    private final String src;
    private final int    len;
    private int          pos;
    private final java.util.Deque<Boolean> inInterpolation = new java.util.ArrayDeque<>();

    public Tokenizer(String line) {
        this.src = line == null ? "" : line;
        this.len = src.length();
        this.pos = 0;
    }

    /** Tokenize the whole line, always ending with exactly one EOF token. */
    public static List<Token> tokenize(String line) {
        Tokenizer t = new Tokenizer(line);
        List<Token> out = new ArrayList<>();
        Token tok;
        do {
            tok = t.next();
            out.add(tok);
        } while (tok.type != Token.Type.EOF);
        return out;
    }

    private char cur() { return pos < len ? src.charAt(pos) : '\0'; }
    private char peek(int ahead) { int p = pos + ahead; return p < len ? src.charAt(p) : '\0'; }

    private Token next() {
        if (pos >= len) return mk(Token.Type.EOF, "", pos, pos);

        char c = cur();

        if (c == ' ') return readSeparator();
        if (c == ';') return readComment();
        if (c == '"') return readString();
        if (Character.isDigit(c) || (c == '.' && Character.isDigit(peek(1)))) return readNumber();
        if (isNameStart(c)) return readName();
        if (c == '$') return readIntrinsicOrSvnDollar();

        // Single/double-character punctuation.
        int start = pos;
        switch (c) {
            case '^': pos++; return mk(Token.Type.CARET, "^", start, pos);
            case '(': pos++; return mk(Token.Type.LPAREN, "(", start, pos);
            case ')': pos++; return mk(Token.Type.RPAREN, ")", start, pos);
            case '[': pos++; return mk(Token.Type.LBRACKET, "[", start, pos);
            case ']':
                pos++;
                if (cur() == ']') { pos++; return mk(Token.Type.RBRACKET2, "]]", start, pos); }
                return mk(Token.Type.RBRACKET, "]", start, pos);
            case ',': pos++; return mk(Token.Type.COMMA, ",", start, pos);
            case ':': pos++; return mk(Token.Type.COLON, ":", start, pos);
            case '=': pos++; return mk(Token.Type.EQUAL, "=", start, pos);
            case '+': pos++; return mk(Token.Type.PLUS, "+", start, pos);
            case '-': pos++; return mk(Token.Type.MINUS, "-", start, pos);
            case '*':
                pos++;
                if (cur() == '*') { pos++; return mk(Token.Type.STARSTAR, "**", start, pos); }
                return mk(Token.Type.STAR, "*", start, pos);
            case '/': pos++; return mk(Token.Type.SLASH, "/", start, pos);
            case '\\': pos++; return mk(Token.Type.BACKSLASH, "\\", start, pos);
            case '#': pos++; return mk(Token.Type.HASH, "#", start, pos);
            case '_': pos++; return mk(Token.Type.UNDERSCORE, "_", start, pos);
            case '\'': pos++; return mk(Token.Type.SQUOTE, "'", start, pos);
            case '<': pos++; return mk(Token.Type.LT, "<", start, pos);
            case '>': pos++; return mk(Token.Type.GT, ">", start, pos);
            case '&': pos++; return mk(Token.Type.AMP, "&", start, pos);
            case '!': pos++; return mk(Token.Type.BANG, "!", start, pos);
            case '@': pos++; return mk(Token.Type.AT, "@", start, pos);
            case '?': pos++; return mk(Token.Type.QUESTION, "?", start, pos);
            case '}':
                pos++;
                if (!inInterpolation.isEmpty()) {
                    inInterpolation.pop();
                    return readStringPart(start, true);
                }
                return mk(Token.Type.UNKNOWN, "}", start, pos);
            default:
                pos++; return mk(Token.Type.UNKNOWN, String.valueOf(c), start, pos);
        }
    }

    /** Consumes a run of literal space characters; run length is the token's text length. */
    private Token readSeparator() {
        int start = pos;
        while (cur() == ' ') pos++;
        return mk(Token.Type.SEP, src.substring(start, pos), start, pos);
    }

    /** ';' to end of line. Text excludes the leading ';'. */
    private Token readComment() {
        int start = pos;
        pos++; // skip ';'
        int textStart = pos;
        pos = len; // ';' always runs to end of line — M has no block comments
        return mk(Token.Type.COMMENT, src.substring(textStart, pos), start, pos);
    }

    /**
     * Double-quoted string literal. {@code ""} inside the literal is an
     * escaped literal double-quote (M has no backslash escapes at all).
     */
    private Token readString() {
        int start = pos;
        pos++; // opening quote
        return readStringPart(start, false);
    }

    private Token readStringPart(int start, boolean isResume) {
        StringBuilder sb = new StringBuilder();
        while (true) {
            if (pos >= len) {
                // Unterminated string
                return mk(Token.Type.STRING, sb.toString(), start, pos);
            }
            char c = src.charAt(pos);
            if (c == '"') {
                if (peek(1) == '"') { sb.append('"'); pos += 2; continue; }
                pos++; // closing quote
                return mk(Token.Type.STRING, sb.toString(), start, pos);
            }
            if (c == '{') {
                if (peek(1) == '{') { sb.append('{'); pos += 2; continue; }
                // Interpolation start!
                pos++;
                inInterpolation.push(true);
                return mk(Token.Type.STRING_PART, sb.toString(), start, pos);
            }
            if (c == '}') {
                if (peek(1) == '}') { sb.append('}'); pos += 2; continue; }
                // Unescaped '}' inside string without matching '{' is just a character.
                sb.append('}'); pos++; continue;
            }
            sb.append(c);
            pos++;
        }
    }

    /** Digits, optional single '.', digits — no exponent notation at the 76 level (design doc §3.2 mirrors this for subscripts; literals follow the same grammar). */
    private Token readNumber() {
        int start = pos;
        while (Character.isDigit(cur())) pos++;
        if (cur() == '.' && Character.isDigit(peek(1))) {
            pos++;
            while (Character.isDigit(cur())) pos++;
        }
        return mk(Token.Type.NUMBER, src.substring(start, pos), start, pos);
    }

    private static boolean isNameStart(char c) {
        return Character.isLetter(c) || c == '%';
    }
    private static boolean isNameContinue(char c) {
        return Character.isLetterOrDigit(c);
    }

    /**
     * Bare name: command word, intrinsic-without-{@code $} is not a thing
     * (those always need the sigil — see {@link #readIntrinsicOrSvnDollar}),
     * local variable, or (immediately after a {@code CARET} token, which
     * this method doesn't know about — that's parser context) a global
     * name. First character must be a letter or {@code %}; subsequent
     * characters are letters or digits (no {@code %} after the first
     * position — matches the cited grammar exactly: ASCII {@code %a-zA-Z0-9}
     * with the leading character restricted to non-numeric).
     */
    private Token readName() {
        int start = pos;
        pos++; // isNameStart already validated src.charAt(pos)
        while (isNameContinue(cur())) pos++;
        return mk(Token.Type.NAME, src.substring(start, pos), start, pos);
    }

    /**
     * {@code $NAME} (intrinsic system variable or function) or {@code $$NAME}
     * (extrinsic — lexed for completeness but the parser must reject it per
     * design doc §1.3, post-76 scope) or a bare {@code $} (function-argument
     * indirection edge case — returned as {@link Token.Type#DOLLAR} and left
     * to the parser).
     */
    private Token readIntrinsicOrSvnDollar() {
        int start = pos;
        pos++; // first '$'
        if (cur() == '$') {
            // Extrinsic $$NAME — still lex the full name so the parser can
            // produce a precise "extrinsics not supported" error instead of
            // a confusing tokenization failure.
            pos++;
        }
        if (!isNameStart(cur())) {
            return mk(Token.Type.DOLLAR, src.substring(start, pos), start, pos);
        }
        int nameStart = pos;
        pos++; while (isNameContinue(cur())) pos++;
        return mk(Token.Type.INTRINSIC, src.substring(start, pos), start, pos);
        // Note: src.substring(start, pos) includes the '$'/'$$' prefix, e.g.
        // "$DATA", "$$FOO" — the parser strips/inspects the prefix itself
        // since it's the one deciding intrinsic-vs-extrinsic, not the lexer.
    }

    private Token mk(Token.Type type, String text, int start, int end) {
        return new Token(type, text, start, end);
    }
}
