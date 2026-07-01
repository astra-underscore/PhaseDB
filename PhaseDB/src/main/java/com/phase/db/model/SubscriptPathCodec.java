package com.phase.db.model;

import java.util.ArrayList;
import java.util.List;

/**
 * Round-trips a {@link SubscriptPath} to/from a single delimited string.
 * Used as the Jackson map-key encoding for {@code Checkpoint.files} (via
 * {@link SubscriptPathKeySerializer}/{@link SubscriptPathKeyDeserializer}),
 * as a plain field encoding inside {@link WalChange}, and directly by
 * {@code PhaseDB}'s replay logic when expanding a {@code SUBTREE_KILL}'s
 * frozen {@code affectedPaths} list — hence public rather than
 * package-private, despite being purely a storage-format detail.
 *
 * <p>Format: segments joined by {@code \u0001} (a byte that cannot appear in
 * any subscript value reaching this layer, since M subscript strings are
 * ordinary printable text), each segment prefixed with {@code N} (numeric)
 * or {@code S} (string) so the round-trip preserves the numeric/string
 * distinction exactly — re-deriving it via {@link Subscript#of} on the bare
 * text would be lossy for non-canonical numeric-looking strings (e.g. it
 * would reclassify {@code "1.0"} as a string when it was already a string,
 * which happens to be correct, but would also silently "fix up" a numeric
 * segment whose raw form had drifted from canonical — better to never rely
 * on re-derivation for the numeric case at all).
 *
 * <p>Must never be used to encode a {@link SubscriptPath} created via
 * {@link SubscriptPath#subtreeUpperBound()} — that sentinel form is a
 * subMap-query helper only, never a real stored key or WAL value.
 */
public final class SubscriptPathCodec {

    public static final char SEGMENT_SEP = '\u0001';
    public static final char NUM_TAG = 'N';
    public static final char STR_TAG = 'S';

    private SubscriptPathCodec() {}

    public static String encode(SubscriptPath path) {
        StringBuilder sb = new StringBuilder();
        List<Subscript> segments = path.segments();
        for (int i = 0; i < segments.size(); i++) {
            if (i > 0) sb.append(SEGMENT_SEP);
            Subscript s = segments.get(i);
            if (s instanceof NumericSub ns) {
                sb.append(NUM_TAG).append(ns.raw());
            } else {
                sb.append(STR_TAG).append(((StringSub) s).s());
            }
        }
        return sb.toString();
    }

    public static SubscriptPath decode(String key) {
        if (key.isEmpty()) return SubscriptPath.ROOT;
        String[] parts = splitOn(key, SEGMENT_SEP);
        List<Subscript> segs = new ArrayList<>(parts.length);
        for (String part : parts) {
            char tag = part.charAt(0);
            String text = part.substring(1);
            if (tag == NUM_TAG) {
                // text is already known-canonical (written from a NumericSub's
                // own raw form), so re-deriving via Subscript.of(text) is exact.
                segs.add(Subscript.of(text));
            } else {
                segs.add(new StringSub(text));
            }
        }
        return SubscriptPath.of(segs);
    }

    private static String[] splitOn(String s, char delim) {
        List<String> parts = new ArrayList<>();
        int start = 0;
        for (int i = 0; i < s.length(); i++) {
            if (s.charAt(i) == delim) {
                parts.add(s.substring(start, i));
                start = i + 1;
            }
        }
        parts.add(s.substring(start));
        return parts.toArray(new String[0]);
    }
}
