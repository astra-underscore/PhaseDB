package com.phase.db.lang;

/**
 * One lexical token from an M76 source line.
 *
 * <h2>Why whitespace is a token</h2>
 * M's command/argument grammar is whitespace-driven in a way most languages
 * don't share: a single space separates a command from its argument list; a
 * command taking zero arguments must still be followed by a space, and then
 * a <em>second</em> space before the next command on the line (see
 * {@code mumpy}'s primer, cited in the implementation notes — "commands
 * which accept zero arguments should still be followed by one space and, if
 * followed by another command... would be followed by the space that would
 * normally separate the next command and the previous command's argument
 * list"). That means run-length of consecutive spaces is semantically load
 * bearing, not incidental formatting — so the tokenizer reports
 * {@link Type#SEP} with the exact space count rather than silently
 * discarding whitespace the way most lexers do. The parser is what decides
 * "one space here means start of an argument list" vs. "two spaces here
 * means this command took no arguments, here comes the next command."
 *
 * <h2>Why {@code ^} and {@code [} are separate tokens</h2>
 * The bracket time-travel form {@code ^[expr]GLOBAL(...)} (design doc §2.1)
 * is only special when the bracket immediately follows the global sigil
 * with zero intervening characters — {@code [} is also the ordinary M
 * "contains" relational operator everywhere else in an expression. Rather
 * than have the tokenizer guess intent, it emits plain {@code CARET} and
 * {@code LBRACKET} tokens with accurate source offsets; the expression
 * parser checks adjacency (offset equality) when it sees {@code CARET} to
 * decide whether a bracket immediately follows.
 */
public final class Token {

    public enum Type {
        // Structural / whitespace
        SEP,            // one or more spaces (text = the spaces themselves; use text.length())
        COMMENT,        // ';' to end of line, text excludes the ';'
        EOL,            // end of the logical line
        EOF,

        // Literals
        NUMBER,         // digit sequence, optional single '.', e.g. "1", "1.5", "0"
        STRING,         // decoded string literal contents (quotes stripped, "" un-escaped to ")
        STRING_PART,    // part of an interpolated string (quotes stripped)
        LBRACE,         // '{' for interpolation start
        RBRACE,         // '}' for interpolation end

        // Names
        NAME,           // bare name: letters/digits/% , first char letter or '%' — could be a
                         // command word, an intrinsic-without-$, or (after caret) a global name
        LOCAL,          // local variable name (same charset as NAME; distinguished by position,
                         // not lexically — parser decides). Tokenizer always emits NAME; this
                         // enum value is reserved for parser-level reclassification, not emitted
                         // by the tokenizer itself.
        INTRINSIC,      // '$NAME' — system variable or function, e.g. $DATA, $ORDER, $TEST
        SVN,            // '^$NAME' — special variable name (e.g. future ^$LOCK, ^$JOB) — lexed
                         // but unused until such SVNs are implemented; reserved token kind.

        // Punctuation / operators
        CARET,          // '^'
        LPAREN, RPAREN, // '(' ')'
        LBRACKET, RBRACKET, // '[' ']'  (NOTE: '[' is ALSO the "contains" operator; see class doc)
        COMMA,
        COLON,          // postconditional ':' and FOR/argument-list ':' separator
        DOLLAR,         // bare '$' lead-in, consumed internally when building INTRINSIC; not
                         // normally surfaced, but kept as an enum value for completeness/errors
        EQUAL,          // '='  (SET target '=' value, and the '=' relational operator)
        PLUS, MINUS, STAR, STARSTAR, SLASH, BACKSLASH, HASH,
        UNDERSCORE,     // '_'  string concat
        SQUOTE,         // '''  unary/binary NOT prefix (e.g. '=, '<, or prefix to a truth value)
        LT, GT,         // '<' '>'
        RBRACKET2,      // ']]' "sorts after" operator, per M's SUBSCRIPT collation (Subscript.ORDER) —
                         // distinct from ']' bracket-close / "follows" (ASCII collation)
        AMP,            // '&'  logical AND
        BANG,           // '!'  logical OR
        AT,             // '@' indirection, lexed for future use; not evaluated yet
        QUESTION,       // '?' pattern match operator

        UNKNOWN
    }

    public final Type  type;
    public final String text;
    /** 0-based offset of this token's first character within the source line. */
    public final int   start;
    /** 0-based offset one past this token's last character. */
    public final int   end;

    public Token(Type type, String text, int start, int end) {
        this.type  = type;
        this.text  = text;
        this.start = start;
        this.end   = end;
    }

    public boolean is(Type t) { return type == t; }

    @Override
    public String toString() {
        return type + "(" + text + ")@" + start;
    }
}
