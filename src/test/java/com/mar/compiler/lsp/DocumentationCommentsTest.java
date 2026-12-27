package com.mar.compiler.lsp;

import com.mar.compiler.driver.MarProjectCompiler;
import com.mar.compiler.driver.MarProjectCompiler.FrontendIssue;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class DocumentationCommentsTest {

    private static Path writeMar(Path root, String rel, String content) throws Exception {
        Path p = root.resolve(rel);
        Files.createDirectories(p.getParent());
        Files.writeString(p, content, StandardCharsets.UTF_8);
        return p;
    }

    /**
     * Finds the 0-based (line, col) of {@code symbol} inside the first line containing {@code lineFragment}
     * and queries LSP hover at the middle of that token.
     */
    private static String hoverOn(MarWorkspaceService ws, Path file, String lineFragment, String symbol) throws Exception {
        List<String> lines = Files.readAllLines(file, StandardCharsets.UTF_8);
        for (int lineIdx = 0; lineIdx < lines.size(); lineIdx++) {
            String line = lines.get(lineIdx);
            if (line.contains(lineFragment)) {
                int col = line.indexOf(symbol);
                assertTrue(col >= 0, "Symbol '" + symbol + "' not found in line: " + line);
                return ws.hover(file, lineIdx, col + Math.min(1, symbol.length() - 1)).orElse("");
            }
        }
        fail("Line fragment not found in " + file.getFileName() + ": " + lineFragment);
        return "";
    }

    @Test
    @DisplayName("Regular comments (// and /* */) and '/** module' with space are not treated as doc/module comments")
    void ignoresNonDocComments(@TempDir Path tempDir) throws Exception {
        Path src = tempDir.resolve("src");
        Path file = writeMar(src, "comments.mar", """
                /** module
                 * Has a space after '/**', so this is NOT a module doc.
                 */
                /* Regular block comment that must not appear in hover. */
                public int plainBlock() {
                    return 1;
                }

                // Line comment that must not appear in hover.
                public int plainLine() {
                    return 2;
                }

                /** Real doc comment for documentedFn. */
                public int documentedFn() {
                    return plainBlock() + plainLine();
                }
                """);
        Path consumer = writeMar(src, "use_comments.mar", """
                import comments;

                int main() {
                    return documentedFn();
                }
                """);

        MarWorkspaceService ws = new MarWorkspaceService(new MarProjectCompiler(), src);
        ws.analyzeFile(consumer);

        String importHover = hoverOn(ws, consumer, "import comments;", "comments");
        assertTrue(importHover.contains("module comments"), "Expected module header: " + importHover);
        assertFalse(importHover.contains("NOT a module doc"), "Spaced '/** module' must not become module doc: " + importHover);

        String blockHover = hoverOn(ws, file, "return plainBlock()", "plainBlock");
        assertFalse(blockHover.contains("Regular block comment"), "Regular /* */ leaked into hover: " + blockHover);

        String lineHover = hoverOn(ws, file, "plainLine();", "plainLine");
        assertFalse(lineHover.contains("Line comment"), "Line comment // leaked into hover: " + lineHover);

        String realHover = hoverOn(ws, consumer, "return documentedFn();", "documentedFn");
        assertTrue(realHover.contains("Real doc comment for documentedFn."), "Expected doc on documentedFn: " + realHover);
    }

    @Test
    @DisplayName("Doc comments attach across classes, structs, enums, variants, constructors, properties, constants, and generic methods")
    void allDocumentableSymbolsAndCrossFileHover(@TempDir Path tempDir) throws Exception {
        Path src = tempDir.resolve("src");
        writeMar(src, "lib.mar", """
                /**module
                 * Core library module summary.
                 * @since 0.1.2
                 */

                /** Color palette enum doc. */
                public enum Color {
                    /** Primary red variant doc. */
                    RED,
                    /** Primary blue variant doc. */
                    BLUE
                }

                /** 2D point struct doc. */
                public struct Point {
                    /** Horizontal coordinate doc. */
                    public int x;
                    /** Vertical coordinate doc. */
                    public int y;

                    /** Creates a point from coordinates. */
                    public Point(int x, int y) {
                        this.x = x;
                        this.y = y;
                    }
                }

                /** Buffer utility class doc. */
                public class Buffer {
                    /** Default capacity constant doc. */
                    public static const int DEFAULT_CAP = 64;

                    private int _size;

                    /** Current byte count property doc. */
                    public int size => _size;

                    /**
                     * Creates a buffer with initial size.
                     * @param initial Initial byte count.
                     */
                    public Buffer(int initial) {
                        this._size = initial;
                    }

                    /**
                     * Echoes a value of any type.
                     * @param value Input value to echo.
                     * @return Same value unchanged.
                     */
                    public <T> T echo(T value) {
                        return value;
                    }
                }

                /** Global version constant doc. */
                public const int LIB_VERSION = 1;
                """);

        Path app = writeMar(src, "app.mar", """
                import lib;

                int main() {
                    Color c = Color.RED;
                    Point p = Point(1, 2);
                    Buffer b = new Buffer(Buffer.DEFAULT_CAP);
                    int s = b.size;
                    int e = b.echo(LIB_VERSION);
                    return p.x + s + e;
                }
                """);

        MarWorkspaceService ws = new MarWorkspaceService(new MarProjectCompiler(), src);
        Map<Path, List<FrontendIssue>> diags = ws.analyzeFile(app);
        List<FrontendIssue> appErrors = diags.getOrDefault(app.toAbsolutePath().normalize(), List.of())
                .stream().filter(i -> !i.warning()).toList();
        assertTrue(appErrors.isEmpty(), "Unexpected errors in app.mar: " + appErrors);

        assertTrue(hoverOn(ws, app, "Color c =", "Color").contains("Color palette enum doc."));
        assertTrue(hoverOn(ws, app, "Color.RED;", "RED").contains("Primary red variant doc."));
        assertTrue(hoverOn(ws, app, "Point p =", "Point").contains("2D point struct doc."));
        assertTrue(hoverOn(ws, app, "return p.x", "x").contains("Horizontal coordinate doc."));
        assertTrue(hoverOn(ws, app, "Buffer b =", "Buffer").contains("Buffer utility class doc."));
        assertTrue(hoverOn(ws, app, "Buffer.DEFAULT_CAP", "DEFAULT_CAP").contains("Default capacity constant doc."));
        assertTrue(hoverOn(ws, app, "int s = b.size;", "size").contains("Current byte count property doc."));
        assertTrue(hoverOn(ws, app, "b.echo(LIB_VERSION)", "echo").contains("Echoes a value of any type."));
        assertTrue(hoverOn(ws, app, "b.echo(LIB_VERSION)", "LIB_VERSION").contains("Global version constant doc."));
    }

    @Test
    @DisplayName("Doc comments work with annotations (@Override, @Deprecated) and inherit from superclass/interface when omitted")
    void annotationsAndInheritedMethodDocs(@TempDir Path tempDir) throws Exception {
        Path src = tempDir.resolve("src");
        writeMar(src, "hierarchy.mar", """
                /** Closable contract doc. */
                public interface Resource {
                    /** Releases underlying system handles. */
                    void release();
                }

                /** Base worker class doc. */
                public class BaseWorker implements Resource {
                    /** Executes the core work unit. */
                    public void work() {}

                    /**
                     * Legacy helper kept for compatibility.
                     * @deprecated Use work() instead.
                     */
                    @Deprecated("Use work() instead.")
                    public void legacyRun() {}

                    @Override
                    public void release() {}
                }

                public class SubWorker extends BaseWorker {
                    @Override
                    public void work() {}
                }
                """);

        Path client = writeMar(src, "client.mar", """
                import hierarchy;

                void runAll(SubWorker w) {
                    w.work();
                    w.release();
                    w.legacyRun();
                }
                """);

        MarWorkspaceService ws = new MarWorkspaceService(new MarProjectCompiler(), src);
        ws.analyzeFile(client);

        String workHover = hoverOn(ws, client, "w.work();", "work");
        assertTrue(workHover.contains("Executes the core work unit."),
                "SubWorker.work() should inherit BaseWorker.work() doc: " + workHover);

        String releaseHover = hoverOn(ws, client, "w.release();", "release");
        assertTrue(releaseHover.contains("Releases underlying system handles."),
                "release() should inherit Resource.release() doc: " + releaseHover);

        String legacyHover = hoverOn(ws, client, "w.legacyRun();", "legacyRun");
        assertTrue(legacyHover.contains("Legacy helper kept for compatibility."),
                "Doc comment before @Deprecated must attach cleanly: " + legacyHover);
        assertTrue(legacyHover.contains("Use work() instead."),
                "Expected @deprecated tag text: " + legacyHover);
    }

    @Test
    @DisplayName("Multiple tags (@param, @throws, @see) and duplicate doc conflict warnings (W2013)")
    void multipleTagsAndConflictWarnings(@TempDir Path tempDir) throws Exception {
        Path src = tempDir.resolve("src");
        Path file = writeMar(src, "ops.mar", """
                /**module
                 * First module doc wins.
                 */
                /**module
                 * Second module doc triggers W2013.
                 */

                /**
                 * First doc on divide (overwritten -> W2013).
                 */
                /**
                 * Divides two integers safely.
                 *
                 * Throws on invalid inputs.
                 *
                 * @param numerator Dividend value.
                 * @param denominator Non-zero divisor value.
                 * @return Quotient of the division.
                 * @throws IllegalArgumentException If denominator is zero.
                 * @throws Exception On unexpected overflow.
                 * @apiNote Pure arithmetic operation.
                 * @implNote Uses signed 32-bit division.
                 * @see ops
                 * @since 0.1.2
                 * @author Mar Stdlib
                 */
                public int divide(int numerator, int denominator) {
                    if (denominator == 0) {
                        throw new IllegalArgumentException("div by zero");
                    }
                    return numerator / denominator;
                }
                """);
        Path caller = writeMar(src, "caller.mar", """
                import ops.divide;

                int main() {
                    return divide(10, 2);
                }
                """);

        MarWorkspaceService ws = new MarWorkspaceService(new MarProjectCompiler(), src);
        Map<Path, List<FrontendIssue>> diags = ws.analyzeFile(caller);

        List<FrontendIssue> opsWarnings = diags.getOrDefault(file.toAbsolutePath().normalize(), List.of())
                .stream().filter(i -> i.warning() && "W2013".equals(i.code())).toList();
        assertEquals(2, opsWarnings.size(),
                "Expected 2 W2013 warnings (duplicate /**module + duplicate symbol doc), got: " + opsWarnings);

        String modHover = hoverOn(ws, caller, "import ops.divide;", "ops");
        assertTrue(modHover.contains("First module doc wins."), "Expected winning module doc: " + modHover);
        assertFalse(modHover.contains("Second module doc triggers W2013."), "Conflicting module doc must be ignored: " + modHover);

        String importSymHover = hoverOn(ws, caller, "import ops.divide;", "divide");
        assertTrue(importSymHover.contains("Divides two integers safely."),
                "Expected symbol doc when hovering on 'divide' in 'import ops.divide;': " + importSymHover);

        String callHover = hoverOn(ws, caller, "return divide(10, 2);", "divide");
        assertFalse(callHover.contains("First doc on divide"), "Overwritten doc must not appear: " + callHover);
        assertTrue(callHover.contains("Divides two integers safely."));
        assertTrue(callHover.contains("Throws on invalid inputs."));
        assertTrue(callHover.contains("`numerator`") && callHover.contains("Dividend value."));
        assertTrue(callHover.contains("`denominator`") && callHover.contains("Non-zero divisor value."));
        assertTrue(callHover.contains("Quotient of the division."));
        assertTrue(callHover.contains("`IllegalArgumentException`") && callHover.contains("If denominator is zero."));
        assertTrue(callHover.contains("`Exception`") && callHover.contains("On unexpected overflow."));
        assertTrue(callHover.contains("Pure arithmetic operation."));
        assertTrue(callHover.contains("Uses signed 32-bit division."));
        assertTrue(callHover.contains("Mar Stdlib"));
    }
}