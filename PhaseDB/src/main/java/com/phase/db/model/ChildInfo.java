package com.phase.db.model;

/**
 * One immediate child of a node in a global's sparse tree, as returned by
 * {@code PhaseDB.listChildren} — the batch form of walking {@code $ORDER}
 * one sibling at a time. {@code hasValue} and {@code hasChildren} together
 * are the same two bits {@code $DATA} packs into 0/1/10/11 (design doc
 * §3.6), just unpacked for a caller (e.g. a tree-view API) that wants them
 * named rather than decoded from a two-digit code.
 */
public record ChildInfo(SubscriptPath path, boolean hasValue, boolean hasChildren) {
}
