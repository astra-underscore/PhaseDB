package com.phase.db;

import com.phase.db.model.SubscriptPath;
import com.phase.db.model.SubscriptPathCodec;

import java.util.*;
import java.util.concurrent.TimeUnit;

/**
 * The advisory, non-recursive {@code LOCK}/{@code UNLOCK} interlock table
 * described in design doc §3.7.
 *
 * <h2>What this is, and isn't</h2>
 * This is M's {@code LOCK} command — a cooperative, application-level
 * interlock keyed on an exact {@code (global, SubscriptPath)} reference.
 * It is <b>advisory</b>: holding a lock has no effect whatsoever on
 * {@code get}/{@code set}/{@code pointKill}/{@code killSubtree} — those
 * proceed regardless of who holds what lock. It is <b>non-recursive</b>:
 * locking {@code ^ORDERS(id)} does not lock, block, or even notice
 * {@code ^ORDERS(id,"PRICE")}; the two are entirely independent keys, exactly
 * as in real M. This is a direct consequence of moving to path-granular
 * storage (§3.7) — fine-grained locking was one of the motivations for that
 * redesign, not a bolt-on afterthought.
 *
 * <p><b>Known accepted race:</b> {@code killSubtree} never consults this
 * table. A concurrent holder of a fine-grained descendant lock can have its
 * write silently erased by a subtree kill, or vice versa. This is
 * intentional — see {@code PhaseDB}'s {@code killSubtree} javadoc and design
 * doc §3.7, which documents and accepts this as faithful to real MUMPS
 * systems rather than something to engineer around in the initial design.
 *
 * <h2>M76 command shape</h2>
 * Per the 1977 standard, {@code LOCK}'s arguments are zero or more name
 * references, optionally each preceded by a leading {@code +} or {@code -}
 * for incremental acquire/release, with an optional {@code :timeout}
 * trailing the argument list. This class mirrors that exactly:
 * <pre>
 *   acquire(owner, path, timeoutMillis)   -- LOCK +path[:timeout]   (increment)
 *   release(owner, path)                  -- LOCK -path             (decrement)
 *   lockExclusive(owner, paths, timeout)  -- LOCK path[,...][:timeout]
 *                                            (bare form: release everything
 *                                            this owner currently holds, THEN
 *                                            attempt to acquire the new set)
 *   releaseAll(owner)                     -- LOCK  (no args at all)
 * </pre>
 *
 * <h2>Ownership and reentrancy</h2>
 * "Process" in M corresponds to one {@code Thread} here — {@code PhaseDB} is
 * otherwise purely synchronous per caller, so the calling thread is the
 * natural process identity. A lock is reentrant per owner: a second
 * {@code acquire} by the same owner on the same path increments a depth
 * counter rather than blocking on itself; the path is only actually free for
 * another owner once that counter returns to zero.
 *
 * <h2>Timeouts</h2>
 * {@code null} timeout blocks indefinitely, matching plain {@code LOCK path}
 * with no {@code :timeout} qualifier. A timeout of {@code 0} means a single
 * immediate attempt with no waiting (GT.M/YottaDB convention, consistent
 * with — not a deviation from — the 76 standard's bare {@code :timeout}
 * grammar, which says nothing about what a zero value does and leaves it to
 * the implementation).
 */
final class LockTable {

    /** One entry: who holds it, and how many nested acquires deep. */
    private static final class Holder {
        Thread owner;
        int    depth;
    }

    private final Map<String, Holder> locks = new HashMap<>();
    /** Every path currently held by a given owner, for releaseAll()/bare-LOCK. */
    private final Map<Thread, Set<String>> heldByOwner = new HashMap<>();
    private final Object monitor = new Object();

    private static String key(String global, SubscriptPath path) {
        return global + "\u0000" + SubscriptPathCodec.encode(path);
    }

    /**
     * {@code LOCK +path[:timeout]}. Acquires, or — if {@code owner} already
     * holds it — increments the reentrancy depth. Blocks until acquired,
     * until {@code timeoutMillis} elapses, or returns immediately if
     * {@code timeoutMillis == 0}.
     *
     * @param timeoutMillis {@code null} to block indefinitely; {@code 0} for
     *                      a single non-blocking attempt; otherwise the max
     *                      wait in milliseconds.
     * @return true if acquired, false if the timeout elapsed first.
     */
    boolean acquire(Thread owner, String global, SubscriptPath path, Long timeoutMillis)
            throws InterruptedException {
        String k = key(global, path);
        long deadline = timeoutMillis == null ? -1 : System.currentTimeMillis() + timeoutMillis;
        synchronized (monitor) {
            while (true) {
                Holder h = locks.get(k);
                if (h == null || h.owner == owner) {
                    if (h == null) {
                        h = new Holder();
                        h.owner = owner;
                        locks.put(k, h);
                    }
                    h.depth++;
                    heldByOwner.computeIfAbsent(owner, o -> new LinkedHashSet<>()).add(k);
                    return true;
                }
                // Held by a different owner — wait, honoring the timeout.
                if (timeoutMillis != null && timeoutMillis == 0) return false;
                long waitMs = timeoutMillis == null ? 0 : deadline - System.currentTimeMillis();
                if (timeoutMillis != null && waitMs <= 0) return false;
                monitor.wait(timeoutMillis == null ? 0 : waitMs);
            }
        }
    }

    /**
     * {@code LOCK -path}. Decrements {@code owner}'s reentrancy depth on
     * this path, fully releasing it once the count reaches zero. A no-op
     * (not an error) if {@code owner} does not currently hold the path —
     * mirrors real M's tolerance of an unmatched {@code LOCK -ref}.
     */
    void release(Thread owner, String global, SubscriptPath path) {
        String k = key(global, path);
        synchronized (monitor) {
            Holder h = locks.get(k);
            if (h == null || h.owner != owner) return;
            h.depth--;
            if (h.depth <= 0) {
                locks.remove(k);
                Set<String> mine = heldByOwner.get(owner);
                if (mine != null) mine.remove(k);
                monitor.notifyAll();
            }
        }
    }

    /**
     * {@code LOCK} with no arguments: release every path {@code owner}
     * currently holds, regardless of reentrancy depth.
     */
    void releaseAll(Thread owner) {
        synchronized (monitor) {
            Set<String> mine = heldByOwner.remove(owner);
            if (mine == null || mine.isEmpty()) return;
            for (String k : mine) {
                Holder h = locks.get(k);
                if (h != null && h.owner == owner) locks.remove(k);
            }
            monitor.notifyAll();
        }
    }

    /**
     * {@code LOCK path[,path...][:timeout]} — the bare (non-incremental)
     * form. Per the 76 standard, this first releases every lock the owner
     * currently holds, then attempts to acquire the full new list as one
     * batch. If any requested path cannot be acquired before the timeout,
     * the whole attempt fails and nothing in {@code paths} is left locked —
     * but note the owner's <em>previous</em> lock set is already gone by
     * that point (released first), exactly matching real M's documented
     * deadlock-prone bare-LOCK behavior; callers wanting to avoid that
     * exposure should use {@link #acquire} (incremental form) instead.
     *
     * @return true if every path in {@code paths} was acquired.
     */
    boolean lockExclusive(Thread owner, List<Map.Entry<String, SubscriptPath>> paths, Long timeoutMillis)
            throws InterruptedException {
        releaseAll(owner);
        long deadline = timeoutMillis == null ? -1 : System.currentTimeMillis() + timeoutMillis;
        List<Map.Entry<String, SubscriptPath>> acquired = new ArrayList<>();
        for (Map.Entry<String, SubscriptPath> p : paths) {
            Long remaining = timeoutMillis == null ? null
                    : Math.max(0, deadline - System.currentTimeMillis());
            boolean got = acquire(owner, p.getKey(), p.getValue(), remaining);
            if (!got) {
                // Roll back everything acquired so far in this batch.
                for (Map.Entry<String, SubscriptPath> a : acquired) release(owner, a.getKey(), a.getValue());
                return false;
            }
            acquired.add(p);
        }
        return true;
    }

    /** True iff {@code owner} currently holds {@code path} (any reentrancy depth ≥ 1). */
    boolean isHeldBy(Thread owner, String global, SubscriptPath path) {
        synchronized (monitor) {
            Holder h = locks.get(key(global, path));
            return h != null && h.owner == owner;
        }
    }

    /** True iff anyone holds {@code path} right now. Diagnostic / testing use. */
    boolean isLocked(String global, SubscriptPath path) {
        synchronized (monitor) {
            return locks.containsKey(key(global, path));
        }
    }
}
