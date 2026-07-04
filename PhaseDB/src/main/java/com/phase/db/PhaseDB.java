package com.phase.db;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.module.SimpleModule;
import com.phase.db.model.BlobInfo;
import com.phase.db.model.BlobMeta;
import com.phase.db.model.Checkpoint;
import com.phase.db.model.ChildInfo;
import com.phase.db.model.GlobalRanges;
import com.phase.db.model.NumericSub;
import com.phase.db.model.Revision;
import com.phase.db.model.Subscript;
import com.phase.db.model.SubscriptPath;
import com.phase.db.model.SubscriptPathCodec;
import com.phase.db.model.SubscriptPathKeyDeserializer;
import com.phase.db.model.SubscriptPathKeySerializer;
import com.phase.db.model.WalChange;
import com.phase.db.model.WalCommit;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.*;
import java.util.regex.Pattern;

/**
 * Phase DB engine — delta WAL storage model, M76 rewrite (format v4).
 *
 * <h2>File layout</h2>
 * <pre>
 *   Bytes 0–7   : magic "PHASEDB\u0004"
 *   Bytes 8–15  : long — file offset of the most recent CHECKPOINT entry
 *   Bytes 16+   : append-only typed-entry log
 *
 * Each log entry:
 *   [1 byte type] [4 byte big-endian length] [length bytes payload]
 *
 *   type 0x01  DATA        raw UTF-8 bytes of one M value (design doc §3.5 —
 *                           values are plain strings, no codec needed), or blob bytes
 *   type 0x02  WAL_COMMIT  JSON {tx, ts, changes:[WalChange, ...]} — see
 *                           {@link WalChange} for the WRITE / POINT_KILL /
 *                           SUBTREE_KILL shapes
 *   type 0x03  CHECKPOINT  JSON snapshot (latest-revision-per-path index + CAS)
 * </pre>
 *
 * <p>Bumped from format v3 ({@code PHASEDB\u0003}) because the checkpoint and
 * WAL-commit JSON shapes changed incompatibly: {@code Checkpoint.files} is now
 * keyed by {@link SubscriptPath} instead of a flat record id, and
 * {@link WalChange} addresses one exact subscript path (or, for a subtree
 * kill, a frozen set of paths) instead of one Pick-style record. Pre-v4
 * databases are not readable by this build; there is no in-place migration —
 * see the project's MIGRATION notes for the standalone conversion tool.
 *
 * <h2>Write protocol (atomic transaction)</h2>
 * <ol>
 *   <li>Append one type 0x01 DATA entry per WRITE change. Capture each
 *       entry's payload offset/length. POINT_KILL and SUBTREE_KILL changes
 *       have no DATA entry — there is nothing to write, only to mark absent.</li>
 *   <li>Append one type 0x02 WAL_COMMIT entry referencing those offsets.</li>
 *   <li>{@code fsync}. Crash here-or-later → transaction is durable.</li>
 * </ol>
 * Crash recovery discards any WAL_COMMIT whose referenced data ranges fall
 * beyond {@code raf.length()} (i.e. truncated write).
 *
 * <h2>Read protocol</h2>
 * <ol>
 *   <li>Seek to checkpoint pointer, parse the snapshot → in-memory index of
 *       latest Revision per (global, SubscriptPath).</li>
 *   <li>Scan forward from end of checkpoint; for each WAL_COMMIT, update the
 *       index. (DATA entries are skipped during replay — they're addressed by
 *       offset from the commit.)</li>
 *   <li>Point reads return {@code index.filesFor(global).get(path)};
 *       tombstones return null. {@code $DATA} additionally checks the
 *       subtree-range primitive ({@link com.phase.db.model.GlobalRanges}) for
 *       the four-state result (design doc §3.6). Full history scans the WAL
 *       from {@code historyStart[global]}.</li>
 * </ol>
 *
 * <h2>Checkpoints</h2>
 * Checkpoints are written periodically (every {@link #CHECKPOINT_INTERVAL}
 * commits, or via {@link #checkpoint()}). They bound replay cost but never
 * truncate history — old WAL entries between {@code historyStart[global]} and
 * the latest checkpoint remain queryable through {@link #getHistory}.
 *
 * <h2>Thread safety</h2>
 * Per-instance {@code lock}. Public methods are synchronized; the
 * {@link Transaction} helper holds the lock for its whole lifetime. This is
 * what makes a {@code SUBTREE_KILL}'s affected-path computation safe (design
 * doc §3.7) — it happens inside {@code Transaction.commit()}, under this
 * same lock, in the same critical section as every other expectation check,
 * so no concurrent commit can land between "compute affected paths" and
 * "apply them." The advisory, non-recursive {@code LOCK}/{@code UNLOCK}
 * mechanism (M's own {@code LOCK} command, implemented by {@link LockTable})
 * is a distinct, application-level concept layered on top of this — it does
 * not affect WAL replay correctness, only whether two routines' intended
 * operation order matches what they got. In particular, {@code killSubtree}
 * never consults the lock table — the documented §3.7 race between a
 * subtree kill and a concurrently held fine-grained descendant lock is
 * accepted as-is, not engineered around.
 */
public class PhaseDB implements Closeable {

    // -----------------------------------------------------------------------
    // Constants
    // -----------------------------------------------------------------------

    private static final String MAGIC = "PHASEDB\u0004";
    private static final int MAGIC_LEN = 8;
    private static final int OFFSET_POINTER = 8;
    private static final int DATA_START = 16;

    private static final byte TYPE_DATA = 0x01;
    private static final byte TYPE_WAL_COMMIT = 0x02;
    private static final byte TYPE_CHECKPOINT = 0x03;

    /** Auto-checkpoint cadence (commits between checkpoints). */
    private static final int CHECKPOINT_INTERVAL = 256;

    /**
     * M global-name validity: a {@code ^} sigil (stripped by callers before
     * reaching this layer — see {@link #checkGlobal}) followed by a letter,
     * then any number of letters/digits/dots (design doc §7.2: dots are
     * legal, purely cosmetic namespace-organization characters with no
     * semantic weight). Subscripts have NO such restriction at this layer —
     * {@link Subscript#of} accepts any string, by design, since M subscripts
     * are unrestricted strings. The old Pick-style {@code ID_PAT}/{@code
     * FILE_PAT} record-id regexes are gone; they were a Pick/ENGLISH
     * convention, not an M one.
     *
     * <p>A leading underscore is also legal, reserved for interpreter-
     * internal storage conventions (design doc §11.3: {@code ^_IDX_<name>},
     * {@code ^_IDXMETA}), which needs it to be a normal, valid global name
     * as far as this storage-layer check is concerned even though ordinary
     * M code is not expected to name its own globals this way.
     */
    private static final Pattern GLOBAL_PAT = Pattern.compile(
        "^_?[A-Za-z][A-Za-z0-9._]*$"
    );
    private static final int GLOBAL_MAX = 128;

    private static final ObjectMapper MAPPER = buildMapper();

    /**
     * {@code SubscriptPath} is used as a {@code Map} key inside
     * {@code Checkpoint.files}/{@code Checkpoint.truncated} (see those
     * fields' {@code @JsonSerialize(keyUsing=...)} annotations). Those
     * field-level annotations only reach the FIELD's own declared map —
     * they don't propagate into a nested map's key type, so Jackson still
     * needs a key (de)serializer registered for {@code SubscriptPath}
     * itself, globally, on the mapper. Without this module registration,
     * deserializing the inner {@code NavigableMap<SubscriptPath, Revision>}
     * fails with "Cannot find a (Map) Key deserializer for type
     * SubscriptPath".
     */
    private static ObjectMapper buildMapper() {
        ObjectMapper mapper = new ObjectMapper();
        SimpleModule module = new SimpleModule();
        module.addKeySerializer(
            SubscriptPath.class,
            new SubscriptPathKeySerializer()
        );
        module.addKeyDeserializer(
            SubscriptPath.class,
            new SubscriptPathKeyDeserializer()
        );
        mapper.registerModule(module);
        return mapper;
    }

    // -----------------------------------------------------------------------
    // State
    // -----------------------------------------------------------------------

    public final String filePath;
    private RandomAccessFile raf; // non-final: vacuum() swaps it after file replace
    private Checkpoint index; // in-memory current state
    private int commitsSinceCheckpoint = 0;
    private final Object lock = new Object();

    /** Advisory, non-recursive {@code LOCK}/{@code UNLOCK} table — design doc §3.7. */
    private final LockTable lockTable = new LockTable();

    private PhaseDB(String filePath, RandomAccessFile raf, Checkpoint index) {
        this.filePath = filePath;
        this.raf = raf;
        this.index = index;
    }

    // -----------------------------------------------------------------------
    // Open / close
    // -----------------------------------------------------------------------

    public static PhaseDB open(String path) throws IOException {
        File file = new File(path);
        if (!file.exists() || file.length() == 0) {
            if (file.getParentFile() != null) file.getParentFile().mkdirs();
            try (RandomAccessFile init = new RandomAccessFile(file, "rw")) {
                init.write(MAGIC.getBytes(StandardCharsets.UTF_8));
                init.writeLong(DATA_START); // checkpoint at byte 16
                byte[] empty = MAPPER.writeValueAsBytes(Checkpoint.empty());
                init.writeByte(TYPE_CHECKPOINT);
                init.writeInt(empty.length);
                init.write(empty);
            }
        }

        RandomAccessFile raf = new RandomAccessFile(file, "rw");
        try {
            raf.seek(0);
            byte[] magicBuf = new byte[MAGIC_LEN];
            raf.readFully(magicBuf);
            if (!MAGIC.equals(new String(magicBuf, StandardCharsets.UTF_8))) {
                raf.close();
                throw new IOException(
                    "Invalid or unsupported database file (expected M76 WAL format 'PHASEDB\\u0004'). " +
                        "Earlier 'PHASEDB\\u0003' (Pick/ENGLISH record-shaped) and 'PHASEDB\\u0002' " +
                        "(chain-based) files must be migrated with the standalone conversion tool; " +
                        "see MIGRATION.md."
                );
            }
            long cpOff = raf.readLong();
            Checkpoint cp = readCheckpointAt(raf, cpOff);

            // Replay any WAL_COMMIT entries past the checkpoint.
            long pos = cpOff + 1 + 4 + checkpointPayloadLen(raf, cpOff);
            long fileLn = raf.length();
            while (pos < fileLn) {
                EntryHeader h = readHeaderSafe(raf, pos, fileLn);
                if (h == null) break; // torn tail — ignore
                if (h.type == TYPE_WAL_COMMIT) {
                    byte[] body = new byte[h.length];
                    raf.seek(h.payloadOffset);
                    raf.readFully(body);
                    WalCommit wc;
                    try {
                        wc = MAPPER.readValue(body, WalCommit.class);
                    } catch (IOException e) {
                        break;
                    } // corrupt JSON — stop
                    if (!referencedDataValid(wc, fileLn)) break;
                    applyCommit(cp, wc);
                }
                pos = h.payloadOffset + h.length;
            }
            return new PhaseDB(path, raf, cp);
        } catch (IOException e) {
            raf.close();
            throw e;
        }
    }

    @Override
    public void close() throws IOException {
        // A real M process's locks vanish when the process terminates; the
        // calling thread is this engine's stand-in for "process" (see
        // LockTable javadoc), so mirror that here. Locks held by OTHER
        // threads against this same PhaseDB instance are untouched — only
        // the closing thread's own holds are released.
        lockTable.releaseAll(Thread.currentThread());
        synchronized (lock) {
            raf.close();
        }
    }

    // -----------------------------------------------------------------------
    // Low-level entry I/O
    // -----------------------------------------------------------------------

    private static final class EntryHeader {

        final byte type;
        final int length;
        final long payloadOffset;

        EntryHeader(byte t, int l, long o) {
            type = t;
            length = l;
            payloadOffset = o;
        }
    }

    /** WAL commit paired with the byte offset of its entry header (type byte). Used by vacuum(). */
    private record OffsetCommit(long offset, WalCommit commit) {}

    private static EntryHeader readHeaderSafe(
        RandomAccessFile raf,
        long off,
        long fileLn
    ) throws IOException {
        if (off + 5 > fileLn) return null;
        raf.seek(off);
        byte t = raf.readByte();
        int l = raf.readInt();
        if (l < 0 || off + 5L + l > fileLn) return null;
        return new EntryHeader(t, l, off + 5);
    }

    private static int checkpointPayloadLen(RandomAccessFile raf, long cpOff)
        throws IOException {
        raf.seek(cpOff + 1);
        return raf.readInt();
    }

    private static Checkpoint readCheckpointAt(RandomAccessFile raf, long off)
        throws IOException {
        raf.seek(off);
        byte t = raf.readByte();
        if (t != TYPE_CHECKPOINT) throw new IOException(
            "Checkpoint pointer does not reference a checkpoint entry"
        );
        int len = raf.readInt();
        byte[] buf = new byte[len];
        raf.readFully(buf);
        return MAPPER.readValue(buf, Checkpoint.class);
    }

    /** Append a tagged entry. Returns the offset of its payload (after the 5-byte header). */
    private long appendEntry(byte type, byte[] payload) throws IOException {
        long off = raf.length();
        raf.seek(off);
        raf.writeByte(type);
        raf.writeInt(payload.length);
        raf.write(payload);
        return off + 5;
    }

    private void fsync() throws IOException {
        raf.getFD().sync();
    }

    // -----------------------------------------------------------------------
    // Replay helpers
    // -----------------------------------------------------------------------

    private static boolean referencedDataValid(WalCommit wc, long fileLn) {
        for (WalChange c : wc.changes) {
            if (c.kind != WalChange.Kind.WRITE) continue;
            if (
                c.dataOffset < DATA_START ||
                c.dataLength < 0 ||
                c.dataOffset + c.dataLength > fileLn
            ) return false;
        }
        return true;
    }

    /**
     * Apply a WAL commit's changes to a Checkpoint index in-memory.
     *
     * <p>For a {@code SUBTREE_KILL}, this tombstones exactly the paths listed
     * in {@code c.affectedPaths} — the frozen set computed under the lock at
     * commit time (see {@link Transaction#killSubtree}) — never re-derived by
     * re-running the subtree range query against {@code cp} here. Re-deriving
     * would happen to produce the same result during ordinary in-order replay
     * (since replay reaches this point with exactly the same prior state the
     * live commit saw), but relying on that equivalence would be recording an
     * assumption instead of a fact; the explicit list is the source of truth.
     */
    private static void applyCommit(Checkpoint cp, WalCommit wc) {
        for (WalChange c : wc.changes) {
            NavigableMap<SubscriptPath, Revision> fm = cp.filesFor(c.global);
            switch (c.kind) {
                case WRITE -> fm.put(
                    c.path(),
                    new Revision(
                        c.dataOffset,
                        c.dataLength,
                        wc.tx,
                        wc.ts,
                        false
                    )
                );
                case POINT_KILL -> fm.put(
                    c.path(),
                    Revision.tombstone(wc.tx, wc.ts)
                );
                case SUBTREE_KILL -> {
                    for (String encoded : c.affectedPaths) {
                        fm.put(
                            SubscriptPathCodec.decode(encoded),
                            Revision.tombstone(wc.tx, wc.ts)
                        );
                    }
                }
            }
        }
        if (wc.tx > cp.txId) cp.txId = wc.tx;
    }

    // -----------------------------------------------------------------------
    // Checkpointing
    // -----------------------------------------------------------------------

    /** Force a checkpoint to bound replay cost. Returns the new checkpoint offset. */
    public long checkpoint() throws IOException {
        synchronized (lock) {
            return writeCheckpointLocked();
        }
    }

    private long writeCheckpointLocked() throws IOException {
        byte[] body = MAPPER.writeValueAsBytes(index);
        long off = raf.length();
        raf.seek(off);
        raf.writeByte(TYPE_CHECKPOINT);
        raf.writeInt(body.length);
        raf.write(body);
        raf.seek(OFFSET_POINTER);
        raf.writeLong(off);
        fsync();
        commitsSinceCheckpoint = 0;
        return off;
    }

    /** Return the most recent committed transaction counter. Thread-safe read. */
    public long currentTxId() {
        return index.txId;
    }

    // -----------------------------------------------------------------------
    // Write path — single-node convenience wrappers
    // -----------------------------------------------------------------------

    /** SET ^GLOBAL(path)=value, as a single-change transaction. */
    public boolean set(
        String global,
        SubscriptPath path,
        String value,
        Long expectedTx
    ) throws IOException {
        try (Transaction tx = beginTransaction()) {
            tx.set(global, path, value, expectedTx);
            tx.commit();
            return true;
        }
    }

    public boolean set(String global, SubscriptPath path, String value)
        throws IOException {
        return set(global, path, value, null);
    }

    /** KILL ^GLOBAL(path) where path has no descendants — tombstones exactly that one node. */
    public boolean pointKill(String global, SubscriptPath path, Long expectedTx)
        throws IOException {
        synchronized (lock) {
            Revision cur = currentRevision(global, path);
            if (cur == null || cur.deleted) return false;
            if (expectedTx != null && !expectedTx.equals(cur.tx)) conflictError(
                global,
                path,
                expectedTx,
                cur.tx
            );
        }
        try (Transaction tx = beginTransaction()) {
            tx.pointKill(global, path, expectedTx);
            tx.commit();
            return true;
        }
    }

    public boolean pointKill(String global, SubscriptPath path)
        throws IOException {
        return pointKill(global, path, null);
    }

    /** KILL ^GLOBAL(path) — tombstones path itself and every live descendant. */
    public int killSubtree(String global, SubscriptPath prefix)
        throws IOException {
        try (Transaction tx = beginTransaction()) {
            tx.killSubtree(global, prefix);
            tx.commit();
            return tx.lastSubtreeKillCount();
        }
    }

    // -----------------------------------------------------------------------
    // Multi-change atomic transactions
    // -----------------------------------------------------------------------

    public Transaction beginTransaction() {
        return new Transaction();
    }

    /**
     * Atomic multi-change transaction. One WAL commit, one fsync.
     *
     * <p>{@code set}/{@code pointKill} append their DATA/tombstone intent
     * immediately (cheap, and harmless to roll back — see {@link #rollback}),
     * the same pattern the pre-rewrite code used. {@code killSubtree} is
     * different: it cannot safely compute its affected-path set until inside
     * {@link #commit()}, under the same lock acquisition as every other
     * expectation/conflict check (see class-level javadoc and design doc
     * §3.7) — so it only records the intent here, and the actual subtree
     * range query + freeze happens at the start of {@code commit()}.
     *
     * <p>Holds the database lock for its lifetime — close()/commit()/rollback()
     * release it. Always use in try-with-resources.
     */
    public final class Transaction implements AutoCloseable {

        private final List<WalChange> staged = new ArrayList<>();
        /** Deferred subtree-kill intents: global → prefix. Expanded in commit(). */
        private final List<
            Map.Entry<String, SubscriptPath>
        > pendingSubtreeKills = new ArrayList<>();
        // Captured (global, path) → expectedTx for first-writer-wins validation at commit
        private final Map<String, Long> expectations = new LinkedHashMap<>();
        private boolean done = false;
        private int lastSubtreeKillCount = 0;

        private Transaction() {}

        public Transaction set(String global, SubscriptPath path, String value)
            throws IOException {
            return set(global, path, value, null);
        }

        public Transaction set(
            String global,
            SubscriptPath path,
            String value,
            Long expectedTx
        ) throws IOException {
            ensureOpen();
            checkGlobal(global);
            synchronized (lock) {
                byte[] bytes = value.getBytes(StandardCharsets.UTF_8);
                long payloadOff = appendEntry(TYPE_DATA, bytes);
                staged.add(
                    WalChange.write(global, path, payloadOff, bytes.length)
                );
                if (expectedTx != null) expectations.put(
                    expectationKey(global, path),
                    expectedTx
                );
            }
            return this;
        }

        public Transaction pointKill(String global, SubscriptPath path) {
            return pointKill(global, path, null);
        }

        public Transaction pointKill(
            String global,
            SubscriptPath path,
            Long expectedTx
        ) {
            ensureOpen();
            checkGlobal(global);
            staged.add(WalChange.pointKill(global, path));
            if (expectedTx != null) expectations.put(
                expectationKey(global, path),
                expectedTx
            );
            return this;
        }

        /**
         * Stage a subtree kill. The affected-path set is NOT computed here —
         * only the (global, prefix) intent is recorded. Expansion happens in
         * {@link #commit()}. No {@code expectedTx} parameter: a subtree kill's
         * "current state" is the whole subtree, not one revision, so
         * first-writer-wins conflict checking doesn't apply to it the same
         * way — callers needing to guard a subtree kill against concurrent
         * modification should hold an application-level {@code LOCK} on the
         * prefix instead (design doc §3.7 already documents this as the
         * accepted boundary of what storage-layer guarantees cover).
         */
        public Transaction killSubtree(String global, SubscriptPath prefix) {
            ensureOpen();
            checkGlobal(global);
            pendingSubtreeKills.add(Map.entry(global, prefix));
            return this;
        }

        public void commit() throws IOException {
            ensureOpen();
            synchronized (lock) {
                // Expand deferred subtree-kill intents now, under the same lock
                // acquisition as the conflict checks and the final apply —
                // see class javadoc for why this ordering is load-bearing.
                lastSubtreeKillCount = 0;
                for (Map.Entry<
                    String,
                    SubscriptPath
                > intent : pendingSubtreeKills) {
                    String global = intent.getKey();
                    SubscriptPath prefix = intent.getValue();
                    NavigableMap<SubscriptPath, Revision> fm = index.filesFor(
                        global
                    );
                    List<SubscriptPath> liveAffected = new ArrayList<>();
                    boolean prefixIsLive = false;
                    for (Map.Entry<
                        SubscriptPath,
                        Revision
                    > e : GlobalRanges.subtree(fm, prefix).entrySet()) {
                        if (e.getValue().isLive()) {
                            liveAffected.add(e.getKey());
                            if (e.getKey().equals(prefix)) prefixIsLive = true;
                        }
                    }
                    if (!liveAffected.isEmpty()) {
                        // The kill's own target path must always end up in the
                        // frozen affectedPaths set, even when it never held an
                        // own live value itself (the common "branch node" case,
                        // e.g. KILL ^ORDERS(4) when only ^ORDERS(4,"STATUS")
                        // etc. ever had values) — otherwise point-based history
                        // and time-travel (getHistory/getAsOf/getMetaAsOf, which
                        // look a change up purely by affectedPaths membership)
                        // can NEVER discover that ^ORDERS(4) itself transitioned
                        // from existing (via descendants, $DATA=10) to gone, even
                        // though this KILL command's literal target *is* that
                        // exact path. lastSubtreeKillCount deliberately still
                        // only counts genuinely-live paths destroyed, since the
                        // synthetic prefix inclusion isn't itself a destroyed
                        // value — it's a bookkeeping entry recording that this
                        // exact path was this kill's target.
                        List<SubscriptPath> affectedPaths = prefixIsLive
                            ? liveAffected
                            : new ArrayList<>(liveAffected);
                        if (!prefixIsLive) affectedPaths.add(prefix);
                        staged.add(
                            WalChange.subtreeKill(global, prefix, affectedPaths)
                        );
                        lastSubtreeKillCount += liveAffected.size();
                    }
                }

                // First-writer-wins validation (only applies to set/pointKill,
                // which is the only case expectedTx was ever recorded for).
                for (Map.Entry<String, Long> e : expectations.entrySet()) {
                    String[] parts = e.getKey().split("\u0000", 2);
                    SubscriptPath p = SubscriptPathCodec.decode(parts[1]);
                    Revision cur = currentRevision(parts[0], p);
                    Long curTx = cur == null ? null : cur.tx;
                    if (!Objects.equals(e.getValue(), curTx)) conflictError(
                        parts[0],
                        p,
                        e.getValue(),
                        curTx
                    );
                }

                if (staged.isEmpty()) {
                    done = true;
                    return;
                } // nothing to commit (e.g. kill of an already-absent subtree)

                long nextTx = index.txId + 1;
                String ts = nowIso();
                WalCommit wc = new WalCommit(nextTx, ts, staged);
                byte[] body = MAPPER.writeValueAsBytes(wc);
                appendEntry(TYPE_WAL_COMMIT, body);
                fsync();
                applyCommit(index, wc);
                commitsSinceCheckpoint += staged.size();
                if (
                    commitsSinceCheckpoint >= CHECKPOINT_INTERVAL
                ) writeCheckpointLocked();
                done = true;
            }
        }

        /** Count of paths tombstoned by this transaction's subtree kill(s), valid after {@link #commit()}. */
        public int lastSubtreeKillCount() {
            return lastSubtreeKillCount;
        }

        /** Discards staged changes. Data entries already appended remain as orphan bytes
         *  (harmless — no WAL commit references them). */
        public void rollback() {
            done = true;
            staged.clear();
            pendingSubtreeKills.clear();
        }

        @Override
        public void close() {
            if (!done) rollback();
        }

        private void ensureOpen() {
            if (done) throw new IllegalStateException(
                "Transaction already completed"
            );
        }
    }

    private static String expectationKey(String global, SubscriptPath path) {
        return global + "\u0000" + SubscriptPathCodec.encode(path);
    }

    // -----------------------------------------------------------------------
    // LOCK / UNLOCK — advisory, non-recursive interlock (design doc §3.7)
    // -----------------------------------------------------------------------
    //
    // This is purely an application-level cooperation mechanism: it does NOT
    // gate get/set/pointKill/killSubtree in any way, and killSubtree in
    // particular never consults it (the documented race in §3.7). "Process"
    // is modeled as the calling Thread, since PhaseDB's public API is
    // otherwise synchronous per caller.

    /**
     * {@code LOCK +^GLOBAL(path)[:timeout]} — incremental acquire. Reentrant:
     * a second acquire by the same calling thread on the same path just
     * deepens the hold, it never blocks on itself.
     *
     * @param timeoutMillis {@code null} to block indefinitely (plain
     *                      {@code LOCK +ref} with no {@code :timeout}); 0 for
     *                      a single non-blocking attempt; otherwise a max
     *                      wait in milliseconds.
     * @return true if acquired before the timeout elapsed.
     */
    public boolean lockIncrement(
        String global,
        SubscriptPath path,
        Long timeoutMillis
    ) throws InterruptedException {
        checkGlobal(global);
        return lockTable.acquire(
            Thread.currentThread(),
            global,
            path,
            timeoutMillis
        );
    }

    public boolean lockIncrement(String global, SubscriptPath path)
        throws InterruptedException {
        return lockIncrement(global, path, null);
    }

    /**
     * {@code LOCK -^GLOBAL(path)} — incremental release. A no-op if the
     * calling thread doesn't currently hold this path, exactly as real M
     * tolerates an unmatched {@code LOCK -ref}.
     */
    public void lockDecrement(String global, SubscriptPath path) {
        lockTable.release(Thread.currentThread(), global, path);
    }

    /**
     * {@code LOCK ^GLOBAL(path)[,...][:timeout]} — the bare, non-incremental
     * form. Releases every lock the calling thread currently holds, THEN
     * attempts to acquire exactly this new set as one batch (all-or-nothing).
     * Matches the 76 standard's documented deadlock-prone bare-LOCK shape;
     * see {@link LockTable#lockExclusive} for the exact rollback semantics.
     *
     * @return true iff every requested path was acquired.
     */
    public boolean lockExclusive(
        List<Map.Entry<String, SubscriptPath>> globalsAndPaths,
        Long timeoutMillis
    ) throws InterruptedException {
        for (Map.Entry<String, SubscriptPath> p : globalsAndPaths)
            checkGlobal(p.getKey());
        return lockTable.lockExclusive(
            Thread.currentThread(),
            globalsAndPaths,
            timeoutMillis
        );
    }

    /** {@code LOCK} with no arguments — release every lock the calling thread holds. */
    public void unlockAll() {
        lockTable.releaseAll(Thread.currentThread());
    }

    /** True iff the calling thread currently holds {@code ^GLOBAL(path)}. */
    public boolean isLockedByMe(String global, SubscriptPath path) {
        return lockTable.isHeldBy(Thread.currentThread(), global, path);
    }

    /** True iff any thread currently holds {@code ^GLOBAL(path)}. Diagnostic use. */
    public boolean isLocked(String global, SubscriptPath path) {
        return lockTable.isLocked(global, path);
    }

    // -----------------------------------------------------------------------
    // Read path — current state
    // -----------------------------------------------------------------------

    /**
     * GET ^GLOBAL(path) — the current live value, or {@code null} if undefined
     * (no live revision at exactly this path; this layer does not distinguish
     * "never set" from "killed" — both are {@code null} here, matching design
     * doc §2.5's single undefined concept). Values are returned as the plain
     * UTF-8 string they were stored as (§3.5) — any further M-level numeric
     * coercion on read is the evaluator's job, not this layer's.
     *
     * <p>Callers implementing a bare M read (which must throw
     * {@code <UNDEFINED VARIABLE>} on absence, per §2.5) do that check
     * themselves on a {@code null} result — this method itself never throws
     * for "undefined," since {@code PhaseDB} is a storage layer, not a
     * language-semantics layer.
     */
    public String get(String global, SubscriptPath path) throws IOException {
        synchronized (lock) {
            Revision r = currentRevision(global, path);
            if (r == null || r.deleted) return null;
            return new String(readDataBytes(r), StandardCharsets.UTF_8);
        }
    }

    public Map<String, Object> getMeta(String global, SubscriptPath path) {
        synchronized (lock) {
            Revision r = currentRevision(global, path);
            if (r == null || r.deleted) return null;
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("tx", r.tx);
            m.put("ts", r.ts);
            return m;
        }
    }

    public Long getTx(String global, SubscriptPath path) {
        synchronized (lock) {
            Revision r = currentRevision(global, path);
            return r == null ? null : r.tx;
        }
    }

    /**
     * The four-state {@code $DATA} result for {@code path} within {@code global}
     * (design doc §3.6): {@code 0} no value/no children, {@code 1} value only,
     * {@code 10} children only, {@code 11} both. Derived directly from the
     * subtree-range primitive — no separate "has children" index is kept,
     * since the range query is already O(subtree size), not O(whole global).
     */
    public int data(String global, SubscriptPath path) {
        synchronized (lock) {
            NavigableMap<SubscriptPath, Revision> fm = index.filesFor(global);
            Revision own = fm.get(path);
            boolean hasValue = own != null && own.isLive();
            boolean hasChildren = hasLiveDescendant(fm, path);
            if (hasValue && hasChildren) return 11;
            if (hasChildren) return 10;
            if (hasValue) return 1;
            return 0;
        }
    }

    private boolean hasLiveDescendant(
        NavigableMap<SubscriptPath, Revision> fm,
        SubscriptPath path
    ) {
        for (Map.Entry<SubscriptPath, Revision> e : GlobalRanges.subtree(
            fm,
            path
        ).entrySet()) {
            if (e.getKey().equals(path)) continue; // own-value entry, not a descendant
            if (e.getValue().isLive()) return true;
        }
        return false;
    }

    /**
     * {@code $ORDER(^GLOBAL(path))} — the next sibling subscript at the same
     * depth as {@code path}'s own last segment, in {@link SubscriptPath}
     * collation order, or {@code null} if {@code path} is the last sibling.
     * {@code path} itself need not currently hold a live value (M's
     * {@code $ORDER} is defined purely in terms of subscript collation, not
     * liveness of the starting point) — only the result is filtered to live
     * entries, skipping over tombstones and pure-sentinel entries.
     *
     * <h2>The empty-string starting sentinel</h2>
     * Per M convention, {@code SET I="" FOR  SET I=$ORDER(^X(I)) ...} starts
     * iteration from the empty string, meaning "before every real subscript
     * at this level, numeric or string alike." This is NOT the same claim as
     * "the empty string sorts before everything under {@link Subscript#ORDER}"
     * — a genuinely STORED subscript of {@code ""} (e.g. {@code SET ^X("")=1}
     * is legal M) still collates as an ordinary {@code StringSub}, after all
     * numerics, per Subscript.ORDER's documented rule. Conflating those two
     * would be wrong: it would silently reorder a real stored empty-string
     * subscript ahead of numeric siblings too, not just fix the traversal
     * start. So the empty-string case is handled here, structurally, as
     * "start from siblingScope's actual first entry" rather than by doing a
     * {@code tailMap} search relative to where {@code ""} itself would sort.
     *
     * <p>This walks {@code immediateChildren} of {@code path.parent()} rather
     * than the whole global, so cost is proportional to siblings scanned, not
     * to the global's total size — the laziness property design doc §3.1
     * requires.
     */
    public SubscriptPath order(String global, SubscriptPath path) {
        synchronized (lock) {
            // path.parent() returns an actual null only if path itself is the
            // zero-segment root, which is not a meaningful $ORDER starting
            // point (there is no "parent of the top level" to enumerate
            // children of) — guard it explicitly rather than letting a stray
            // call silently misbehave.
            SubscriptPath parent = path.parent();
            if (parent == null) throw new IllegalArgumentException(
                "$ORDER requires a path with at least one subscript; got the root path"
            );
            NavigableMap<SubscriptPath, Revision> fm = index.filesFor(global);
            NavigableMap<SubscriptPath, Revision> siblingScope =
                GlobalRanges.immediateChildren(fm, parent);
            boolean isStartSentinel =
                path.last() instanceof com.phase.db.model.StringSub ss &&
                ss.s().isEmpty();
            NavigableMap<SubscriptPath, Revision> scanFrom = isStartSentinel
                ? siblingScope
                : siblingScope.tailMap(path, false);
            for (Map.Entry<SubscriptPath, Revision> e : scanFrom.entrySet()) {
                if (
                    e.getValue().isLive() || hasLiveDescendant(fm, e.getKey())
                ) return e.getKey();
            }
            return null;
        }
    }

    /** Every global name with at least one entry (live or not) in the index. */
    public List<String> listGlobals() {
        synchronized (lock) {
            return new ArrayList<>(index.files.keySet());
        }
    }

    /**
     * Every live immediate child of {@code path} within {@code global}, in
     * {@link SubscriptPath} order — the batch counterpart to {@link #order},
     * which is why it exists: a tree-browsing UI needs to expand one level
     * of the sparse tree (design doc §3.1) in a single call, not walk it one
     * sibling at a time via repeated {@code $ORDER} round trips. {@code path}
     * may be {@link SubscriptPath#ROOT} to list a global's top-level
     * subscripts.
     *
     * <p>Each entry reports the same {@code $DATA}-style liveness a caller
     * would get from {@link #data} on that child, computed here rather than
     * via a second call per child (this method already has the subtree scan
     * open). A child that is only a tombstone with no live descendants
     * either (i.e. {@code $DATA} would be {@code 0}) is omitted entirely —
     * there is nothing left to browse to.
     */
    public List<ChildInfo> listChildren(String global, SubscriptPath path) {
        synchronized (lock) {
            NavigableMap<SubscriptPath, Revision> fm = index.filesFor(global);
            NavigableMap<SubscriptPath, Revision> children =
                GlobalRanges.immediateChildren(fm, path);
            List<ChildInfo> out = new ArrayList<>();
            for (Map.Entry<SubscriptPath, Revision> e : children.entrySet()) {
                Revision own = fm.get(e.getKey());
                boolean hasValue = own != null && own.isLive();
                boolean hasChildren = hasLiveDescendant(fm, e.getKey());
                if (!hasValue && !hasChildren) continue;
                out.add(new ChildInfo(e.getKey(), hasValue, hasChildren));
            }
            return out;
        }
    }

    /**
     * Time-traveled counterpart to {@link #listChildren} (handbook Part VII
     * sibling): every child of {@code path} as of {@code asOfTx}/{@code
     * asOfTs}, computed by replaying the WAL up to the cutoff into a scratch
     * {@link Checkpoint} — same replay strategy {@link #dataAsOf} already
     * uses — rather than re-deriving from live storage. This is what lets a
     * tree-browsing UI (or {@code WRITE TREE ^[expr]GLOBAL(...)}) show a
     * node's children as they existed at a past point in time, e.g. an order
     * that has since been {@code KILL}ed still appearing under {@code
     * ^ORDERS} when browsing before that kill's transaction.
     */
    public List<ChildInfo> listChildrenAsOf(
        String global,
        SubscriptPath path,
        Long asOfTx,
        Instant asOfTs
    ) throws IOException {
        synchronized (lock) {
            Checkpoint scratch = Checkpoint.empty();
            long start = index.historyStart.getOrDefault(
                global,
                (long) DATA_START
            );
            for (WalCommit wc : scanCommits(start)) {
                if (!within(wc, asOfTx, asOfTs)) break;
                applyCommit(scratch, wc);
            }
            NavigableMap<SubscriptPath, Revision> fm = scratch.filesFor(global);
            NavigableMap<SubscriptPath, Revision> children =
                GlobalRanges.immediateChildren(fm, path);
            List<ChildInfo> out = new ArrayList<>();
            for (Map.Entry<SubscriptPath, Revision> e : children.entrySet()) {
                Revision own = fm.get(e.getKey());
                boolean hasValue = own != null && own.isLive();
                boolean hasChildren = hasLiveDescendant(fm, e.getKey());
                if (!hasValue && !hasChildren) continue;
                out.add(new ChildInfo(e.getKey(), hasValue, hasChildren));
            }
            return out;
        }
    }

    /**
     * Every LIVE entry (the node's own value, if any, plus every live
     * descendant at any depth) at/under {@code prefix}, in {@link
     * SubscriptPath} order — the primitive behind the {@code WRITE TREE}
     * language extension. Unlike {@link #listChildren}/{@link
     * #listChildrenAsOf} (one level, liveness only), this walks the WHOLE
     * subtree and returns each entry's actual value, since the point is to
     * *display* a whole branch of the sparse tree, not browse it one level
     * at a time.
     */
    public List<Map.Entry<SubscriptPath, String>> dumpSubtree(
        String global,
        SubscriptPath prefix
    ) throws IOException {
        synchronized (lock) {
            NavigableMap<SubscriptPath, Revision> fm = index.filesFor(global);
            List<Map.Entry<SubscriptPath, String>> out = new ArrayList<>();
            for (Map.Entry<SubscriptPath, Revision> e : GlobalRanges.subtree(
                fm,
                prefix
            ).entrySet()) {
                Revision r = e.getValue();
                if (!r.isLive()) continue;
                out.add(
                    Map.entry(
                        e.getKey(),
                        new String(readDataBytes(r), StandardCharsets.UTF_8)
                    )
                );
            }
            return out;
        }
    }

    /**
     * Time-traveled counterpart to {@link #dumpSubtree}: the whole subtree's
     * live entries as of {@code asOfTx}/{@code asOfTs}, via the same
     * scratch-{@link Checkpoint} replay {@link #dataAsOf}/{@link
     * #listChildrenAsOf} use. This is what makes {@code WRITE TREE
     * ^[100]ORDERS(4)} show order 4's fields as they stood at tx 100 even
     * though the order was killed later.
     */
    public List<Map.Entry<SubscriptPath, String>> dumpSubtreeAsOf(
        String global,
        SubscriptPath prefix,
        Long asOfTx,
        Instant asOfTs
    ) throws IOException {
        synchronized (lock) {
            Checkpoint scratch = Checkpoint.empty();
            long start = index.historyStart.getOrDefault(
                global,
                (long) DATA_START
            );
            for (WalCommit wc : scanCommits(start)) {
                if (!within(wc, asOfTx, asOfTs)) break;
                applyCommit(scratch, wc);
            }
            NavigableMap<SubscriptPath, Revision> fm = scratch.filesFor(global);
            List<Map.Entry<SubscriptPath, String>> out = new ArrayList<>();
            for (Map.Entry<SubscriptPath, Revision> e : GlobalRanges.subtree(
                fm,
                prefix
            ).entrySet()) {
                Revision r = e.getValue();
                if (!r.isLive()) continue;
                out.add(
                    Map.entry(
                        e.getKey(),
                        new String(readDataBytes(r), StandardCharsets.UTF_8)
                    )
                );
            }
            return out;
        }
    }

    /**
     * Live entries in {@code global}, in {@link SubscriptPath} order,
     * starting strictly after {@code after} — the chunked-scan primitive
     * secondary-index backfill is built on (design doc §11.4). {@code after}
     * is {@code null} (or {@link SubscriptPath#ROOT}) to start from the
     * beginning; passing back the last returned entry's own path as the next
     * call's {@code after} resumes exactly where the previous chunk left
     * off, which is what {@code IndexDecl}/{@code REBUILD INDEX} do between
     * batches (§11.5) — including across a crash, since {@code LAST-PATH} is
     * persisted precisely so a resumed backfill can call this method with
     * the same argument a from-scratch one would have reached eventually.
     *
     * <p>Deliberately bounded rather than an unbounded iterator: an
     * unbounded whole-global walk would hold {@link #lock} for the walk's
     * entire duration, blocking every other reader and writer until it
     * finished — exactly the failure mode design doc §10.4 addressed for
     * graph traversal via {@code LIMIT}, here addressed the same way, by
     * having the caller (backfill's own chunk loop) release and re-acquire
     * access between calls rather than this method holding it open-ended.
     *
     * <p>Tombstoned and sentinel entries are skipped — only genuinely live
     * values are returned, matching every other read path's ({@code get},
     * {@code data}, {@code order}) treatment of liveness. Returned in
     * ascending {@link SubscriptPath} order, the same order the WAL replay
     * and {@code $ORDER} traversal already rely on, so a caller chunking
     * through repeated calls sees a stable, non-overlapping, gap-free
     * sequence across the whole global regardless of how many calls it
     * takes.
     *
     * @param global the global to scan
     * @param after  resume point, exclusive; {@code null} or {@link SubscriptPath#ROOT} to start from the beginning
     * @param limit  maximum number of entries to return in this call
     */
    public List<Map.Entry<SubscriptPath, String>> scanLive(
        String global,
        SubscriptPath after,
        int limit
    ) throws IOException {
        synchronized (lock) {
            NavigableMap<SubscriptPath, Revision> fm = index.filesFor(global);
            NavigableMap<SubscriptPath, Revision> scope =
                after == null || after.equals(SubscriptPath.ROOT)
                    ? fm
                    : fm.tailMap(after, false);
            List<Map.Entry<SubscriptPath, String>> out = new ArrayList<>(
                Math.min(limit, 64)
            );
            for (Map.Entry<SubscriptPath, Revision> e : scope.entrySet()) {
                if (out.size() >= limit) break;
                Revision r = e.getValue();
                if (!r.isLive()) continue; // skip tombstones and truncation sentinels, same as get()/order()
                out.add(
                    Map.entry(
                        e.getKey(),
                        new String(readDataBytes(r), StandardCharsets.UTF_8)
                    )
                );
            }
            return out;
        }
    }

    private Revision currentRevision(String global, SubscriptPath path) {
        NavigableMap<SubscriptPath, Revision> fm = index.files.get(global);
        return fm == null ? null : fm.get(path);
    }

    private byte[] readDataBytes(Revision r) throws IOException {
        byte[] buf = new byte[r.length];
        raf.seek(r.offset);
        raf.readFully(buf);
        return buf;
    }

    // -----------------------------------------------------------------------
    // Read path — history & time travel (WAL replay)
    // -----------------------------------------------------------------------

    /**
     * Full chronological history of (global, path). Scans WAL commit entries
     * from {@code historyStart[global]} (default {@link #DATA_START}) forward.
     * Each matching change becomes one history entry — newest is the current
     * revision (the @CURRENT row in HISTORY mode).
     *
     * <p>A {@code SUBTREE_KILL} change "matches" {@code path} if {@code path}
     * appears in that change's frozen {@code affectedPaths} list — i.e. this
     * exact path was one of the ones actually tombstoned by that kill, not
     * merely a path the kill's prefix happens to be an ancestor of (those are
     * the same set by construction, since {@code affectedPaths} was computed
     * from exactly the subtree-range query at commit time — see
     * {@link Transaction#killSubtree}).
     */
    public List<Map<String, Object>> getHistory(
        String global,
        SubscriptPath path
    ) throws IOException {
        synchronized (lock) {
            long start = index.historyStart.getOrDefault(
                global,
                (long) DATA_START
            );
            List<Map<String, Object>> out = new ArrayList<>();

            Long truncTx = nestedGet(index.truncated, global, path);
            if (truncTx != null) {
                Map<String, Object> sentinel = new LinkedHashMap<>();
                sentinel.put("truncated-at", truncTx);
                out.add(sentinel);
            }

            for (WalCommit wc : scanCommits(start)) {
                for (WalChange c : wc.changes) {
                    if (!global.equals(c.global)) continue;
                    if (!changeAffects(c, path)) continue;
                    Map<String, Object> entry = new LinkedHashMap<>();
                    entry.put("tx", wc.tx);
                    entry.put("ts", wc.ts);
                    entry.put("deleted?", c.isDeleteOfAnyKind());
                    if (c.kind == WalChange.Kind.WRITE) {
                        byte[] buf = new byte[c.dataLength];
                        raf.seek(c.dataOffset);
                        raf.readFully(buf);
                        entry.put(
                            "value",
                            new String(buf, StandardCharsets.UTF_8)
                        );
                    }
                    out.add(entry);
                }
            }
            return out;
        }
    }

    /**
     * Merged chronological history of {@code prefix} AND every one of its
     * descendants — the subtree-scoped counterpart to {@link #getHistory}.
     * Unlike {@link #getHistory} (scoped to one already-known path, so the
     * path itself doesn't need to be repeated per entry), a subtree can have
     * many different paths changing across its timeline, so every entry here
     * also carries which exact path it touched ({@code "path"}, typed
     * segments in the same shape {@code ApiServer.PathSegment} round-trips)
     * — this is what lets a caller browsing e.g. {@code ^ORDERS}'s history
     * discover that order 4 was created then later killed, not just changes
     * to {@code ^ORDERS} itself.
     *
     * <p>A single physical {@code KILL} of an ancestor can contribute
     * multiple entries here (one per live path it actually tombstoned) —
     * intentional: from the subtree's point of view, each of those
     * descendants really did transition from live to gone at that
     * transaction, and collapsing them into one row would make "what
     * happened to order 4" undiscoverable from {@code ^ORDERS}'s own history
     * view (see design note on the {@code affectedPaths} fix this feature
     * depends on, {@link Transaction#killSubtree}).
     */
    public List<Map<String, Object>> getSubtreeHistory(
        String global,
        SubscriptPath prefix
    ) throws IOException {
        synchronized (lock) {
            long start = index.historyStart.getOrDefault(
                global,
                (long) DATA_START
            );
            List<Map<String, Object>> out = new ArrayList<>();

            NavigableMap<SubscriptPath, Long> truncated = index.truncated.get(
                global
            );
            if (truncated != null) {
                for (Map.Entry<SubscriptPath, Long> e : truncated.entrySet()) {
                    if (!prefix.isPrefixOf(e.getKey())) continue;
                    Map<String, Object> sentinel = new LinkedHashMap<>();
                    sentinel.put("path", pathSegmentsOf(e.getKey()));
                    sentinel.put("truncated-at", e.getValue());
                    out.add(sentinel);
                }
            }

            for (WalCommit wc : scanCommits(start)) {
                for (WalChange c : wc.changes) {
                    if (!global.equals(c.global)) continue;
                    switch (c.kind) {
                        case WRITE, POINT_KILL -> {
                            SubscriptPath p = c.path();
                            if (prefix.isPrefixOf(p)) out.add(
                                subtreeHistoryEntry(wc, c, p)
                            );
                        }
                        case SUBTREE_KILL -> {
                            for (String encoded : c.affectedPaths) {
                                SubscriptPath p = SubscriptPathCodec.decode(
                                    encoded
                                );
                                if (prefix.isPrefixOf(p)) out.add(
                                    subtreeHistoryEntry(wc, c, p)
                                );
                            }
                        }
                    }
                }
            }
            return out;
        }
    }

    private Map<String, Object> subtreeHistoryEntry(
        WalCommit wc,
        WalChange c,
        SubscriptPath p
    ) throws IOException {
        Map<String, Object> entry = new LinkedHashMap<>();
        entry.put("path", pathSegmentsOf(p));
        entry.put("tx", wc.tx);
        entry.put("ts", wc.ts);
        entry.put("deleted?", c.isDeleteOfAnyKind());
        if (c.kind == WalChange.Kind.WRITE) {
            byte[] buf = new byte[c.dataLength];
            raf.seek(c.dataOffset);
            raf.readFully(buf);
            entry.put("value", new String(buf, StandardCharsets.UTF_8));
        }
        return entry;
    }

    private static List<Map<String, Object>> pathSegmentsOf(SubscriptPath p) {
        List<Map<String, Object>> segs = new ArrayList<>(p.depth());
        for (Subscript s : p.segments()) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("segment", s.asString());
            m.put("numeric", s instanceof NumericSub);
            segs.add(m);
        }
        return segs;
    }

    /** True iff {@code c} is a change that touches exactly {@code path} (a WRITE/POINT_KILL
     *  at that exact path, or a SUBTREE_KILL whose frozen affected-set includes it). */
    private static boolean changeAffects(WalChange c, SubscriptPath path) {
        return switch (c.kind) {
            case WRITE, POINT_KILL -> c.path().equals(path);
            case SUBTREE_KILL -> {
                String encoded = SubscriptPathCodec.encode(path);
                yield c.affectedPaths.contains(encoded);
            }
        };
    }

    /**
     * Time-travel read (design doc §2.2, §2.5). Returns the value at
     * {@code path} as of {@code asOfTx} or {@code asOfTs} (exactly one must
     * be non-null), or {@code null} if no live revision exists at-or-before
     * that point — including the case where the at-or-before revision is
     * itself a tombstone (point or subtree). Per §2.5 there is exactly one
     * undefined concept, used uniformly for "never existed" and "already
     * deleted by then" alike.
     */
    public String getAsOf(
        String global,
        SubscriptPath path,
        Long asOfTx,
        Instant asOfTs
    ) throws IOException {
        synchronized (lock) {
            WalChange pick = pickAsOf(global, path, asOfTx, asOfTs);
            if (pick == null || pick.isDeleteOfAnyKind()) return null;
            byte[] buf = new byte[pick.dataLength];
            raf.seek(pick.dataOffset);
            raf.readFully(buf);
            return new String(buf, StandardCharsets.UTF_8);
        }
    }

    public Map<String, Object> getMetaAsOf(
        String global,
        SubscriptPath path,
        Long asOfTx,
        Instant asOfTs
    ) throws IOException {
        synchronized (lock) {
            long start = index.historyStart.getOrDefault(
                global,
                (long) DATA_START
            );
            Long pickedTx = null;
            String pickedTs = null;
            Boolean pickedDel = null;
            for (WalCommit wc : scanCommits(start)) {
                if (!within(wc, asOfTx, asOfTs)) break;
                for (WalChange c : wc.changes) {
                    if (global.equals(c.global) && changeAffects(c, path)) {
                        pickedTx = wc.tx;
                        pickedTs = wc.ts;
                        pickedDel = c.isDeleteOfAnyKind();
                    }
                }
            }
            if (pickedTx == null) return null;
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("tx", pickedTx);
            m.put("ts", pickedTs);
            m.put("deleted", pickedDel);
            return m;
        }
    }

    /**
     * Time-traveled {@code $DATA} (§2.5's note: "0 (or 10, if descendants
     * exist at deeper paths)"). Implemented by replaying the WAL up to the
     * cutoff into a scratch {@link Checkpoint} and delegating to the same
     * subtree-range logic {@link #data} uses live. This is O(history up to
     * cutoff), not O(whole WAL) and not O(live-only laziness) — time travel
     * is inherently a replay operation, unlike the live-state primitives in
     * §3.1, which the design doc does not claim otherwise for.
     */
    public int dataAsOf(
        String global,
        SubscriptPath path,
        Long asOfTx,
        Instant asOfTs
    ) throws IOException {
        synchronized (lock) {
            Checkpoint scratch = Checkpoint.empty();
            long start = index.historyStart.getOrDefault(
                global,
                (long) DATA_START
            );
            for (WalCommit wc : scanCommits(start)) {
                if (!within(wc, asOfTx, asOfTs)) break;
                applyCommit(scratch, wc);
            }
            NavigableMap<SubscriptPath, Revision> fm = scratch.filesFor(global);
            Revision own = fm.get(path);
            boolean hasValue = own != null && own.isLive();
            boolean hasChildren = hasLiveDescendant(fm, path);
            if (hasValue && hasChildren) return 11;
            if (hasChildren) return 10;
            if (hasValue) return 1;
            return 0;
        }
    }

    private WalChange pickAsOf(
        String global,
        SubscriptPath path,
        Long asOfTx,
        Instant asOfTs
    ) throws IOException {
        long start = index.historyStart.getOrDefault(global, (long) DATA_START);
        WalChange picked = null;
        for (WalCommit wc : scanCommits(start)) {
            if (!within(wc, asOfTx, asOfTs)) break;
            for (WalChange c : wc.changes) {
                if (global.equals(c.global) && changeAffects(c, path)) picked =
                    c;
            }
        }
        return picked;
    }

    private static boolean within(WalCommit wc, Long asOfTx, Instant asOfTs) {
        if (asOfTx != null) return wc.tx <= asOfTx;
        if (asOfTs != null) {
            try {
                return !Instant.parse(wc.ts).isAfter(asOfTs);
            } catch (Exception e) {
                return false;
            }
        }
        return true;
    }

    /** Iterate WAL commit entries (in order) from a given start offset to EOF. */
    private List<WalCommit> scanCommits(long startOff) throws IOException {
        List<WalCommit> out = new ArrayList<>();
        long fileLn = raf.length();
        long pos = startOff;
        while (pos < fileLn) {
            EntryHeader h = readHeaderSafe(raf, pos, fileLn);
            if (h == null) break;
            if (h.type == TYPE_WAL_COMMIT) {
                byte[] body = new byte[h.length];
                raf.seek(h.payloadOffset);
                raf.readFully(body);
                try {
                    out.add(MAPPER.readValue(body, WalCommit.class));
                } catch (IOException e) {
                    /* skip corrupt */
                }
            }
            pos = h.payloadOffset + h.length;
        }
        return out;
    }

    /**
     * Like {@link #scanCommits} but also returns each commit's entry-header offset
     * (position of the type byte).  Used by {@code vacuum()} to compare against
     * per-file {@code historyStart} values, which are stored as entry-end offsets
     * ({@code payloadOffset + length}), so any commit whose header offset is ≥
     * {@code historyStart[file]} is still within that file's history window.
     */
    private List<OffsetCommit> scanCommitsWithOffset(long startOff)
        throws IOException {
        List<OffsetCommit> out = new ArrayList<>();
        long fileLn = raf.length();
        long pos = startOff;
        while (pos < fileLn) {
            EntryHeader h = readHeaderSafe(raf, pos, fileLn);
            if (h == null) break;
            if (h.type == TYPE_WAL_COMMIT) {
                byte[] body = new byte[h.length];
                raf.seek(h.payloadOffset);
                raf.readFully(body);
                try {
                    out.add(
                        new OffsetCommit(
                            pos,
                            MAPPER.readValue(body, WalCommit.class)
                        )
                    );
                } catch (IOException e) {
                    /* skip corrupt */
                }
            }
            pos = h.payloadOffset + h.length;
        }
        return out;
    }

    // -----------------------------------------------------------------------
    // Compaction / truncation
    // -----------------------------------------------------------------------

    /**
     * Drop dead chains (latest revision is a tombstone) from the in-memory
     * index. WAL entries are NOT rewritten — history queries still see the
     * deletion, but {@code get}/{@code data}/{@code order} no longer see the
     * path.
     */
    public Map<String, List<SubscriptPath>> compactTombstones(String global)
        throws IOException {
        synchronized (lock) {
            List<String> targets =
                global != null
                    ? List.of(global)
                    : new ArrayList<>(index.files.keySet());
            Map<String, List<SubscriptPath>> removed = new LinkedHashMap<>();
            for (String g : targets) {
                NavigableMap<SubscriptPath, Revision> fm =
                    index.files.getOrDefault(
                        g,
                        Collections.emptyNavigableMap()
                    );
                List<SubscriptPath> dead = new ArrayList<>();
                for (Map.Entry<SubscriptPath, Revision> e : fm.entrySet()) {
                    if (e.getValue().deleted) dead.add(e.getKey());
                }
                dead.forEach(fm::remove);
                removed.put(g, dead);
            }
            writeCheckpointLocked();
            return removed;
        }
    }

    /**
     * Advance {@code historyStart[global]} past every WAL commit whose tx &lt;
     * cutoffTx. Records a per-(global,path) truncation sentinel for any path
     * whose earliest visible revision is now &gt;= cutoffTx.
     * Old WAL bytes are NOT physically removed — call {@link #vacuum} for that.
     *
     * <p>For a {@code SUBTREE_KILL} change being dropped from the window,
     * every path in its {@code affectedPaths} list counts toward
     * {@code dropped} and gets a truncation sentinel — the kill touched all
     * of them, same as if each had been an individual {@code POINT_KILL}.
     */
    public int truncateHistoryBefore(long cutoffTx, String global)
        throws IOException {
        synchronized (lock) {
            List<String> targets =
                global != null
                    ? List.of(global)
                    : new ArrayList<>(index.files.keySet());
            int dropped = 0;
            for (String g : targets) {
                long oldStart = index.historyStart.getOrDefault(
                    g,
                    (long) DATA_START
                );
                long fileLn = raf.length();
                long pos = oldStart;
                long newStart = oldStart;
                Set<SubscriptPath> seen = new LinkedHashSet<>();
                while (pos < fileLn) {
                    EntryHeader h = readHeaderSafe(raf, pos, fileLn);
                    if (h == null) break;
                    if (h.type == TYPE_WAL_COMMIT) {
                        byte[] body = new byte[h.length];
                        raf.seek(h.payloadOffset);
                        raf.readFully(body);
                        WalCommit wc;
                        try {
                            wc = MAPPER.readValue(body, WalCommit.class);
                        } catch (IOException e) {
                            break;
                        }
                        if (wc.tx >= cutoffTx) break;
                        for (WalChange c : wc.changes) {
                            if (!g.equals(c.global)) continue;
                            switch (c.kind) {
                                case WRITE, POINT_KILL -> {
                                    seen.add(c.path());
                                    dropped++;
                                }
                                case SUBTREE_KILL -> {
                                    for (String encoded : c.affectedPaths) {
                                        seen.add(
                                            SubscriptPathCodec.decode(encoded)
                                        );
                                        dropped++;
                                    }
                                }
                            }
                        }
                        newStart = h.payloadOffset + h.length;
                    }
                    pos = h.payloadOffset + h.length;
                }
                if (newStart != oldStart) {
                    index.historyStart.put(g, newStart);
                    NavigableMap<SubscriptPath, Long> tmap = index.truncatedFor(
                        g
                    );
                    for (SubscriptPath p : seen) tmap.put(p, cutoffTx);
                }
            }
            writeCheckpointLocked();
            return dropped;
        }
    }

    /**
     * Timestamp-based variant of {@link #truncateHistoryBefore}.
     *
     * <p>Scans the WAL to find the transaction number of the first commit whose
     * timestamp is ≥ {@code cutoffTs}; that tx becomes the effective cutoff and
     * is delegated to {@link #truncateHistoryBefore}.  If every commit predates
     * the cutoff all history is truncated (cutoff = txId + 1).
     */
    public int truncateHistoryBeforeTs(Instant cutoffTs, String global)
        throws IOException {
        synchronized (lock) {
            long cutoffTx = Long.MAX_VALUE;
            for (WalCommit wc : scanCommits(DATA_START)) {
                try {
                    if (!Instant.parse(wc.ts).isBefore(cutoffTs)) {
                        cutoffTx = wc.tx;
                        break;
                    }
                } catch (Exception ignored) {}
            }
            if (cutoffTx == Long.MAX_VALUE) cutoffTx = index.txId + 1;
            // Reentrant: synchronized(lock) is held; inner call re-enters without blocking.
            return truncateHistoryBefore(cutoffTx, global);
        }
    }

    /**
     * Physically compact the database file, reclaiming space left by
     * {@link #truncateHistoryBefore} and rolled-back (orphan) DATA entries.
     *
     * <h3>Algorithm</h3>
     * <ol>
     *   <li>Write a fresh file to {@code &lt;path&gt;.vacuum.tmp}:
     *     <ul>
     *       <li>magic + placeholder checkpoint pointer</li>
     *       <li>initial empty CHECKPOINT (maintains the open-invariant)</li>
     *       <li>TYPE_DATA entries for every CAS blob (new offsets recorded)</li>
     *       <li>for each WAL_COMMIT from the original file: drop changes for
     *           any global {@code g} whose commit offset is &lt; {@code historyStart[g]};
     *           re-emit surviving changes with fresh DATA entries and remapped
     *           offsets (SUBTREE_KILL changes carry no DATA entry, so they are
     *           copied through verbatim — only their commit's inclusion in the
     *           window matters); skip the commit entirely if all its changes
     *           are dropped</li>
     *       <li>for any (global, path) whose current revision was not covered by a
     *           retained commit (it lived entirely before historyStart), copy
     *           the data bytes as an orphan DATA entry and patch the revision
     *           offset in the new checkpoint directly</li>
     *       <li>final CHECKPOINT with the rebuilt index</li>
     *     </ul>
     *   </li>
     *   <li>Atomically replace the original:
     *     <ul>
     *       <li>{@code withBackup = true}: rename original →
     *           {@code &lt;basename&gt;-&lt;TIMESTAMP&gt;.db} (a dated, openable backup);
     *           then rename .tmp → original.</li>
     *       <li>{@code withBackup = false}: rename original → {@code .pre-vacuum},
     *           rename .tmp → original, delete the anonymous backup.</li>
     *     </ul>
     *   </li>
     *   <li>Re-open the {@code RandomAccessFile} handle on the new file and update
     *       the in-memory index.</li>
     * </ol>
     *
     * <p>Crash safety: the original file is untouched until the atomic rename.
     * If the JVM dies during the temp-write phase the original is still intact.
     *
     * @param withBackup when {@code true} the pre-vacuum file is kept as a
     *                   timestamped copy ({@code name-yyyyMMdd-HHmmss.db}) in
     *                   the same directory; when {@code false} it is deleted.
     * @return stats map with keys {@code sizeBefore}, {@code sizeAfter},
     *         {@code bytesReclaimed}, {@code commitsKept}, {@code commitsDropped},
     *         and (only when {@code withBackup = true}) {@code backupPath}.
     */
    public Map<String, Object> vacuum(boolean withBackup) throws IOException {
        synchronized (lock) {
            long sizeBefore = new java.io.File(filePath).length();
            String tmpPath = filePath + ".vacuum.tmp";
            java.io.File tmpFile = new java.io.File(tmpPath);
            if (tmpFile.exists()) tmpFile.delete();

            int commitsKept = 0,
                commitsDropped = 0;

            // Build the new index incrementally as we re-emit commits.
            Checkpoint newIndex = Checkpoint.empty();
            newIndex.txId = index.txId;
            // Preserve per-(global,path) truncation sentinels.
            for (Map.Entry<
                String,
                NavigableMap<SubscriptPath, Long>
            > e : index.truncated.entrySet())
                newIndex.truncated.put(e.getKey(), new TreeMap<>(e.getValue()));

            try (RandomAccessFile tmp = new RandomAccessFile(tmpFile, "rw")) {
                // ── Header ──────────────────────────────────────────────────
                tmp.write(MAGIC.getBytes(StandardCharsets.UTF_8));
                tmp.writeLong(DATA_START); // checkpoint pointer — updated last

                // Initial empty CHECKPOINT at DATA_START (required: open() expects
                // the pointer to reference a valid checkpoint entry before the data).
                byte[] emptyCP = MAPPER.writeValueAsBytes(Checkpoint.empty());
                tmp.writeByte(TYPE_CHECKPOINT);
                tmp.writeInt(emptyCP.length);
                tmp.write(emptyCP);

                // ── Blobs ────────────────────────────────────────────────────
                Map<String, BlobInfo> newCas = new LinkedHashMap<>();
                for (Map.Entry<String, BlobInfo> e : index.cas.entrySet()) {
                    BlobInfo old = e.getValue();
                    byte[] data = new byte[old.length];
                    raf.seek(old.offset);
                    raf.readFully(data);
                    long entryOff = tmp.length();
                    tmp.seek(entryOff);
                    tmp.writeByte(TYPE_DATA);
                    tmp.writeInt(data.length);
                    tmp.write(data);
                    newCas.put(
                        e.getKey(),
                        new BlobInfo(entryOff + 5, data.length)
                    );
                }
                newIndex.cas = newCas;
                newIndex.blobMeta.putAll(index.blobMeta);

                // ── WAL commits (filter by per-global historyStart) ──────────
                //
                // historyStart[g] is stored as the byte offset right AFTER the last
                // dropped commit entry.  A commit whose header starts at commitOff is
                // still in the window iff commitOff >= historyStart[g].
                for (OffsetCommit oc : scanCommitsWithOffset(DATA_START)) {
                    WalCommit wc = oc.commit();
                    long commitOff = oc.offset();

                    // Retain only changes that are within their global's history window.
                    List<WalChange> keptChanges = new ArrayList<>();
                    for (WalChange c : wc.changes) {
                        long gStart = index.historyStart.getOrDefault(
                            c.global,
                            (long) DATA_START
                        );
                        if (commitOff >= gStart) keptChanges.add(c);
                    }
                    if (keptChanges.isEmpty()) {
                        commitsDropped++;
                        continue;
                    }

                    // Re-emit each kept change. WRITE needs a fresh DATA entry with
                    // remapped offsets; POINT_KILL and SUBTREE_KILL carry no data
                    // bytes at all, so they copy through as-is (SUBTREE_KILL's
                    // affectedPaths list is unaffected by data-offset remapping).
                    List<WalChange> newChanges = new ArrayList<>();
                    for (WalChange c : keptChanges) {
                        switch (c.kind) {
                            case POINT_KILL, SUBTREE_KILL -> newChanges.add(c);
                            case WRITE -> {
                                byte[] data = new byte[c.dataLength];
                                raf.seek(c.dataOffset);
                                raf.readFully(data);
                                long entryOff = tmp.length();
                                tmp.seek(entryOff);
                                tmp.writeByte(TYPE_DATA);
                                tmp.writeInt(data.length);
                                tmp.write(data);
                                newChanges.add(
                                    WalChange.write(
                                        c.global,
                                        c.path(),
                                        entryOff + 5,
                                        data.length
                                    )
                                );
                            }
                        }
                    }

                    WalCommit newWc = new WalCommit(wc.tx, wc.ts, newChanges);
                    byte[] body = MAPPER.writeValueAsBytes(newWc);
                    long wcOff = tmp.length();
                    tmp.seek(wcOff);
                    tmp.writeByte(TYPE_WAL_COMMIT);
                    tmp.writeInt(body.length);
                    tmp.write(body);
                    applyCommit(newIndex, newWc);
                    commitsKept++;
                }

                // ── Patch nodes not covered by any retained commit ───────────
                //
                // A node whose most-recent write was before historyStart[g] will
                // not appear in newIndex.files (no retained commit touched it), yet
                // it is still live/deleted in the current state.  Copy its data bytes
                // as an orphan DATA entry and inject the Revision into newIndex
                // directly so checkpoint-based point reads keep working.
                for (Map.Entry<
                    String,
                    NavigableMap<SubscriptPath, Revision>
                > fe : index.files.entrySet()) {
                    String g = fe.getKey();
                    NavigableMap<SubscriptPath, Revision> newFm =
                        newIndex.filesFor(g);
                    for (Map.Entry<SubscriptPath, Revision> re : fe
                        .getValue()
                        .entrySet()) {
                        SubscriptPath path = re.getKey();
                        Revision cur = re.getValue();
                        if (
                            newFm.containsKey(path) || cur.isSentinel()
                        ) continue;
                        if (cur.isLive()) {
                            byte[] data = new byte[cur.length];
                            raf.seek(cur.offset);
                            raf.readFully(data);
                            long entryOff = tmp.length();
                            tmp.seek(entryOff);
                            tmp.writeByte(TYPE_DATA);
                            tmp.writeInt(data.length);
                            tmp.write(data);
                            newFm.put(
                                path,
                                new Revision(
                                    entryOff + 5,
                                    data.length,
                                    cur.tx,
                                    cur.ts,
                                    false
                                )
                            );
                        } else {
                            // Tombstone — no data bytes; just preserve the revision marker.
                            newFm.put(path, Revision.tombstone(cur.tx, cur.ts));
                        }
                    }
                }

                // ── Final checkpoint ─────────────────────────────────────────
                //
                // historyStart is cleared: every entry in the new file is already
                // within the history window, and scanCommits defaults to DATA_START
                // when the map has no entry for a file.
                newIndex.historyStart.clear();

                byte[] cpBody = MAPPER.writeValueAsBytes(newIndex);
                long cpOff = tmp.length();
                tmp.seek(cpOff);
                tmp.writeByte(TYPE_CHECKPOINT);
                tmp.writeInt(cpBody.length);
                tmp.write(cpBody);

                // Update checkpoint pointer at bytes 8–15.
                tmp.seek(OFFSET_POINTER);
                tmp.writeLong(cpOff);
                tmp.getFD().sync();
            } // tmp is closed here

            // ── Atomic file swap ────────────────────────────────────────────
            //
            // withBackup = true  → rename original to a dated, openable backup
            //                      (e.g. "phase-20250601-153000.db"), keep it.
            // withBackup = false → rename original to an anonymous .pre-vacuum
            //                      sentinel, swap in tmp, then delete the sentinel.
            raf.close();
            java.io.File origFile = new java.io.File(filePath);
            String backupPath = null;

            if (withBackup) {
                String ts = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss")
                    .withZone(ZoneOffset.UTC)
                    .format(Instant.now());
                backupPath = buildBackupPath(filePath, ts);
                java.io.File backupFile = new java.io.File(backupPath);
                if (!origFile.renameTo(backupFile)) throw new IOException(
                    "vacuum: could not create backup '" + backupPath + "'"
                );
            } else {
                java.io.File sentinel = new java.io.File(
                    filePath + ".pre-vacuum"
                );
                if (sentinel.exists()) sentinel.delete();
                if (!origFile.renameTo(sentinel)) throw new IOException(
                    "vacuum: could not rename original to .pre-vacuum"
                );
                if (!tmpFile.renameTo(origFile)) {
                    sentinel.renameTo(origFile); // attempt restore
                    throw new IOException(
                        "vacuum: could not rename temp file to original path"
                    );
                }
                sentinel.delete();
            }

            if (withBackup) {
                // tmp → original (backup already completed above)
                if (!tmpFile.renameTo(origFile)) throw new IOException(
                    "vacuum: could not rename temp file to original path"
                );
            }

            // Re-open the file handle on the compacted file.
            raf = new RandomAccessFile(origFile, "rw");
            index = newIndex;
            commitsSinceCheckpoint = 0;

            long sizeAfter = origFile.length();
            Map<String, Object> result = new LinkedHashMap<>();
            result.put("sizeBefore", sizeBefore);
            result.put("sizeAfter", sizeAfter);
            result.put("bytesReclaimed", sizeBefore - sizeAfter);
            result.put("commitsKept", commitsKept);
            result.put("commitsDropped", commitsDropped);
            if (withBackup) result.put("backupPath", backupPath);
            return result;
        }
    }

    /**
     * Build a timestamped backup filename in the same directory as {@code filePath}.
     *
     * <p>Examples:
     * <pre>
     *   "phase.db"          + "20250601-153000" → "phase-20250601-153000.db"
     *   "/data/mydb.db"     + "20250601-153000" → "/data/mydb-20250601-153000.db"
     *   "noext"             + "20250601-153000" → "noext-20250601-153000.db"
     * </pre>
     */
    private static String buildBackupPath(String filePath, String timestamp) {
        java.io.File f = new java.io.File(filePath);
        String name = f.getName();
        String parent = f.getParent();

        int dot = name.lastIndexOf('.');
        String base = dot > 0 ? name.substring(0, dot) : name;
        String ext = dot > 0 ? name.substring(dot) : ".db"; // keep original ext; default .db

        String backupName = base + "-" + timestamp + ext;
        return parent != null
            ? parent + java.io.File.separator + backupName
            : backupName;
    }

    // -----------------------------------------------------------------------
    // Blob (CAS) API — unchanged contract; blobs ride in TYPE_DATA entries
    // -----------------------------------------------------------------------

    public String writeBlob(
        byte[] data,
        String filename,
        String uploader,
        String contentType
    ) throws IOException {
        synchronized (lock) {
            String hash = sha256Hex(data);
            if (!index.cas.containsKey(hash)) {
                long off = appendEntry(TYPE_DATA, data);
                index.cas.put(hash, new BlobInfo(off, data.length));
            }
            BlobMeta bm = index.blobMeta.computeIfAbsent(hash, k -> {
                BlobMeta m = new BlobMeta();
                m.firstSeen = nowIso();
                return m;
            });
            bm.addFilename(filename);
            bm.addUploader(uploader);
            if (bm.size == null) bm.size = (long) data.length;
            if (
                bm.contentType == null &&
                contentType != null &&
                !"application/octet-stream".equals(contentType)
            ) bm.contentType = contentType;
            bm.lastSeen = nowIso();
            // Blob writes piggyback on the next checkpoint — but for now flush to be safe.
            fsync();
            commitsSinceCheckpoint++;
            if (
                commitsSinceCheckpoint >= CHECKPOINT_INTERVAL
            ) writeCheckpointLocked();
            return hash;
        }
    }

    public String writeBlob(byte[] data) throws IOException {
        return writeBlob(data, null, null, null);
    }

    public byte[] readBlob(String hashOrPointer) throws IOException {
        synchronized (lock) {
            String hash = hashOrPointer.startsWith("\u0000BLOB:")
                ? hashOrPointer.substring(6)
                : hashOrPointer;
            BlobInfo info = index.cas.get(hash);
            if (info == null) throw new FileNotFoundException(
                "Blob not found: " + hash
            );
            byte[] buf = new byte[info.length];
            raf.seek(info.offset);
            raf.readFully(buf);
            return buf;
        }
    }

    public BlobMeta getBlobMeta(String hash) {
        synchronized (lock) {
            return index.blobMeta.get(hash);
        }
    }

    public List<Map<String, Object>> listBlobsDetailed() {
        synchronized (lock) {
            List<Map<String, Object>> out = new ArrayList<>();
            for (Map.Entry<String, BlobInfo> e : index.cas.entrySet()) {
                String hash = e.getKey();
                BlobInfo info = e.getValue();
                BlobMeta bm = index.blobMeta.getOrDefault(hash, new BlobMeta());
                Map<String, Object> row = new LinkedHashMap<>();
                row.put("hash", hash);
                row.put("stored-bytes", info.length);
                row.put("filenames", bm.filenames);
                row.put("uploaders", bm.uploaders);
                row.put("content-type", bm.contentType);
                row.put("size", bm.size != null ? bm.size : info.length);
                row.put("note", bm.note != null ? bm.note : "");
                row.put("first-seen", bm.firstSeen);
                row.put("last-seen", bm.lastSeen);
                out.add(row);
            }
            return out;
        }
    }

    public BlobMeta updateBlobMeta(String hash, Map<String, Object> patch)
        throws IOException {
        synchronized (lock) {
            if (!index.cas.containsKey(hash)) return null;
            BlobMeta bm = index.blobMeta.computeIfAbsent(hash, k -> {
                BlobMeta m = new BlobMeta();
                m.firstSeen = nowIso();
                return m;
            });
            if (patch.containsKey("note")) bm.note = (String) patch.get("note");
            if (patch.containsKey("contentType")) bm.contentType =
                (String) patch.get("contentType");
            if (patch.containsKey("filenames")) bm.filenames = castStringList(
                patch.get("filenames")
            );
            if (patch.containsKey("uploaders")) bm.uploaders = castStringList(
                patch.get("uploaders")
            );
            bm.lastSeen = nowIso();
            writeCheckpointLocked();
            return bm;
        }
    }

    public boolean forgetBlobMeta(String hash) throws IOException {
        synchronized (lock) {
            if (!index.cas.containsKey(hash)) return false;
            index.blobMeta.remove(hash);
            writeCheckpointLocked();
            return true;
        }
    }

    public Map<String, Object> getCasStats() {
        synchronized (lock) {
            long total = index.cas
                .values()
                .stream()
                .mapToLong(b -> b.length)
                .sum();
            return Map.of("count", index.cas.size(), "totalBytes", total);
        }
    }

    // -----------------------------------------------------------------------
    // History export
    // -----------------------------------------------------------------------

    public String exportHistory(String global) throws IOException {
        synchronized (lock) {
            // Group history by path
            Map<String, List<Map<String, Object>>> byPath =
                new LinkedHashMap<>();
            NavigableMap<SubscriptPath, Revision> fm = index.files.getOrDefault(
                global,
                Collections.emptyNavigableMap()
            );
            for (SubscriptPath path : fm.keySet()) {
                List<Map<String, Object>> hist = getHistory(global, path);
                byPath.put(path.toString(), hist);
            }
            List<Map<String, Object>> items = new ArrayList<>();
            for (Map.Entry<
                String,
                List<Map<String, Object>>
            > e : byPath.entrySet()) {
                Map<String, Object> item = new LinkedHashMap<>();
                item.put("path", e.getKey());
                item.put("revisions", e.getValue());
                items.add(item);
            }
            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("phaseExportVersion", 2); // bumped: "id" -> "path" (M76 rewrite)
            payload.put("global", global);
            payload.put("exported-at", nowIso());
            payload.put("items", items);
            return writeBlob(
                MAPPER.writeValueAsBytes(payload),
                "history-" + global + ".json",
                "phase/export-history",
                "application/json"
            );
        }
    }

    // -----------------------------------------------------------------------
    // Small helpers
    // -----------------------------------------------------------------------

    private static String nowIso() {
        return Instant.now().toString();
    }

    private static String sha256Hex(byte[] data) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] hash = md.digest(data);
            StringBuilder sb = new StringBuilder(64);
            for (byte b : hash) sb.append(String.format("%02x", b));
            return sb.toString();
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }

    private static void conflictError(
        String global,
        SubscriptPath path,
        Long expected,
        Long actual
    ) {
        throw new IllegalStateException(
            "Write conflict on " +
                global +
                path +
                " (expected tx=" +
                expected +
                ", actual tx=" +
                actual +
                ")"
        );
    }

    /**
     * Validate a global name. Subscripts have no equivalent check —
     * {@link Subscript#of} accepts any string by design (M subscripts are
     * unrestricted), so there is no {@code checkId}/{@code validId} pair
     * anymore; that was a Pick-record-id convention, not an M one.
     */
    private static void checkGlobal(String s) {
        if (!validGlobal(s)) throw new IllegalArgumentException(
            "Invalid global name: " +
                s +
                " (must match _?[A-Za-z][A-Za-z0-9._]*, ≤" +
                GLOBAL_MAX +
                " bytes)"
        );
    }

    private static boolean validGlobal(String s) {
        if (s == null) return false;
        byte[] b = s.getBytes(StandardCharsets.UTF_8);
        return (
            b.length >= 1 &&
            b.length <= GLOBAL_MAX &&
            GLOBAL_PAT.matcher(s).matches()
        );
    }

    @SuppressWarnings("unchecked")
    private static List<String> castStringList(Object o) {
        return o instanceof List<?> l ? (List<String>) l : new ArrayList<>();
    }

    private static <K1, K2, V> V nestedGet(
        Map<K1, ? extends Map<K2, V>> m,
        K1 k1,
        K2 k2
    ) {
        Map<K2, V> inner = m.get(k1);
        return inner == null ? null : inner.get(k2);
    }
}
