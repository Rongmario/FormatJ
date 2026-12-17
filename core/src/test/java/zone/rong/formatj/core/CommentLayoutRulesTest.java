package zone.rong.formatj.core;

import java.util.function.Consumer;

import org.junit.jupiter.api.Test;
import zone.rong.formatj.api.FormatRequest;
import zone.rong.formatj.api.FormatResult;
import zone.rong.formatj.api.Formatter;
import zone.rong.formatj.api.Style;
import zone.rong.formatj.api.StyleBuilder;
import zone.rong.formatj.api.rules.AlignmentPolicy;
import zone.rong.formatj.api.rules.AlignmentRules;
import zone.rong.formatj.api.rules.CommentReflow;
import zone.rong.formatj.api.rules.CommentRules;
import zone.rong.formatj.api.rules.PreservationRules;
import zone.rong.formatj.api.rules.WrapPolicy;
import zone.rong.formatj.api.rules.WrappingRules;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The three {@code comments.*} layout rules that were in the catalogue before they changed output:
 * trailing-comment-column, keep-first-column-comments, and indent-with-code.
 */
class CommentLayoutRulesTest {

    private static int commentColumn(String source, String needle) {
        int found = source.indexOf(needle);
        assertTrue(found >= 0, () -> "missing " + needle + " in:\n" + source);
        int lineStart = source.lastIndexOf('\n', found) + 1;
        int lineEnd = source.indexOf('\n', found);
        String line = source.substring(lineStart, lineEnd < 0 ? source.length() : lineEnd);
        int comment = line.indexOf("//");
        assertTrue(comment >= 0, () -> "no trailing comment on: " + line);
        return comment + 1;
    }

    private static void assertFixedPoint(String source, Consumer<StyleBuilder> configure) {
        String once = format(source, configure);
        assertEquals(once, format(once, configure));
    }

    private static String format(String source, Consumer<StyleBuilder> configure) {
        StyleBuilder builder = Style.builder();
        configure.accept(builder);
        Formatter formatter = FormatJ.newFormatter().style(builder.build()).build();
        FormatResult result = formatter.format(FormatRequest.of(source).withName("A.java"));
        assertFalse(result.hasErrors(), () -> result.diagnostics().toString());
        return result.text();
    }

    @Test
    void trailingCommentsArePaddedToTheConfiguredColumn() {
        String source = "class A {\n\n    private int x; // one\n    private String name; // two\n\n}\n";

        String formatted = format(source, style -> style.set(CommentRules.TRAILING_COMMENT_COLUMN, 40));

        assertEquals(40, commentColumn(formatted, "private int x;"));
        assertEquals(40, commentColumn(formatted, "private String name;"));
        assertFixedPoint(source, style -> style.set(CommentRules.TRAILING_COMMENT_COLUMN, 40));
    }

    @Test
    void aZeroTrailingCommentColumnLeavesTheCommentAgainstTheCode() {
        String source = "class A {\n\n    private int x; // one\n\n}\n";

        String formatted = format(source, style -> { });

        assertTrue(formatted.contains("private int x; // one"), formatted);
        assertTrue(commentColumn(formatted, "private int x;") < 40, formatted);
    }

    @Test
    void aLineAlreadyPastTheColumnKeepsItsOrdinarySpacing() {
        String source = "class A {\n\n    private String aVeryLongFieldNameIndeed; // note\n\n}\n";

        String formatted = format(source, style -> style.set(CommentRules.TRAILING_COMMENT_COLUMN, 20));

        assertTrue(formatted.contains("aVeryLongFieldNameIndeed; // note"), formatted);
        assertTrue(commentColumn(formatted, "aVeryLongFieldNameIndeed;") > 20, formatted);
    }

    @Test
    void alignmentCanStillPushARunPastTheColumn() {
        String source = "class A {\n\n    private int x; // one\n" +
            "    private String aVeryLongFieldNameIndeed; // two\n\n}\n";

        String formatted = format(
            source,
            style -> style.set(CommentRules.TRAILING_COMMENT_COLUMN, 40)
                .set(AlignmentRules.TRAILING_COMMENTS, AlignmentPolicy.ALIGN_ON_COLUMN)
        );

        int first = commentColumn(formatted, "private int x;");
        int second = commentColumn(formatted, "aVeryLongFieldNameIndeed;");
        assertEquals(second, first, formatted);
        assertTrue(first >= 40, formatted);
    }

    @Test
    void trailingCommentMinSpacesAreStillHonouredWhenPaddingToAColumn() {
        String source = "class A {\n\n    private int x; // one\n\n}\n";

        String formatted = format(
            source,
            style -> style.set(CommentRules.TRAILING_COMMENT_COLUMN, 40)
                .set(CommentRules.TRAILING_COMMENT_MIN_SPACES, 2)
        );

        assertEquals(40, commentColumn(formatted, "private int x;"));
        int lineStart = formatted.lastIndexOf('\n', formatted.indexOf("//")) + 1;
        String line = formatted.substring(lineStart, formatted.indexOf('\n', lineStart));
        assertTrue(line.contains(";  "), line);
    }

    @Test
    void aFirstColumnCommentIsIndentedWithTheCodeByDefault() {
        String source = """
                class A {

                    void f() {
                // note
                        int x = 1;
                    }

                }
                """;

        String formatted = format(source, style -> { });

        assertTrue(formatted.contains("        // note\n        int x = 1;"), formatted);
        assertFalse(formatted.contains("\n// note\n"), formatted);
    }

    @Test
    void aFirstColumnCommentStaysInColumnOneWhenAsked() {
        String source = """
                class A {

                    void f() {
                // note
                        int x = 1;
                    }

                }
                """;

        String formatted = format(source, style -> style.set(CommentRules.KEEP_FIRST_COLUMN_COMMENTS, true));

        assertTrue(formatted.contains("    void f() {\n// note\n        int x = 1;"), formatted);
        assertFixedPoint(source, style -> style.set(CommentRules.KEEP_FIRST_COLUMN_COMMENTS, true));
    }

    @Test
    void aFirstColumnBlockCommentStaysInColumnOneWhenAsked() {
        String source = """
                class A {

                    void f() {
                /* note */
                        int x = 1;
                    }

                }
                """;

        String formatted = format(source, style -> style.set(CommentRules.KEEP_FIRST_COLUMN_COMMENTS, true));

        assertTrue(formatted.contains("    void f() {\n/* note */\n        int x = 1;"), formatted);
    }

    @Test
    void aFirstColumnCommentBeforeAClosingBraceStaysInColumnOneWhenAsked() {
        String source = """
                class A {

                    void f() {
                        int x = 1;
                // end
                    }

                }
                """;

        String formatted = format(source, style -> style.set(CommentRules.KEEP_FIRST_COLUMN_COMMENTS, true));

        assertTrue(formatted.contains("        int x = 1;\n// end\n    }"), formatted);
    }

    @Test
    void onlyFirstColumnCommentsArePinnedWhenIndentWithCodeIsOn() {
        String source = """
                class A {

                    void f() {
                // keep
                    // move
                        int x = 1;
                    }

                }
                """;

        String formatted = format(source, style -> style.set(CommentRules.KEEP_FIRST_COLUMN_COMMENTS, true));

        assertTrue(formatted.contains("    void f() {\n// keep\n        // move\n        int x = 1;"), formatted);
    }

    @Test
    void indentWithCodeOffKeepsTheAuthorsCommentIndent() {
        String source = """
                class A {

                    void f() {
                  // two
                        int x = 1;
                    }

                }
                """;

        String formatted = format(source, style -> style.set(CommentRules.INDENT_WITH_CODE, false));

        assertTrue(formatted.contains("    void f() {\n  // two\n        int x = 1;"), formatted);
        assertFixedPoint(source, style -> style.set(CommentRules.INDENT_WITH_CODE, false));
    }

    @Test
    void indentWithCodeOnMovesAShallowCommentToTheFollowingStatement() {
        String source = """
                class A {

                    void f() {
                  // two
                        int x = 1;
                    }

                }
                """;

        String formatted = format(source, style -> { });

        assertTrue(formatted.contains("        // two\n        int x = 1;"), formatted);
    }

    @Test
    void aFirstColumnCommentInAnUnbracedBodyStaysInColumnOneWhenAsked() {
        String source = """
                class A {

                    void f() {
                        if (ready)
                // keep
                            return;
                    }

                }
                """;

        String formatted = format(source, style -> style.set(CommentRules.KEEP_FIRST_COLUMN_COMMENTS, true));

        assertTrue(formatted.contains("        if (ready) {\n// keep\n            return;"), formatted);
    }

    @Test
    void aTrailingLineCommentKeepsAnArrayInitializerChopped() {
        String source = """
                class A {

                    private static final int[] C = new int[] {
                        0xFFAA00, // Orange
                        0xFFFF55, // Yellow
                        0x55FFFF, // Cyan
                    };

                }
                """;
        Consumer<StyleBuilder> configure = style -> style.set(
            WrappingRules.ARRAY_INITIALIZERS,
            WrapPolicy.CHOP_DOWN_IF_LONG
        )
            .set(PreservationRules.KEEP_ARRAY_INITIALIZER_LAYOUT, false);

        assertEquals(source, format(source, configure));
        assertFixedPoint(source, configure);
    }

    @Test
    void aTrailingLineCommentKeepsCallArgumentsChopped() {
        String source = """
                class A {

                    void m() {
                        f(
                            1, // one
                            2 // two
                        );
                    }

                }
                """;
        Consumer<StyleBuilder> configure = style -> style.set(
            WrappingRules.METHOD_ARGUMENTS,
            WrapPolicy.CHOP_DOWN_IF_LONG
        );

        assertEquals(source, format(source, configure));
        assertFixedPoint(source, configure);
    }

    /** 1-based column of the first {@code //} on the line that contains {@code needle}. */
    @Test
    void codePulledOntoACommentedLineStartsTheNextLine() {
        String source = "class A {\n    void m() //x\n    { // pad\n    }\n}\n";

        String formatted = format(source, style -> { });

        assertTrue(formatted.contains("void m() //x\n    { // pad\n"), formatted);
    }

    @Test
    void anOperatorFollowedByACommentStaysAtTheEndOfItsLine() {
        String source = "class A {\n    boolean m() {\n        return a && // first\n                b;\n    }\n}\n";

        String formatted = format(source, style -> { });

        assertTrue(formatted.contains("return a && // first\n            b;"), formatted);
    }

    @Test
    void anInlineBlockCommentStaysWhereTheAuthorPutIt() {
        String source = "class A {\n    void m() {\n        f(a, /*b*/ true, c /*d*/);\n    }\n}\n";

        String formatted = format(source, style -> { });

        assertTrue(formatted.contains("f(a, /*b*/ true, c /*d*/);"), formatted);
    }

    @Test
    void aJavadocLineWithoutAStarKeepsItsIndentation() {
        String source = "class A {\n  /**\n * Sample:\n<pre>{@code\n// note\nif (a) {\n    x();\n}\n}</pre>\n */\n" +
            "  void m() {}\n}\n";

        String formatted = format(source, style -> { });

        assertTrue(formatted.contains("\n<pre>{@code\n// note\nif (a) {\n    x();\n}\n}</pre>\n"), formatted);
    }

    @Test
    void aCommentAboveAnElementLeavesTheElementOnOneLine() {
        String source = "class A {\n    int[][] p = {\n        // note\n        {7, 4},\n        {7, 5}};\n}\n";

        String formatted = format(source, style -> { });

        assertTrue(formatted.contains("        // note\n        { 7, 4 },\n"), formatted);
    }

    @Test
    void aCommentAboveAnOperatorStaysAboveIt() {
        String source = "class A {\n    String s = \"a\"\n            // note\n            + \"b\";\n}\n";

        String formatted = format(source, style -> { });

        assertTrue(formatted.contains("String s = \"a\"\n        // note\n        + \"b\";"), formatted);
    }

    @Test
    void commentedDeclaratorsTakeALineEach() {
        String source = "class A {\n    int a = 1, // one\n    b = 2;\n}\n";

        String formatted = format(source, style -> { });

        assertTrue(formatted.contains("int a = 1, // one\n        b = 2;"), formatted);
    }

    @Test
    void aCommentOnItsOwnLineAboveAReturnValueStaysThere() {
        String source = "class A {\n    int m() {\n        return\n            // note\n            a;\n    }\n}\n";

        String formatted = format(source, style -> { });

        assertTrue(formatted.contains("return\n            // note\n            a;"), formatted);
    }

    @Test
    void lineCommentProseIsSpacedFromItsSlashes() {
        String source = """
                class A {

                    void f() {
                        //TODO tidy this up
                        //foo();
                        //if (x) {
                        //----------
                        //noinspection unchecked
                        g(); //trailing note
                    }

                }
                """;
        String expected = """
                class A {

                    void f() {
                        // TODO tidy this up
                        //foo();
                        //if (x) {
                        //----------
                        //noinspection unchecked
                        g(); // trailing note
                    }

                }
                """;
        assertEquals(expected, format(source, style -> style.set(CommentRules.SPACE_AFTER_LINE_COMMENT, true)));
        assertEquals(source, format(source, style -> { }));
    }

    @Test
    void foldMarkersAreNeverReworded() {
        String source = """
                class T {

                    void f() {
                        //region Setup
                        // region Nested
                        // prose under the marker
                        g();
                        // endregion
                        //endregion
                        h();
                    }

                }
                """;
        assertEquals(
            source,
            format(
                source,
                style -> style.set(CommentRules.SPACE_AFTER_LINE_COMMENT, true)
                    .set(CommentRules.REFLOW, CommentReflow.REFLOW_TO_LINE_LENGTH)
            )
        );
    }

}
