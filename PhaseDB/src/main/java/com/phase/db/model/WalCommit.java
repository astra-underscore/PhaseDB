package com.phase.db.model;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import java.util.ArrayList;
import java.util.List;

/**
 * One atomic transaction in the WAL (entry type 0x02).
 *
 * Record bytes (type 0x01 entries) are always written BEFORE the WalCommit
 * that references them. On crash recovery, a WalCommit whose dataOffset/
 * dataLength fall outside the file is discarded.
 *
 * JSON shape (M76 rewrite — see {@link WalChange} for the kind discriminator):
 *   { "tx": 42,
 *     "ts": "2025-01-01T00:00:00Z",
 *     "changes": [
 *       {"global":"ORDERS","kind":"WRITE","pathKey":"S1\u0001SPRICE","dataOffset":1024,"dataLength":8},
 *       {"global":"ORDERS","kind":"POINT_KILL","pathKey":"S1\u0001SNOTES"},
 *       {"global":"ORDERS","kind":"SUBTREE_KILL","pathKey":"S1\u0001SLINES",
 *        "affectedPaths":["S1\u0001SLINES","S1\u0001SLINES\u0001N1","S1\u0001SLINES\u0001N2"]}
 *     ] }
 */
@JsonIgnoreProperties(ignoreUnknown = true)
public class WalCommit {
    public long            tx;
    public String          ts;
    public List<WalChange> changes = new ArrayList<>();

    public WalCommit() {}

    public WalCommit(long tx, String ts, List<WalChange> changes) {
        this.tx      = tx;
        this.ts      = ts;
        this.changes = changes;
    }
}
