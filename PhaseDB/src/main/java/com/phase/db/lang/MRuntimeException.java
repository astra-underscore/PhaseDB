package com.phase.db.lang;

/**
 * An M runtime error, e.g. {@code <UNDEFINED VARIABLE>}, {@code <DIVIDE BY
 * ZERO>}, {@code <SUBSCRIPT>}. Per design doc §2.5/§4: 76 baseline has no
 * structured TRY/CATCH (that's an explicitly deferred extension) — an
 * uncaught error simply halts the routine, which this codebase models as an
 * ordinary uncaught Java exception propagating out of
 * {@link Interpreter#run}. The {@code <TAG>}-bracketed message text mirrors
 * real M's error-name convention purely for familiarity/diagnostics; no
 * code currently pattern-matches on it (there is no {@code $ECODE} or
 * error-catching mechanism yet to consume it structurally).
 */
public class MRuntimeException extends RuntimeException {
    public MRuntimeException(String message) { super(message); }
    public MRuntimeException(String message, Throwable cause) { super(message, cause); }
}
