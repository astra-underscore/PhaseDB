import static org.junit.jupiter.api.Assertions.*;

import com.phase.db.PhaseDB;
import com.phase.db.lang.*;
import java.io.IOException;
import java.nio.file.Path;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * NOTE: this file previously also covered {@code SCHEMA} validation and
 * {@code VectorUtil} vector-math helpers. Both are explicitly rejected /
 * deferred by the design doc (Section 12: "Storage-level schema / type
 * validation" is explicitly rejected; Section 8.5 explicitly defers list/
 * array literals, and Section 11.7 explicitly calls out the "rejected
 * VectorLiteral approach"), and {@code VectorUtil} does not even exist as a
 * class, so those tests were removed rather than "fixed" — implementing them
 * further would contradict the design doc this test suite is meant to track.
 * Secondary-index coverage lives in {@link Section11IndexTest}, which
 * exercises the current {@code INDEX ON ^g(*,...) AS name} / {@code
 * $INDEXLOOKUP} surface rather than this file's old bare-integer-position
 * syntax and internal-global-name assertions.
 */
public class Phase2FeaturesTest {

    @TempDir
    Path tempDir;

    PhaseDB db;
    Interpreter interpreter;

    @BeforeEach
    void setUp() throws IOException {
        db = PhaseDB.open(tempDir.resolve("phase2.db").toString());
        interpreter = new Interpreter(db);
    }

    @AfterEach
    void tearDown() throws IOException {
        db.close();
    }

    private void runScript(String source) {
        Stmt.Routine routine = RoutineBuilder.build("MAIN", source);
        interpreter.run(routine);
    }

    @Test
    void testGraphEdgesAndPath() {
        String script = """
            EDGE FROM ^GRAPH("FRIENDS","Alice") TO "Bob"
            EDGE FROM ^GRAPH("FRIENDS","Bob") TO "Charlie"
            EDGE FROM ^GRAPH("FRIENDS","Charlie") TO "Dave"
            SET result = PATH FROM ^GRAPH("FRIENDS","Alice") TO "Dave"
            """;
        runScript(script);
        assertEquals(
            "Alice,Bob,Charlie,Dave",
            interpreter.environment().get("result")
        );
    }
}
