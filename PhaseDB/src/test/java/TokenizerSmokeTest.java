import com.phase.db.lang.Token;
import com.phase.db.lang.Tokenizer;
import java.util.List;

public class TokenizerSmokeTest {
    static int pass = 0, fail = 0;

    public static void main(String[] args) {
        // 1. Basic command + one-space + arg
        expect("S A=1",
            "NAME(S)@0", "SEP( )@1", "NAME(A)@2", "EQUAL(=)@3", "NUMBER(1)@4", "EOF()@5");

        // 2. Zero-arg command needs two spaces before next command
        expect("Q  W A",
            "NAME(Q)@0", "SEP(  )@1", "NAME(W)@3", "SEP( )@4", "NAME(A)@5", "EOF()@6");
        // The SEP token after Q must have length 2 (run-length is load-bearing)
        List<Token> toks = Tokenizer.tokenize("Q  W A");
        check("zero-arg cmd sep run-length == 2", toks.get(1).text.length() == 2);

        // 3. Global reference with subscripts
        expect("^ORDERS(1,\"LINES\")",
            "CARET(^)@0", "NAME(ORDERS)@1", "LPAREN(()@7", "NUMBER(1)@8", "COMMA(,)@9",
            "STRING(LINES)@10", "RPAREN())@17", "EOF()@18");

        // 4. Bracket time-travel form: ^[ adjacency (CARET immediately followed by LBRACKET, no space)
        toks = Tokenizer.tokenize("^[50]ORDERS(1)");
        check("^[ caret immediately followed by lbracket (no gap)",
            toks.get(0).type == Token.Type.CARET && toks.get(1).type == Token.Type.LBRACKET
            && toks.get(0).end == toks.get(1).start);

        // 5. '[' as ordinary contains operator elsewhere (not adjacent to ^)
        toks = Tokenizer.tokenize("\"ABC\"[\"A\"");
        check("bare [ as contains operator lexes as LBRACKET",
            toks.get(0).type == Token.Type.STRING && toks.get(1).type == Token.Type.LBRACKET);

        // 6. ]] sorts-after vs ] follows
        toks = Tokenizer.tokenize("A]]B");
        check("]] lexes as single RBRACKET2 token", toks.get(1).type == Token.Type.RBRACKET2);
        toks = Tokenizer.tokenize("A]B");
        check("] lexes as RBRACKET (follows)", toks.get(1).type == Token.Type.RBRACKET);

        // 7. String with escaped quote
        toks = Tokenizer.tokenize("\"a\"\"b\"");
        check("\"\" unescapes to a literal quote inside string",
            toks.get(0).type == Token.Type.STRING && toks.get(0).text.equals("a\"b"));

        // 8. Intrinsic function
        toks = Tokenizer.tokenize("$DATA(^X)");
        check("$DATA lexes as one INTRINSIC token including the $",
            toks.get(0).type == Token.Type.INTRINSIC && toks.get(0).text.equals("$DATA"));

        // 9. Extrinsic $$ is lexed (not crashed on) even though parser must reject it later
        toks = Tokenizer.tokenize("$$FOO^BAR(1)");
        check("$$FOO lexes as INTRINSIC token with $$ prefix preserved",
            toks.get(0).type == Token.Type.INTRINSIC && toks.get(0).text.equals("$$FOO"));

        // 10. Power operator ** vs two stars
        toks = Tokenizer.tokenize("3**2");
        check("** lexes as single STARSTAR", toks.get(1).type == Token.Type.STARSTAR);

        // 11. Comment to end of line
        toks = Tokenizer.tokenize("S A=1 ;comment here");
        boolean foundComment = false;
        for (Token t : toks) if (t.type == Token.Type.COMMENT) { foundComment = true; check("comment text excludes ;", t.text.equals("comment here")); }
        check("comment token found", foundComment);

        // 12. NOT prefix combos: '=, '<, '[
        toks = Tokenizer.tokenize("A'=B");
        check("'= lexes as SQUOTE then EQUAL", toks.get(1).type == Token.Type.SQUOTE && toks.get(2).type == Token.Type.EQUAL);

        // 13. Percent-leading name (valid per ANSI: %a-zA-Z0-9, leading char non-numeric)
        toks = Tokenizer.tokenize("%X=1");
        check("%X is a valid NAME", toks.get(0).type == Token.Type.NAME && toks.get(0).text.equals("%X"));

        // 14. Decimal number
        toks = Tokenizer.tokenize("S A=1.5");
        Token numTok = toks.get(4);
        check("1.5 lexes as one NUMBER token", numTok.type == Token.Type.NUMBER && numTok.text.equals("1.5"));

        // 15. AND / OR
        toks = Tokenizer.tokenize("A&B!C");
        check("& and ! lex correctly", toks.get(1).type == Token.Type.AMP && toks.get(3).type == Token.Type.BANG);

        System.out.println(pass + " passed, " + fail + " failed");
        if (fail > 0) System.exit(1);
    }

    static void expect(String line, String... expectedTokenStrings) {
        List<Token> toks = Tokenizer.tokenize(line);
        StringBuilder got = new StringBuilder();
        for (Token t : toks) got.append(t.toString()).append("|");
        StringBuilder want = new StringBuilder();
        for (String s : expectedTokenStrings) want.append(s).append("|");
        check("tokenize(\"" + line + "\")", got.toString().equals(want.toString()),
            "  got:  " + got + "\n  want: " + want);
    }

    static void check(String label, boolean cond) { check(label, cond, null); }
    static void check(String label, boolean cond, String detail) {
        if (cond) { pass++; System.out.println("ok: " + label); }
        else {
            fail++;
            System.out.println("FAIL: " + label);
            if (detail != null) System.out.println(detail);
        }
    }
}
