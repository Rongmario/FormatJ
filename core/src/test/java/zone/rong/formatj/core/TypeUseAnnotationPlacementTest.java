package zone.rong.formatj.core;

import org.junit.jupiter.api.Test;
import zone.rong.formatj.api.Style;
import zone.rong.formatj.api.rules.AnnotationPlacement;
import zone.rong.formatj.api.rules.AnnotationRules;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * An annotation written after a keyword modifier annotates the type, so it stays beside the type
 * whatever the declaration placement asks for.
 */
class TypeUseAnnotationPlacementTest {

    private static String format(String source) {
        Style style = Style.builder()
            .set(AnnotationRules.DECLARATION_PLACEMENT, AnnotationPlacement.NEW_LINE)
            .set(AnnotationRules.FIELD_PLACEMENT, AnnotationPlacement.NEW_LINE)
            .set(AnnotationRules.PARAMETER_PLACEMENT, AnnotationPlacement.NEW_LINE)
            .build();
        String formatted = FormatJ.newFormatter().style(style).build().format(source);
        assertEquals(formatted, FormatJ.newFormatter().style(style).build().format(formatted));
        return formatted;
    }

    private static String member(String declaration) {
        return "class A {\n\n    " + declaration.replace("\n", "\n    ").replace("    \n", "\n") + "\n\n}\n";
    }

    @Test
    void anAnnotationAfterAModifierStaysBesideTheReturnType() {
        String expected = member("public static @Nullable String joined(String id) {\n    return id;\n}");
        assertEquals(expected, format(expected));
    }

    @Test
    void aReturnTypeSplitFromItsAnnotationJoinsIt() {
        String source = member("public static @Nullable\nString joined(String id) {\n    return id;\n}");
        String expected = member("public static @Nullable String joined(String id) {\n    return id;\n}");
        assertEquals(expected, format(source));
    }

    @Test
    void aDeclarationAnnotationKeepsItsOwnLine() {
        String source = member("@Override public @Nullable Foo bar() {\n    return null;\n}");
        String expected = member("@Override\npublic @Nullable Foo bar() {\n    return null;\n}");
        assertEquals(expected, format(source));
    }

    @Test
    void anAnnotationBetweenModifiersStaysInline() {
        String expected = member("public @Deprecated static void run() {\n    go();\n}");
        assertEquals(expected, format(expected));
    }

    @Test
    void aGenericMethodKeepsItsAnnotatedReturnType() {
        String expected = member("public static <T> @Nullable T generic() {\n    return null;\n}");
        assertEquals(expected, format(expected));
    }

    @Test
    void aFieldKeepsItsAnnotatedType() {
        String expected = member("private static @Nullable String field;");
        assertEquals(expected, format(expected));
    }

    @Test
    void aLocalVariableKeepsItsAnnotatedType() {
        String expected = member("void run() {\n    final @Nullable String local = null;\n}");
        assertEquals(expected, format(expected));
    }

    @Test
    void aParameterKeepsItsAnnotatedType() {
        String expected = member("void run(final @Nullable String parameter) {\n    go();\n}");
        assertEquals(expected, format(expected));
    }

}
