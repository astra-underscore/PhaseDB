import static org.junit.jupiter.api.Assertions.assertEquals;

import com.phase.db.PhaseDB;
import com.phase.db.lang.Interpreter;
import com.phase.db.lang.PicFormat;
import com.phase.db.lang.RoutineBuilder;
import com.phase.db.lang.Stmt;
import java.io.File;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * Functional coverage for design doc §8.2: PICTURE-style value formatting
 * folded into string interpolation ({@code "{expr:mask}"}), backed by the
 * revived {@link PicFormat}.
 */
public class Section8PictureFormatTest {

    private PhaseDB db;
    private StringBuilder output;
    private Interpreter interp;

    @BeforeEach
    public void setup() throws Exception {
        File f = new File("/tmp/phase8_picture_test.db");
        if (f.exists()) f.delete();
        db = PhaseDB.open(f.getAbsolutePath());
        output = new StringBuilder();
        interp = new Interpreter(db, output);
    }

    @AfterEach
    public void teardown() throws Exception {
        db.close();
        new File("/tmp/phase8_picture_test.db").delete();
    }

    private void runScript(String script) {
        output.setLength(0);
        Stmt.Routine r = RoutineBuilder.build("TEST", script);
        interp.runFromLine(r, 0);
    }

    // ---- PicFormat unit-level coverage ---------------------------------

    @Test
    public void testDigitCodeZeroPads() {
        assertEquals("00000042", PicFormat.format("9(8)", "42"));
    }

    @Test
    public void testDigitCodeWithLiteralSeparators() {
        assertEquals("2024-01-15", PicFormat.format("9(4)-99-99", "20240115"));
    }

    @Test
    public void testDecimalMaskInsertsPoint() {
        assertEquals("001234.56", PicFormat.format("9(6)V99", "1234.56"));
    }

    @Test
    public void testDecimalMaskTruncatesExtraFractionDigits() {
        assertEquals("000012.34", PicFormat.format("9(6)V99", "12.345"));
    }

    @Test
    public void testTextModePadsWithSpaces() {
        assertEquals("AB   ", PicFormat.format("X(5)", "AB"));
    }

    @Test
    public void testDigitOverflowFillsWithHash() {
        assertEquals("###", PicFormat.format("9(3)", "12345"));
    }

    @Test
    public void testTextOverflowFillsWithHash() {
        assertEquals("#####", PicFormat.format("X(5)", "TOOLONGVALUE"));
    }

    // ---- Wired through string interpolation ----------------------------

    @Test
    public void testInterpolationAppliesMask() {
        runScript(
            " SET total=1234.5\n" + " WRITE \"Total: {total:9(6)V99}\",!"
        );
        assertEquals("Total: 001234.50", output.toString().trim());
    }

    @Test
    public void testInterpolationMaskWithId() {
        runScript(" SET id=42\n" + " WRITE \"Order {id:9(8)}\",!");
        assertEquals("Order 00000042", output.toString().trim());
    }

    @Test
    public void testInterpolationComposesWithSliceSugar() {
        // §8.2: "{name[1:20]:X(20)} truncates then formats, in one
        // expression, with no additional mechanism."
        runScript(
            " SET name=\"ABCDEFGHIJ\"\n" + " WRITE \"{name[1:5]:X(5)}\",!"
        );
        assertEquals("ABCDE", output.toString().trim());
    }
}
