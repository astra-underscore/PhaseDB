import com.phase.db.model.*;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import java.util.*;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Tests for {@link GlobalRanges} — the subtree-range and immediate-children
 * primitives that {@code KILL} and {@code $ORDER} are built on.
 *
 * Uses a hand-built {@code NavigableMap<SubscriptPath, String>} (the value
 * type doesn't matter for range tests) so the tests have no I/O dependency.
 */
class GlobalRangesTest {

    // ^PATIENT tree:
    //   PATIENT("101")           P101
    //   PATIENT("101","NAME")    P101_NAME
    //   PATIENT("101","DOB")     P101_DOB
    //   PATIENT("101","LABS","1") P101_LABS_1
    //   PATIENT("101","LABS","2") P101_LABS_2
    //   PATIENT("102")           P102
    //   PATIENT("102","NAME")    P102_NAME

    private TreeMap<SubscriptPath, String> map;

    private static final SubscriptPath P101          = SubscriptPath.ofStrings("101");
    private static final SubscriptPath P101_NAME     = SubscriptPath.ofStrings("101", "NAME");
    private static final SubscriptPath P101_DOB      = SubscriptPath.ofStrings("101", "DOB");
    private static final SubscriptPath P101_LABS_1   = SubscriptPath.ofStrings("101", "LABS", "1");
    private static final SubscriptPath P101_LABS_2   = SubscriptPath.ofStrings("101", "LABS", "2");
    private static final SubscriptPath P102          = SubscriptPath.ofStrings("102");
    private static final SubscriptPath P102_NAME     = SubscriptPath.ofStrings("102", "NAME");

    @BeforeEach void setUp() {
        map = new TreeMap<>();
        map.put(P101,        "P101");
        map.put(P101_NAME,   "P101_NAME");
        map.put(P101_DOB,    "P101_DOB");
        map.put(P101_LABS_1, "P101_LABS_1");
        map.put(P101_LABS_2, "P101_LABS_2");
        map.put(P102,        "P102");
        map.put(P102_NAME,   "P102_NAME");
    }

    // -----------------------------------------------------------------------
    // subtree()
    // -----------------------------------------------------------------------

    @Test void subtree_includesNodeItself() {
        NavigableMap<SubscriptPath, String> sub = GlobalRanges.subtree(map, P101);
        assertTrue(sub.containsKey(P101), "subtree must include the root node itself");
    }

    @Test void subtree_includesAllDescendants() {
        NavigableMap<SubscriptPath, String> sub = GlobalRanges.subtree(map, P101);
        assertTrue(sub.containsKey(P101_NAME),   "includes direct child NAME");
        assertTrue(sub.containsKey(P101_DOB),    "includes direct child DOB");
        assertTrue(sub.containsKey(P101_LABS_1), "includes grandchild LABS/1");
        assertTrue(sub.containsKey(P101_LABS_2), "includes grandchild LABS/2");
    }

    @Test void subtree_excludesSiblings() {
        NavigableMap<SubscriptPath, String> sub = GlobalRanges.subtree(map, P101);
        assertFalse(sub.containsKey(P102),      "must not include sibling 102");
        assertFalse(sub.containsKey(P102_NAME), "must not include sibling's child");
    }

    @Test void subtree_exactSize() {
        NavigableMap<SubscriptPath, String> sub = GlobalRanges.subtree(map, P101);
        assertEquals(5, sub.size(), "P101 subtree = P101 + NAME + DOB + LABS/1 + LABS/2");
    }

    @Test void subtree_ofLeafIsJustTheLeaf() {
        NavigableMap<SubscriptPath, String> sub = GlobalRanges.subtree(map, P101_NAME);
        assertEquals(1, sub.size());
        assertTrue(sub.containsKey(P101_NAME));
    }

    @Test void subtree_ofAbsentPrefixIsEmpty() {
        SubscriptPath absent = SubscriptPath.ofStrings("999");
        NavigableMap<SubscriptPath, String> sub = GlobalRanges.subtree(map, absent);
        assertTrue(sub.isEmpty());
    }

    @Test void subtree_isMutableLiveView() {
        // Removing an entry via the subtree view should propagate to the backing map
        NavigableMap<SubscriptPath, String> sub = GlobalRanges.subtree(map, P101);
        sub.remove(P101_NAME);
        assertFalse(map.containsKey(P101_NAME), "removal via subtree view must propagate");
        assertTrue(map.containsKey(P101),       "other entries in the subtree must survive");
    }

    @Test void subtree_orderedBySubscriptPathOrder() {
        NavigableMap<SubscriptPath, String> sub = GlobalRanges.subtree(map, P101);
        // P101 < P101_DOB < P101_LABS_1 < P101_LABS_2 < P101_NAME
        // (DOB, LABS, NAME are string subscripts sorted lexicographically)
        List<SubscriptPath> keys = new ArrayList<>(sub.keySet());
        assertEquals(P101,        keys.get(0));
        // DOB < LABS < NAME lexicographically
        assertEquals(P101_DOB,    keys.get(1));
        assertEquals(P101_LABS_1, keys.get(2));
        assertEquals(P101_LABS_2, keys.get(3));
        assertEquals(P101_NAME,   keys.get(4));
    }

    // -----------------------------------------------------------------------
    // immediateChildren()
    // -----------------------------------------------------------------------

    @Test void immediateChildren_doesNotIncludeParent() {
        NavigableMap<SubscriptPath, String> kids = GlobalRanges.immediateChildren(map, P101);
        assertFalse(kids.containsKey(P101), "parent P101 itself must not be included");
    }

    @Test void immediateChildren_includesDirectChildren() {
        NavigableMap<SubscriptPath, String> kids = GlobalRanges.immediateChildren(map, P101);
        assertTrue(kids.containsKey(P101_NAME), "includes NAME");
        assertTrue(kids.containsKey(P101_DOB),  "includes DOB");
    }

    @Test void immediateChildren_excludesGrandchildren() {
        NavigableMap<SubscriptPath, String> kids = GlobalRanges.immediateChildren(map, P101);
        assertFalse(kids.containsKey(P101_LABS_1), "LABS/1 is a grandchild, not a child");
        assertFalse(kids.containsKey(P101_LABS_2), "LABS/2 is a grandchild, not a child");
    }

    @Test void immediateChildren_excludesSiblings() {
        NavigableMap<SubscriptPath, String> kids = GlobalRanges.immediateChildren(map, P101);
        assertFalse(kids.containsKey(P102),      "sibling 102 must not appear");
        assertFalse(kids.containsKey(P102_NAME), "sibling's child must not appear");
    }

    @Test void immediateChildren_exactSize() {
        // Direct children of 101: NAME and DOB (LABS counts as one even though
        // it has grandchildren — wait, actually LABS itself is NOT in our map,
        // only LABS/1 and LABS/2 are. So direct children are NAME and DOB only.)
        NavigableMap<SubscriptPath, String> kids = GlobalRanges.immediateChildren(map, P101);
        assertEquals(2, kids.size(), "P101's direct children: NAME + DOB");
    }

    @Test void immediateChildren_onRootPath_returnsTopLevel() {
        // immediateChildren(ROOT) should give all depth-1 keys in the map
        NavigableMap<SubscriptPath, String> topLevel =
            GlobalRanges.immediateChildren(map, SubscriptPath.ROOT);
        assertTrue(topLevel.containsKey(P101), "top-level 101 is a child of ROOT");
        assertTrue(topLevel.containsKey(P102), "top-level 102 is a child of ROOT");
        // None of the nested paths should appear
        assertFalse(topLevel.containsKey(P101_NAME));
        assertFalse(topLevel.containsKey(P101_LABS_1));
        assertEquals(2, topLevel.size());
    }

    @Test void immediateChildren_ofLeafIsEmpty() {
        NavigableMap<SubscriptPath, String> kids = GlobalRanges.immediateChildren(map, P101_NAME);
        assertTrue(kids.isEmpty(), "a leaf node has no children");
    }
}
