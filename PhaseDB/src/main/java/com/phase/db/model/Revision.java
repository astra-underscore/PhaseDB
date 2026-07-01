package com.phase.db.model;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;

/**
 * A single entry in a record's revision chain.
 *
 * Normal revision:  offset + length point to the raw record bytes in the
 *                   database file; tx/ts record when it was written.
 * Tombstone:        deleted=true, offset=0, length=0.
 * Truncation sentinel: truncatedAt is non-null; all other fields are empty.
 *                   Prepended by truncateHistoryBefore() to mark dropped history.
 *
 * Clojure equivalent: {:offset N :length N :tx N :ts "iso" :deleted? bool}
 *                  or {:truncated-at N :tx N :ts "iso"}
 */
@JsonIgnoreProperties(ignoreUnknown = true)
public class Revision {
    public long   offset;
    public int    length;
    public Long   tx;
    public String ts;
    public boolean deleted;

    /** Non-null iff this entry is a truncation sentinel, not a real revision. */
    public Long truncatedAt;

    public Revision() {}

    public Revision(long offset, int length, Long tx, String ts, boolean deleted) {
        this.offset  = offset;
        this.length  = length;
        this.tx      = tx;
        this.ts      = ts;
        this.deleted = deleted;
    }

    public static Revision sentinel(long cutoffTx, Long firstKeptTx, String ts) {
        Revision r = new Revision();
        r.truncatedAt = cutoffTx;
        r.tx  = firstKeptTx;
        r.ts  = ts;
        return r;
    }

    public static Revision tombstone(long tx, String ts) {
        return new Revision(0, 0, tx, ts, true);
    }

    public boolean isSentinel() { return truncatedAt != null; }
    public boolean isLive()     { return !isSentinel() && !deleted; }
}
