package com.phase.db.model;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import java.util.ArrayList;
import java.util.List;

/**
 * One change inside a {@link WalCommit}, addressing one exact
 * {@link SubscriptPath} (or, for a subtree kill, a prefix of paths) within
 * one global.
 *
 * <h2>Kinds</h2>
 * <pre>
 *   WRITE        : pathKey identifies the exact node written.
 *                  dataOffset/dataLength point at the type 0x01 DATA entry
 *                  holding the value's raw UTF-8 bytes (see design doc §3.5 —
 *                  values are stored as plain strings, no codec needed).
 *   POINT_KILL   : pathKey identifies the exact node tombstoned (KILL of a
 *                  single node with no descendants, or the SET ^X="" case is
 *                  NOT this — an empty string is a real value, distinct from
 *                  undefined; POINT_KILL is only emitted for an actual KILL).
 *   SUBTREE_KILL : pathKey identifies the prefix. affectedPaths holds the
 *                  exact, frozen list of every path actually tombstoned by
 *                  this kill — computed under the database lock at commit
 *                  time (see PhaseDB.Transaction.killSubtree), not
 *                  re-derived at replay time by re-running the range query.
 *                  This list is what makes replay byte-for-byte faithful to
 *                  the live execution even though storage is "compact" in
 *                  the sense that no individual DATA/tombstone entry exists
 *                  per affected path — the cost of a subtree kill is paid
 *                  once, in this one list, not duplicated across N entries.
 * </pre>
 *
 * <p>Design note on why {@code affectedPaths} is still a list (not just the
 * prefix) despite the goal of compactness: a kill's effective scope can only
 * be correctly determined by looking at which paths were actually live in
 * the index at the exact moment the surrounding transaction took the
 * database lock for commit (see design doc §3.7's documented advisory-lock
 * race). Computing that list once, under the lock, and freezing it into the
 * WAL entry is what makes replay reproduce history exactly rather than
 * approximately — replay must not re-run the subtree query against its own
 * in-progress index, since that index's state at the point of replaying
 * this entry is guaranteed (by strictly-ordered, single-threaded replay) to
 * equal the live index's state at commit time anyway, so storing the frozen
 * list costs nothing replay couldn't already derive — but deriving it again
 * would be silently relying on that equivalence rather than recording the
 * actual fact. The list is the source of truth; replay applies it directly.
 */
@JsonIgnoreProperties(ignoreUnknown = true)
public class WalChange {

    public enum Kind { WRITE, POINT_KILL, SUBTREE_KILL }

    public String  global;
    public Kind    kind;
    /** Encoded via {@link SubscriptPathCodec#encode}; decode with {@link #path()}. */
    public String  pathKey;
    public long    dataOffset;
    public int     dataLength;
    /** Only populated for {@code SUBTREE_KILL}; each entry is an encoded path key. */
    public List<String> affectedPaths;

    public WalChange() {}

    private WalChange(String global, Kind kind, String pathKey, long dataOffset, int dataLength,
                       List<String> affectedPaths) {
        this.global        = global;
        this.kind          = kind;
        this.pathKey       = pathKey;
        this.dataOffset    = dataOffset;
        this.dataLength    = dataLength;
        this.affectedPaths = affectedPaths;
    }

    public static WalChange write(String global, SubscriptPath path, long off, int len) {
        return new WalChange(global, Kind.WRITE, SubscriptPathCodec.encode(path), off, len, null);
    }

    public static WalChange pointKill(String global, SubscriptPath path) {
        return new WalChange(global, Kind.POINT_KILL, SubscriptPathCodec.encode(path), 0, 0, null);
    }

    /**
     * @param prefix         the killed prefix, for diagnostics/display
     * @param affectedPaths  every path actually tombstoned, frozen at commit
     *                       time under the database lock (see class javadoc)
     */
    public static WalChange subtreeKill(String global, SubscriptPath prefix,
                                         List<SubscriptPath> affectedPaths) {
        List<String> encoded = new ArrayList<>(affectedPaths.size());
        for (SubscriptPath p : affectedPaths) encoded.add(SubscriptPathCodec.encode(p));
        return new WalChange(global, Kind.SUBTREE_KILL,
            SubscriptPathCodec.encode(prefix), 0, 0, encoded);
    }

    public SubscriptPath path() { return SubscriptPathCodec.decode(pathKey); }

    public boolean isDeleteOfAnyKind() {
        return kind == Kind.POINT_KILL || kind == Kind.SUBTREE_KILL;
    }
}
