package zone.rong.formatj.core.comment;

import java.util.List;
import java.util.regex.Pattern;

import zone.rong.formatj.core.lexer.Token;
import zone.rong.formatj.core.lexer.TokenKind;

/**
 * Comments that open or close a custom folding region in an editor: {@code <editor-fold>} and
 * {@code region}, as IntelliJ IDEA, NetBeans and Visual Studio Code read them.
 *
 * <p>Such a comment marks a place in the file and does not describe the code under it.
 */
public final class FoldMarkers {

    private static final Pattern START = Pattern.compile(
        "(//|/\\*)\\s*(<editor-fold\\b|#?region(\\s|\\*/|$)).*",
        Pattern.DOTALL
    );
    private static final Pattern END = Pattern.compile(
        "(//|/\\*)\\s*(</editor-fold\\b|#?endregion(\\s|\\*/|$)).*",
        Pattern.DOTALL
    );

    private FoldMarkers() { }

    public static boolean isMarker(Token trivia) {
        return matches(START, trivia) || isEnd(trivia);
    }

    public static boolean isEnd(Token trivia) {
        return matches(END, trivia);
    }

    /** The index of the last marker in a trivia list, or -1. */
    public static int lastIndex(List<Token> trivia) {
        for (int i = trivia.size() - 1; i >= 0; i--) {
            if (isMarker(trivia.get(i))) {
                return i;
            }
        }
        return -1;
    }

    private static boolean matches(Pattern pattern, Token trivia) {
        return (trivia.kind() == TokenKind.LINE_COMMENT || trivia.kind() == TokenKind.BLOCK_COMMENT) &&
            pattern.matcher(trivia.decodedText()).matches();
    }

}
