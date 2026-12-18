package zone.rong.formatj.core.rewrite;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import zone.rong.formatj.api.rules.WrappingRules;
import zone.rong.formatj.core.cst.GreenNode;
import zone.rong.formatj.core.cst.ProgramTokens;
import zone.rong.formatj.core.cst.SyntaxKind;
import zone.rong.formatj.core.cst.SyntaxToken;
import zone.rong.formatj.core.lexer.JavaLexer;
import zone.rong.formatj.core.lexer.Token;
import zone.rong.formatj.core.lexer.TokenKind;

/**
 * Splits string literals that run past the line length into concatenations.
 *
 * <p>Where a literal lands is only known once the file is printed, so this runs between layout passes
 * rather than in the {@link RewriteStage}. Each pass splits the literals the last print left too long,
 * and the caller prints again until nothing more splits. Pieces land on other columns than the literal
 * did, so a literal whose pieces still overflow is split again from its original text with a narrower
 * budget, never by cutting a piece further. Pieces that land on one line are joined again, which always
 * fits because the joined line is shorter.
 *
 * <p>Literals the author already joined with {@code +} split as one string once any of them is too
 * long, so the pieces fill each line instead of leaving the short tail of one literal on a line of its
 * own.
 *
 * <p>The pieces are built into the same left-leaning chain the parser makes of {@code a + b + c}, so
 * the reprinted file parses back to the tree that printed it.
 */
public final class StringSplit {

    private final int maxWidth;
    private final int tabWidth;

    // Every piece, including the literals not yet split, mapped to the original literal's position.
    private final Map<GreenNode.Leaf, Integer> origin = new IdentityHashMap<>();
    private final Map<Integer, List<String>> split = new LinkedHashMap<>();
    // Literals joined by + into the run that starts at the mapped position, which splits as one string.
    private final Map<Integer, Integer> runHead = new LinkedHashMap<>();
    private final Map<Integer, List<String>> runTokens = new LinkedHashMap<>();
    private final Map<Integer, Integer> budgets = new LinkedHashMap<>();
    private final Map<Integer, List<String>> chosen = new LinkedHashMap<>();

    private GreenNode runsOf;

    public StringSplit(GreenNode original, int maxWidth, int tabWidth) {
        this.maxWidth = maxWidth;
        this.tabWidth = tabWidth;
        ProgramTokens.positions(original).forEach((leaf, position) -> {
            if (leaf.token().token().kind() == TokenKind.STRING_LITERAL) {
                origin.put(leaf, position);
            }
        });
    }

    /**
     * The string literal leaves of {@code root} that {@code +} can be put inside without changing how
     * the expression around them parses.
     */
    public static Set<GreenNode.Leaf> splittable(GreenNode root) {
        Set<GreenNode.Leaf> found = Collections.newSetFromMap(new IdentityHashMap<>());
        collectSplittable(root, found);
        return found;
    }

    /**
     * A literal's lexeme cut after spaces and {@code \n} escapes into pieces of at most {@code budget}
     * characters each, quotes included. A word longer than the budget is a piece of its own, so a
     * literal without spaces, such as a pattern or a character set, stays whole.
     *
     * @param cuts offsets into the content where a word also ends, as where the author ended a literal
     */
    static List<String> pieces(String lexeme, int budget, Set<Integer> cuts) {
        String content = lexeme.substring(1, lexeme.length() - 1);
        List<String> words = new ArrayList<>();
        int wordStart = 0;
        int i = 0;
        while (i < content.length()) {
            int unit = escapeLength(content, i);
            i += unit;
            boolean space = unit == 1 && content.charAt(i - 1) == ' ';
            boolean newline = unit == 2 && content.charAt(i - 1) == 'n';
            // A run of leading spaces is not a word, so a piece is never only spaces.
            boolean afterWord = space &&
                i < content.length() &&
                content.charAt(i) != ' ' &&
                !content.substring(wordStart, i).isBlank();
            if (i < content.length() && (newline || afterWord || cuts.contains(i))) {
                words.add(content.substring(wordStart, i));
                wordStart = i;
            }
        }
        words.add(content.substring(wordStart));

        List<String> pieces = new ArrayList<>();
        StringBuilder piece = new StringBuilder();
        int newline = -1;
        for (String word : words) {
            while (!piece.isEmpty() && piece.length() + word.length() + 2 > budget) {
                // A line of a multi-line string reads better whole, so a piece ends at its last newline.
                int cut = newline > 0 ? newline : piece.length();
                pieces.add('"' + piece.substring(0, cut) + '"');
                piece.delete(0, cut);
                newline = -1;
            }
            piece.append(word);
            if (word.endsWith("\\n")) {
                newline = piece.length();
            }
        }
        pieces.add('"' + piece.toString() + '"');
        return pieces;
    }

    private static void collectSplittable(GreenNode node, Set<GreenNode.Leaf> found) {
        // An annotation's strings stay whole: they are values tools read back, and the annotation sits
        // on a line of its own anyway.
        if (node instanceof GreenNode.Leaf || node.kind().isVerbatim() || node.kind() == SyntaxKind.ANNOTATION) {
            return;
        }
        List<GreenNode> children = node.children();
        for (int i = 0; i < children.size(); i++) {
            GreenNode child = children.get(i);
            GreenNode.Leaf literal = stringLiteral(child);
            if (literal != null && concatenates(node, i)) {
                found.add(literal);
            }
            collectSplittable(child, found);
        }
    }

    /** Whether child {@code index} of {@code parent} may become {@code a + b}. */
    private static boolean concatenates(GreenNode parent, int index) {
        List<GreenNode> children = parent.children();
        boolean last = index == children.size() - 1;
        return switch (parent.kind()) {
            case BINARY_EXPRESSION -> isPlus(parent);
            case ARGUMENTS, ARRAY_INITIALIZER, PARENTHESIZED_EXPRESSION -> true;
            case VARIABLE_DECLARATOR, ASSIGNMENT_EXPRESSION, DEFAULT_VALUE, LAMBDA_EXPRESSION -> last;
            case RETURN_STATEMENT, YIELD_STATEMENT -> index == 1;

            // Only an arrow case of a switch expression has a bare literal for a statement.
            case EXPRESSION_STATEMENT -> index == 0;
            case TERNARY_EXPRESSION -> index == 2 || index == 4;
            case ASSERT_STATEMENT -> index == 3;
            default -> false;
        };
    }

    private static boolean isPlus(GreenNode binary) {
        List<GreenNode> children = binary.children();
        return children.size() == 3 &&
            children.get(1) instanceof GreenNode.Leaf operator &&
            operator.lexeme().equals("+");
    }

    /** The leaf of a plain string literal expression, or null. */
    private static GreenNode.Leaf stringLiteral(GreenNode node) {
        if (node.kind() != SyntaxKind.LITERAL || !(node.children().getFirst() instanceof GreenNode.Leaf leaf)) {
            return null;
        }
        Token token = leaf.token().token();
        return token.kind() == TokenKind.STRING_LITERAL && !token.hasUnicodeEscape() ? leaf : null;
    }

    /** How many characters the escape or plain character at {@code i} spans. */
    private static int escapeLength(String content, int i) {
        if (content.charAt(i) != '\\') {
            return 1;
        }
        char first = content.charAt(i + 1);
        if (first < '0' || first > '7') {
            return 2;
        }
        int digits = first <= '3' ? 3 : 2;
        int length = 1;
        while (length < digits && i + 1 + length < content.length()) {
            char next = content.charAt(i + 1 + length);
            if (next < '0' || next > '7') {
                break;
            }
            length++;
        }
        return 1 + length;
    }

    /** {@code left + a + b + ...}, using {@code operator} for the first link when there is one. */
    private static GreenNode chain(GreenNode left, List<GreenNode> operands, GreenNode operator) {
        GreenNode chain = left;
        for (GreenNode operand : operands) {
            GreenNode plus = operator != null ? operator : Synthetic.operator("+");
            operator = null;
            chain = GreenNode.branch(SyntaxKind.BINARY_EXPRESSION, List.of(chain, plus, operand));
        }
        return chain;
    }

    /** The pieces with every run printed on one line joined into one piece. */
    private static List<String> joinSharedLines(List<String> pieces, List<Integer> lines) {
        List<String> joined = new ArrayList<>();
        for (int i = 0; i < pieces.size(); i++) {
            String piece = pieces.get(i);
            if (i > 0 && lines.get(i).equals(lines.get(i - 1))) {
                String last = joined.removeLast();
                joined.add(last.substring(0, last.length() - 1) + piece.substring(1));
            } else {
                joined.add(piece);
            }
        }
        return joined;
    }

    /** Whether the literal ends in an octal escape that a following digit would extend. */
    private static boolean endsInOctalEscape(String lexeme) {
        String content = lexeme.substring(1, lexeme.length() - 1);
        int last = -1;
        for (int i = 0; i < content.length(); i += escapeLength(content, i)) {
            last = i;
        }
        return last >= 0 &&
            content.charAt(last) == '\\' &&
            content.length() > last + 1 &&
            content.charAt(last + 1) >= '0' &&
            content.charAt(last + 1) <= '7';
    }

    /**
     * Splits every eligible literal of {@code base} that {@code printed}, the print of {@code current},
     * shows running past the line length.
     *
     * @param base the unsplit tree every pass splits from
     * @param current the tree the last pass returned, or {@code base} on the first pass
     * @return the newly split tree, or {@code current} itself when no split changed
     */
    public GreenNode apply(GreenNode base, GreenNode current, String printed) {
        List<GreenNode.Leaf> literals = new ArrayList<>();
        for (GreenNode.Leaf leaf : ProgramTokens.leaves(current)) {
            if (leaf.token().token().kind() == TokenKind.STRING_LITERAL) {
                literals.add(leaf);
            }
        }
        Set<GreenNode.Leaf> eligible = splittable(current);
        if (runsOf != base) {
            runsOf = base;
            findRuns(base, splittable(base));
        }
        List<String> lines = printed.lines().toList();

        // Per original literal, the narrowest budget any of its pieces asks for, and the line of each piece.
        Map<Integer, Integer> wanted = new LinkedHashMap<>();
        Map<Integer, List<Integer>> pieceLines = new LinkedHashMap<>();
        int index = 0;
        for (Token token : JavaLexer.tokenize(printed)) {
            if (token.kind() != TokenKind.STRING_LITERAL) {
                continue;
            }
            GreenNode.Leaf leaf = index < literals.size() ? literals.get(index++) : null;
            if (leaf == null || !leaf.lexeme().equals(token.text())) {
                // The print and the tree disagree, so nothing printed can be pinned on a leaf.
                return current;
            }
            Integer position = origin.get(leaf);
            if (!eligible.contains(leaf) || position == null || Synthetic.carriesComments(leaf)) {
                continue;
            }
            position = runHead.getOrDefault(position, position);
            pieceLines.computeIfAbsent(position, key -> new ArrayList<>()).add(token.line());
            String line = lines.get(token.line() - 1);
            int start = visualColumn(line, token.column() - 1);
            int end = visualColumn(line, token.column() - 1 + token.length());
            String rest = line.substring(token.column() - 1 + token.length()).stripTrailing();
            // Closers and a trailing + cannot move to another line without the literal.
            int attached = rest.chars().allMatch(c -> ")];,}+ ".indexOf(c) >= 0) ? rest.length() : 0;
            if (end + attached <= maxWidth) {
                continue;
            }
            int budget = Math.max(maxWidth - start - Math.max(2, attached), maxWidth / 3);
            wanted.merge(position, budget, Math::min);
        }

        Map<Integer, String> lexemes = new LinkedHashMap<>();
        for (GreenNode.Leaf leaf : ProgramTokens.leaves(base)) {
            Integer position = origin.get(leaf);
            if (position != null) {
                lexemes.put(position, leaf.lexeme());
            }
        }
        runTokens.forEach((head, tokens) -> {
            StringBuilder joined = new StringBuilder("\"");
            for (int i = 0; i < tokens.size(); i += 2) {
                joined.append(tokens.get(i), 1, tokens.get(i).length() - 1);
            }
            lexemes.put(head, joined.append('"').toString());
        });
        boolean changed = false;
        for (Map.Entry<Integer, Integer> entry : wanted.entrySet()) {
            Integer previous = budgets.get(entry.getKey());
            if (previous == null || entry.getValue() < previous) {
                budgets.put(entry.getKey(), entry.getValue());
                List<String> tokens = runTokens.getOrDefault(entry.getKey(), List.of());
                Set<Integer> cuts = new HashSet<>();
                int offset = 0;
                for (int i = 0; i + 2 < tokens.size(); i += 2) {
                    offset += tokens.get(i).length() - 2;
                    cuts.add(offset);
                }
                chosen.put(entry.getKey(), pieces(lexemes.get(entry.getKey()), entry.getValue(), cuts));
                changed = true;
            }
        }
        for (Map.Entry<Integer, List<String>> entry : chosen.entrySet()) {
            List<Integer> onLines = pieceLines.get(entry.getKey());
            if (wanted.containsKey(entry.getKey()) || onLines == null || onLines.size() != entry.getValue().size()) {
                continue;
            }
            List<String> joined = joinSharedLines(entry.getValue(), onLines);
            if (joined.size() < entry.getValue().size()) {
                entry.setValue(joined);
                changed = true;
            }
        }
        if (!changed) {
            return current;
        }

        Map<GreenNode.Leaf, List<String>> pieces = new IdentityHashMap<>();
        Set<GreenNode.Leaf> joined = Collections.newSetFromMap(new IdentityHashMap<>());
        for (GreenNode.Leaf leaf : ProgramTokens.leaves(base)) {
            Integer position = origin.get(leaf);
            Integer head = runHead.get(position);
            if (head != null && chosen.containsKey(head)) {
                joined.add(leaf);
                continue;
            }
            List<String> cut = chosen.get(position);
            if (cut != null && (cut.size() > 1 || runTokens.containsKey(position))) {
                pieces.put(leaf, cut);
            }
        }
        return rebuild(base, pieces, joined);
    }

    /** One edit per split literal, from its original lexeme to the pieces {@code tree} now holds. */
    public List<TokenEdit> edits(GreenNode tree) {
        Map<Integer, List<String>> inserted = new LinkedHashMap<>();
        for (GreenNode.Leaf leaf : ProgramTokens.leaves(tree)) {
            Integer position = origin.get(leaf);
            if (position != null && split.containsKey(position)) {
                List<String> tokens = inserted.computeIfAbsent(position, key -> new ArrayList<>());
                if (!tokens.isEmpty()) {
                    tokens.add("+");
                }
                tokens.add(leaf.lexeme());
            }
        }
        List<TokenEdit> edits = new ArrayList<>();
        inserted.entrySet().removeIf(entry -> entry.getValue().equals(split.get(entry.getKey())));
        inserted.forEach((position, tokens) -> edits.add(new TokenEdit(
            WrappingRules.SPLIT_LONG_STRINGS,
            "split a long string literal",
            position,
            split.get(position),
            tokens,
            TokenEdit.Bias.INNERMOST_FIRST
        )));
        return edits;
    }

    /**
     * Links each literal that follows another across a {@code +} to the first literal of their run.
     * Only literals whose tokens sit side by side in the original program join, so the run is one
     * stretch of tokens an edit can replace.
     */
    private void findRuns(GreenNode node, Set<GreenNode.Leaf> eligible) {
        if (node instanceof GreenNode.Leaf || node.kind().isVerbatim()) {
            return;
        }
        for (GreenNode child : node.children()) {
            findRuns(child, eligible);
        }
        if (node.kind() != SyntaxKind.BINARY_EXPRESSION || !isPlus(node)) {
            return;
        }
        GreenNode left = node.children().getFirst();
        GreenNode.Leaf previous = stringLiteral(left) != null
            ? stringLiteral(left)
            : left.kind() == SyntaxKind.BINARY_EXPRESSION && isPlus(left)
                ? stringLiteral(left.children().get(2))
                : null;
        GreenNode.Leaf next = stringLiteral(node.children().get(2));
        Integer from = origin.get(previous);
        Integer to = origin.get(next);
        if (from == null ||
            to == null ||
            to != from + 2 ||
            !eligible.contains(previous) ||
            !eligible.contains(next) ||
            Synthetic.carriesComments(previous) ||
            Synthetic.carriesComments(next) ||
            Synthetic.carriesComments(node.children().get(1)) ||
            endsInOctalEscape(previous.lexeme()) &&
                next.lexeme().length() > 2 &&
                next.lexeme().charAt(1) >= '0' &&
                next.lexeme().charAt(1) <= '7') {
            return;
        }
        int head = runHead.getOrDefault(from, from);
        runHead.put(to, head);
        List<String> tokens = runTokens.computeIfAbsent(head, key -> new ArrayList<>(List.of(previous.lexeme())));
        tokens.add("+");
        tokens.add(next.lexeme());
    }

    private int visualColumn(String line, int index) {
        int column = 0;
        for (int i = 0; i < index; i++) {
            column = line.charAt(i) == '\t' ? (column / tabWidth + 1) * tabWidth : column + 1;
        }
        return column;
    }

    private GreenNode rebuild(GreenNode node, Map<GreenNode.Leaf, List<String>> pieces, Set<GreenNode.Leaf> joined) {
        if (node instanceof GreenNode.Leaf || node.kind().isVerbatim()) {
            return node;
        }
        List<GreenNode> children = new ArrayList<>(node.children());
        boolean changed = false;
        for (int i = 0; i < children.size(); i++) {
            GreenNode child = children.get(i);
            GreenNode rebuilt = rebuild(child, pieces, joined);
            GreenNode.Leaf literal = stringLiteral(child);
            boolean rightOperand = node.kind() == SyntaxKind.BINARY_EXPRESSION && i == 2;
            if (literal != null && pieces.containsKey(literal) && !rightOperand) {
                List<GreenNode> literals = literals(literal, pieces.get(literal));
                rebuilt = chain(literals.getFirst(), literals.subList(1, literals.size()), null);
            }
            changed |= rebuilt != child;
            children.set(i, rebuilt);
        }
        GreenNode.Leaf right = node.kind() == SyntaxKind.BINARY_EXPRESSION ? stringLiteral(children.get(2)) : null;
        if (right != null && joined.contains(right)) {
            // The run's head already holds this literal's text.
            return children.getFirst();
        }
        if (right != null && pieces.containsKey(right)) {
            // The parser leans a run of + to the left, so the pieces extend the run rather than nest.
            List<GreenNode> literals = literals(right, pieces.get(right));
            return chain(children.getFirst(), literals, children.get(1));
        }
        return changed ? GreenNode.branch(node.kind(), children) : node;
    }

    /** The pieces as literal expressions, the first keeping the leading trivia and the last the trailing. */
    private List<GreenNode> literals(GreenNode.Leaf leaf, List<String> lexemes) {
        Integer position = origin.get(leaf);
        split.putIfAbsent(position, runTokens.getOrDefault(position, List.of(leaf.lexeme())));
        SyntaxToken token = leaf.token();
        List<GreenNode> literals = new ArrayList<>();
        for (int i = 0; i < lexemes.size(); i++) {
            GreenNode.Leaf piece = GreenNode.leaf(new SyntaxToken(
                i == 0 ? token.leading() : List.of(),
                Token.synthetic(TokenKind.STRING_LITERAL, lexemes.get(i)),
                i == lexemes.size() - 1 ? token.trailing() : List.of()
            ));
            origin.put(piece, position);
            literals.add(GreenNode.branch(SyntaxKind.LITERAL, List.of(piece)));
        }
        return literals;
    }

}
