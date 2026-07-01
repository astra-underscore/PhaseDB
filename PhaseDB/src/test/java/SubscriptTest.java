import com.phase.db.model.*;
import org.junit.jupiter.api.Test;
import java.util.*;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Tests for {@link Subscript}, {@link SubscriptPath}, and
 * {@link SubscriptPathCodec} — pure logic, no I/O.
 */
class SubscriptTest {

    // -----------------------------------------------------------------------
    // Canonical-number classification
    // -----------------------------------------------------------------------

    @Test void canonicalIntegers() {
        assertNumeric("0");
        assertNumeric("1");
        assertNumeric("42");
        assertNumeric("-1");
        assertNumeric("-99");
    }

    @Test void canonicalDecimals() {
        assertNumeric("1.5");
        assertNumeric("-0.5");
        assertNumeric("0.1");
        assertNumeric("123.456");
    }

    @Test void nonCanonical_leadingZero() {
        assertString("01");
        assertString("007");
        assertString("00");
    }

    @Test void nonCanonical_leadingPlus() {
        assertString("+1");
        assertString("+0");
    }

    @Test void nonCanonical_trailingDot() {
        assertString("1.");
        assertString("0.");
    }

    @Test void nonCanonical_trailingFracZero() {
        assertString("1.0");
        assertString("1.50");
        assertString("0.10");
    }

    @Test void nonCanonical_negativeZero() {
        // "-0" is not a canonical number in M — there is only one zero
        assertString("-0");
    }

    @Test void nonCanonical_bareMinus() {
        assertString("-");
    }

    @Test void nonCanonical_bareDecimal() {
        assertString(".");
        assertString(".5");   // no integer part before decimal
        assertString("-.5");
    }

    @Test void nonCanonical_exponent() {
        assertString("1E2");
        assertString("1e2");
        assertString("1.5E10");
    }

    @Test void nonCanonical_whitespace() {
        assertString(" 1");
        assertString("1 ");
        assertString(" 0 ");
    }

    @Test void nonCanonical_emptyString() {
        assertString("");
    }

    @Test void validNegativeFraction() {
        // "-0.5" IS canonical (negative zero only excluded for the pure-integer case)
        assertNumeric("-0.5");
        assertNumeric("-0.25");
    }

    // -----------------------------------------------------------------------
    // ORDER comparator
    // -----------------------------------------------------------------------

    @Test void numericBeforeString() {
        Subscript num = Subscript.of("1");
        Subscript str = Subscript.of("A");
        assertTrue(Subscript.ORDER.compare(num, str) < 0);
        assertTrue(Subscript.ORDER.compare(str, num) > 0);
    }

    @Test void numericsSortNumerically() {
        // 9 < 10 numerically, not "10" < "9" lexicographically
        Subscript nine = Subscript.of("9");
        Subscript ten  = Subscript.of("10");
        assertTrue(Subscript.ORDER.compare(nine, ten) < 0);
        assertTrue(Subscript.ORDER.compare(ten, nine) > 0);
    }

    @Test void negativeNumericsSortNumerically() {
        Subscript negTwo  = Subscript.of("-2");
        Subscript negOne  = Subscript.of("-1");
        Subscript zero    = Subscript.of("0");
        assertTrue(Subscript.ORDER.compare(negTwo, negOne) < 0);
        assertTrue(Subscript.ORDER.compare(negOne, zero)   < 0);
    }

    @Test void stringsWithNumericLookSortLexicographically() {
        // "1.0" and "01" are both strings — lexicographic order
        Subscript s01  = Subscript.of("01");
        Subscript s10  = Subscript.of("1.0");
        // "01" < "1.0" lex (compare char by char: '0' < '1')
        assertTrue(Subscript.ORDER.compare(s01, s10) < 0);
    }

    @Test void nonCanonicalNumericLookStringSortsAfterAllNumerics() {
        // "1.0" is a string, so it sorts after canonical number "999"
        Subscript big   = Subscript.of("999");
        Subscript faux  = Subscript.of("1.0");   // looks small numerically but is a string
        assertTrue(Subscript.ORDER.compare(big, faux) < 0);  // numeric before string
    }

    @Test void orderEqualForSameCanonicalValue() {
        assertEquals(0, Subscript.ORDER.compare(Subscript.of("1"), Subscript.of("1")));
        assertEquals(0, Subscript.ORDER.compare(Subscript.of("A"), Subscript.of("A")));
    }

    // -----------------------------------------------------------------------
    // SubscriptPath ordering invariant
    // -----------------------------------------------------------------------

    @Test void ancestorSortsBeforeDescendant() {
        SubscriptPath parent = SubscriptPath.ofStrings("id1");
        SubscriptPath child  = SubscriptPath.ofStrings("id1", "LINES");
        SubscriptPath grandchild = SubscriptPath.ofStrings("id1", "LINES", "1");

        assertTrue(parent.compareTo(child)      < 0, "parent < child");
        assertTrue(child.compareTo(grandchild)  < 0, "child < grandchild");
        assertTrue(parent.compareTo(grandchild) < 0, "parent < grandchild");
    }

    @Test void siblingsOrdered() {
        SubscriptPath a = SubscriptPath.ofStrings("id1");
        SubscriptPath b = SubscriptPath.ofStrings("id2");
        assertTrue(a.compareTo(b) < 0);
        assertTrue(b.compareTo(a) > 0);
    }

    @Test void numericSubscriptSortsBeforeStringSubscript() {
        // ^X(1) < ^X("A") — numeric keys sort before string keys at the same depth
        SubscriptPath num = SubscriptPath.of(List.of(Subscript.of("1")));
        SubscriptPath str = SubscriptPath.of(List.of(Subscript.of("A")));
        assertTrue(num.compareTo(str) < 0);
    }

    @Test void subtreeUpperBoundSortsAfterAllDescendants() {
        SubscriptPath parent   = SubscriptPath.ofStrings("id1");
        SubscriptPath child    = SubscriptPath.ofStrings("id1", "LINES");
        SubscriptPath deepKid  = SubscriptPath.ofStrings("id1", "LINES", "1");
        SubscriptPath sibling  = SubscriptPath.ofStrings("id2");    // next sibling
        SubscriptPath upper    = parent.subtreeUpperBound();

        assertTrue(upper.compareTo(parent)   > 0, "upper > parent itself");
        assertTrue(upper.compareTo(child)    > 0, "upper > direct child");
        assertTrue(upper.compareTo(deepKid)  > 0, "upper > deep grandchild");
        assertTrue(upper.compareTo(sibling)  < 0, "upper < sibling (id2)");
    }

    @Test void subtreeRangeContainsExactlySubtree() {
        // Build a sorted map with several paths and verify subMap gives the right set
        TreeMap<SubscriptPath, String> map = new TreeMap<>();
        SubscriptPath parent     = SubscriptPath.ofStrings("orders", "1");
        SubscriptPath childLines = SubscriptPath.ofStrings("orders", "1", "LINES");
        SubscriptPath childQty   = SubscriptPath.ofStrings("orders", "1", "QTY");
        SubscriptPath sibling    = SubscriptPath.ofStrings("orders", "2");
        SubscriptPath deep       = SubscriptPath.ofStrings("orders", "1", "LINES", "1");

        map.put(parent, "P"); map.put(childLines, "L"); map.put(childQty, "Q");
        map.put(sibling, "S"); map.put(deep, "D");

        NavigableMap<SubscriptPath, String> subtree =
            map.subMap(parent, true, parent.subtreeUpperBound(), false);

        assertTrue(subtree.containsKey(parent),     "includes parent itself");
        assertTrue(subtree.containsKey(childLines), "includes child");
        assertTrue(subtree.containsKey(childQty),   "includes sibling child");
        assertTrue(subtree.containsKey(deep),        "includes deep grandchild");
        assertFalse(subtree.containsKey(sibling),   "excludes sibling");
    }

    // -----------------------------------------------------------------------
    // SubscriptPath utilities
    // -----------------------------------------------------------------------

    @Test void isPrefixOf() {
        SubscriptPath p   = SubscriptPath.ofStrings("a", "b");
        SubscriptPath ext = SubscriptPath.ofStrings("a", "b", "c");
        SubscriptPath unrelated = SubscriptPath.ofStrings("x");

        assertTrue(p.isPrefixOf(p));           // reflexive
        assertTrue(p.isPrefixOf(ext));
        assertFalse(p.isPrefixOf(unrelated));
        assertFalse(ext.isPrefixOf(p));        // longer is not prefix of shorter
    }

    @Test void depth() {
        assertEquals(0, SubscriptPath.ROOT.depth());
        assertEquals(1, SubscriptPath.ofStrings("a").depth());
        assertEquals(3, SubscriptPath.ofStrings("a","b","c").depth());
    }

    @Test void parentChain() {
        SubscriptPath path = SubscriptPath.ofStrings("a", "b", "c");
        SubscriptPath p1   = path.parent();
        SubscriptPath p2   = p1.parent();

        assertEquals(SubscriptPath.ofStrings("a", "b"), p1);
        assertEquals(SubscriptPath.ofStrings("a"),      p2);
        assertEquals(SubscriptPath.ROOT, p2.parent());   // depth-1 parent() == ROOT (zero segments)
        assertNull(SubscriptPath.ROOT.parent());          // ROOT has no parent at all
    }

    @Test void parentOfDepth1IsRoot() {
        // SubscriptPath.ofStrings("a").parent() should equal ROOT (zero segments)
        SubscriptPath parent = SubscriptPath.ofStrings("a").parent();
        assertEquals(SubscriptPath.ROOT, parent);
    }

    @Test void childAppends() {
        SubscriptPath base  = SubscriptPath.ofStrings("a");
        SubscriptPath child = base.child(Subscript.of("b"));
        assertEquals(SubscriptPath.ofStrings("a", "b"), child);
    }

    // -----------------------------------------------------------------------
    // SubscriptPathCodec round-trip
    // -----------------------------------------------------------------------

    @Test void codecRoundTrip_singleNumeric() {
        SubscriptPath path = SubscriptPath.of(List.of(Subscript.of("42")));
        assertEquals(path, SubscriptPathCodec.decode(SubscriptPathCodec.encode(path)));
    }

    @Test void codecRoundTrip_singleString() {
        SubscriptPath path = SubscriptPath.ofStrings("ORDERS");
        assertEquals(path, SubscriptPathCodec.decode(SubscriptPathCodec.encode(path)));
    }

    @Test void codecRoundTrip_multiSegment() {
        SubscriptPath path = SubscriptPath.of(List.of(
            Subscript.of("42"), Subscript.of("LINES"), Subscript.of("3")));
        assertEquals(path, SubscriptPathCodec.decode(SubscriptPathCodec.encode(path)));
    }

    @Test void codecPreservesStringVsNumericDistinction() {
        // "1.0" is a string (non-canonical); "1" is a number.
        // They must survive the round-trip as the same kind.
        SubscriptPath numPath = SubscriptPath.of(List.of(Subscript.of("1")));
        SubscriptPath strPath = SubscriptPath.of(List.of(Subscript.of("1.0")));

        SubscriptPath numRT = SubscriptPathCodec.decode(SubscriptPathCodec.encode(numPath));
        SubscriptPath strRT = SubscriptPathCodec.decode(SubscriptPathCodec.encode(strPath));

        assertTrue(numRT.first() instanceof NumericSub, "1 stays numeric after round-trip");
        assertTrue(strRT.first() instanceof StringSub,  "1.0 stays string after round-trip");
        assertNotEquals(numRT, strRT, "1 and 1.0 are distinct after round-trip");
    }

    @Test void codecRoundTrip_root() {
        assertEquals(SubscriptPath.ROOT,
            SubscriptPathCodec.decode(SubscriptPathCodec.encode(SubscriptPath.ROOT)));
    }

    // -----------------------------------------------------------------------
    // Helpers
    // -----------------------------------------------------------------------

    private void assertNumeric(String s) {
        assertInstanceOf(NumericSub.class, Subscript.of(s),
            "Expected '" + s + "' to be classified as canonical numeric");
    }

    private void assertString(String s) {
        assertInstanceOf(StringSub.class, Subscript.of(s),
            "Expected '" + s + "' to be classified as a string subscript");
    }
}
