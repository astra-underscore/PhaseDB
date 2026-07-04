import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.phase.db.PhaseDB;
import com.phase.db.model.SubscriptPath;
import java.io.IOException;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Regression coverage for a storage-layer bug where a subtree {@code KILL}'s
 * own target path was silently excluded from the frozen
 * {@code WalChange.affectedPaths} list whenever that exact path never held
 * an own live value itself (the common "branch node" shape: only children
 * like {@code ^ORDERS(4,"STATUS")} were ever {@code SET}, never
 * {@code ^ORDERS(4)} bare). Because {@code getHistory}/{@code getAsOf}/
 * {@code getMetaAsOf} all look a change up purely by membership in that
 * frozen list, the kill became permanently invisible to that exact path's
 * own history and point-based time-travel — even though {@code $DATA} at
 * that path demonstrably changed from 10 (children only) to 0 (gone).
 *
 * <p>{@link #dataAsOfAlreadyReflectedTheKill} pins down that the *replay*
 * primitive ({@code dataAsOf}) never had this bug — only the point-based
 * lookups did — which is what made this a subtle, hard-to-notice bug rather
 * than an outright crash.
 */
public class TimeTravelHistoryTest {

    @TempDir
    Path tempDir;

    PhaseDB db;

    @BeforeEach
    void setUp() throws IOException {
        db = PhaseDB.open(tempDir.resolve("tt.db").toString());
    }

    @AfterEach
    void tearDown() throws IOException {
        db.close();
    }

    private long setAndGetTx(String global, SubscriptPath path, String value)
        throws IOException {
        try (PhaseDB.Transaction tx = db.beginTransaction()) {
            tx.set(global, path, value);
            tx.commit();
        }
        return db.currentTxId();
    }

    @Test
    void subtreeKillOfBranchNodeAppearsInItsOwnHistory() throws IOException {
        SubscriptPath child1 = SubscriptPath.ofStrings("1", "NAME");
        SubscriptPath child2 = SubscriptPath.ofStrings("1", "CITY");
        SubscriptPath branch = SubscriptPath.ofStrings("1");

        setAndGetTx("B", child1, "x");
        setAndGetTx("B", child2, "y");
        // ^B(1) itself was never SET bare — only its children were — so it
        // has $DATA=10 (children only), never $DATA=1/11.
        assertEquals(10, db.data("B", branch));

        db.killSubtree("B", branch);
        long tx3 = db.currentTxId();
        assertEquals(0, db.data("B", branch), "killed subtree must be gone");

        List<Map<String, Object>> history = db.getHistory("B", branch);
        assertFalse(
            history.isEmpty(),
            "a branch node's own KILL must appear in ITS OWN history, " +
                "even though it never held an own value"
        );
        Map<String, Object> last = history.get(history.size() - 1);
        assertEquals(tx3, ((Number) last.get("tx")).longValue());
        assertEquals(Boolean.TRUE, last.get("deleted?"));
    }

    @Test
    void asOfReflectsBranchNodeExistenceAroundTheKill() throws IOException {
        SubscriptPath child = SubscriptPath.ofStrings("1", "NAME");
        SubscriptPath branch = SubscriptPath.ofStrings("1");

        long tx1 = setAndGetTx("B", child, "x");
        db.killSubtree("B", branch);
        long tx2 = db.currentTxId();

        assertEquals(10, db.dataAsOf("B", branch, tx1, null));
        assertEquals(0, db.dataAsOf("B", branch, tx2, null));
    }

    @Test
    void dataAsOfAlreadyReflectedTheKill() throws IOException {
        // This primitive is structural (full-replay derived), not
        // point-based — it never had the bug. Kept as a sanity check that
        // the two code paths now agree.
        SubscriptPath child = SubscriptPath.ofStrings("1", "NAME");
        SubscriptPath branch = SubscriptPath.ofStrings("1");

        long tx1 = setAndGetTx("B", child, "x");
        db.killSubtree("B", branch);
        long tx2 = db.currentTxId();

        assertTrue(db.dataAsOf("B", branch, tx1, null) >= 10);
        assertEquals(0, db.dataAsOf("B", branch, tx2, null));
    }

    @Test
    void subtreeKillStillCorrectWhenPrefixItselfHadAnOwnValue()
        throws IOException {
        // Regression guard: when the prefix DID have its own live value
        // (state 11), it must not be double-counted in affectedPaths.
        SubscriptPath branch = SubscriptPath.ofStrings("1");
        SubscriptPath child = SubscriptPath.ofStrings("1", "NAME");

        setAndGetTx("C", branch, "own-value");
        setAndGetTx("C", child, "child-value");
        assertEquals(11, db.data("C", branch));

        int killedCount = db.killSubtree("C", branch);
        assertEquals(
            2,
            killedCount,
            "exactly the two genuinely-live paths (branch + child) were destroyed"
        );

        List<Map<String, Object>> history = db.getHistory("C", branch);
        assertFalse(history.isEmpty());
        Map<String, Object> last = history.get(history.size() - 1);
        assertEquals(Boolean.TRUE, last.get("deleted?"));
    }

    @Test
    void killOfAlreadyAbsentSubtreeStaysANoOp() throws IOException {
        // No live entries anywhere under this prefix — must remain a true
        // no-op: no WAL commit, no phantom history entry.
        SubscriptPath absent = SubscriptPath.ofStrings("999");
        int killedCount = db.killSubtree("D", absent);
        assertEquals(0, killedCount);
        assertTrue(db.getHistory("D", absent).isEmpty());
    }
}
