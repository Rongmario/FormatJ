package zone.rong.formatj.core.emit;

import java.util.ArrayList;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Set;

import zone.rong.formatj.api.Option;
import zone.rong.formatj.api.Style;
import zone.rong.formatj.api.rules.AlignmentPolicy;
import zone.rong.formatj.api.rules.AlignmentRules;
import zone.rong.formatj.api.rules.AnnotationPlacement;
import zone.rong.formatj.api.rules.AnnotationRules;
import zone.rong.formatj.api.rules.BlankLineRules;
import zone.rong.formatj.api.rules.BracePlacement;
import zone.rong.formatj.api.rules.CommentRules;
import zone.rong.formatj.api.rules.FileRules;
import zone.rong.formatj.api.rules.IndentRules;
import zone.rong.formatj.api.rules.PreservationRules;
import zone.rong.formatj.api.rules.SpacingRules;
import zone.rong.formatj.api.rules.TextBlockIndentPolicy;
import zone.rong.formatj.api.rules.TextBlockRules;
import zone.rong.formatj.api.rules.WrappingRules;
import zone.rong.formatj.core.comment.CommentFormatter;
import zone.rong.formatj.core.comment.FoldMarkers;
import zone.rong.formatj.core.cst.GreenNode;
import zone.rong.formatj.core.cst.ProgramTokens;
import zone.rong.formatj.core.cst.SyntaxKind;
import zone.rong.formatj.core.cst.SyntaxToken;
import zone.rong.formatj.core.ir.AlignmentSite;
import zone.rong.formatj.core.ir.Doc;
import zone.rong.formatj.core.lexer.Token;
import zone.rong.formatj.core.lexer.TokenKind;
import zone.rong.formatj.core.text.TextBlocks;

/**
 * Shared machinery for the emitter: token and comment rendering, blank line policy, and the small
 * queries over the tree that every layout rule needs.
 */
abstract class EmitSupport {

    /**
     * Tokens a comment is spaced from the code before it only by the space the author wrote there: a
     * comma, a closing bracket or a semicolon is set down against the code in front of it, so there
     * is no rule-supplied space for the comment to sit behind.
     */
    private static final Set<String> CLOSERS = Set.of(",", ")", "]", ">", ";");

    protected final Style style;
    private final CommentFormatter comments;
    /** Closing parentheses whose next token is an opening brace, by identity. */
    private final Set<GreenNode> beforeBrace = Collections.newSetFromMap(new IdentityHashMap<>());

    EmitSupport(Style style) {
        this.style = style;
        this.comments = new CommentFormatter(style);
    }

    // --------------------------------------------------------- tree queries

    protected static boolean isLeaf(GreenNode node) {
        return node instanceof GreenNode.Leaf;
    }

    /** Whether the node is a single token with the given text. */
    protected static boolean is(GreenNode node, String lexeme) {
        return node instanceof GreenNode.Leaf leaf && leaf.decodedLexeme().equals(lexeme);
    }

    protected static boolean isAny(GreenNode node, String... lexemes) {
        for (String lexeme : lexemes) {
            if (is(node, lexeme)) {
                return true;
            }
        }
        return false;
    }

    protected static boolean isKind(GreenNode node, SyntaxKind kind) {
        return node.kind() == kind;
    }

    /** The token text of a leaf, or an empty string for a branch. */
    protected static String lexeme(GreenNode node) {
        return node instanceof GreenNode.Leaf leaf ? leaf.decodedLexeme() : "";
    }

    /** The first token of a node, which carries its leading trivia. */
    protected static SyntaxToken firstToken(GreenNode node) {
        GreenNode current = node;
        while (current instanceof GreenNode.Branch branch) {
            if (branch.children().isEmpty()) {
                return null;
            }
            current = branch.children().getFirst();
        }
        return ((GreenNode.Leaf) current).token();
    }

    /** Children with the given kind, in order. */
    protected static List<GreenNode> childrenOfKind(GreenNode node, SyntaxKind kind) {
        List<GreenNode> matches = new ArrayList<>();
        for (GreenNode child : node.children()) {
            if (child.kind() == kind) {
                matches.add(child);
            }
        }
        return matches;
    }

    /** The number of statements a block holds, ignoring its braces. */
    protected static int statementCount(GreenNode block) {
        int count = 0;
        for (GreenNode child : block.children()) {
            if (!isLeaf(child)) {
                count++;
            }
        }
        return count;
    }

    /** One line break, plus {@code blankLines} empty lines. */
    protected static Doc lineBreaks(int blankLines) {
        List<Doc> parts = new ArrayList<>(blankLines + 1);
        for (int i = 0; i <= blankLines; i++) {
            parts.add(Doc.hardLine());
        }
        return Doc.concat(parts);
    }

    protected static boolean hasLeadingComments(GreenNode node) {
        SyntaxToken token = firstToken(node);
        return token != null && !token.leadingComments().isEmpty();
    }

    /** Whether the last token of a node trails a comment of its own. */
    protected static boolean hasTrailingComments(GreenNode node) {
        GreenNode last = node;
        while (!last.children().isEmpty()) {
            last = last.children().getLast();
        }
        return last instanceof GreenNode.Leaf leaf && !leaf.token().trailingComments().isEmpty();
    }

    /** Whether a comment sits between two adjacent nodes, on whichever of them carries it. */
    protected static boolean commentBetween(GreenNode before, GreenNode after) {
        return hasTrailingComments(before) || hasLeadingComments(after);
    }

    /**
     * Whether the only annotation among these siblings is a marker.
     *
     * <p>Modifier lists are looked through, since that is where a declaration's annotations usually
     * sit; a second annotation anywhere means the set is no longer a lone marker.
     */
    protected static boolean isLoneMarkerAnnotation(List<GreenNode> siblings) {
        GreenNode only = null;
        int count = 0;
        for (GreenNode sibling : siblings) {
            if (sibling.kind() == SyntaxKind.ANNOTATION) {
                count++;
                only = sibling;
            } else if (sibling.kind() == SyntaxKind.MODIFIERS) {
                for (GreenNode modifier : sibling.children()) {
                    if (modifier.kind() == SyntaxKind.ANNOTATION) {
                        count++;
                        only = modifier;
                    }
                }
            }
        }
        if (count != 1) {
            return false;
        }
        for (GreenNode part : only.children()) {
            if (part.kind() == SyntaxKind.ANNOTATION_ARGUMENTS) {
                return false;
            }
        }
        return true;
    }

    /**
     * Whether the annotation at {@code index} follows a keyword modifier among its siblings.
     *
     * <p>An annotation written after {@code public}, {@code static} or {@code final} annotates the type
     * that follows, as a jspecify {@code @Nullable} does, so it stays beside it like a modifier.
     */
    protected static boolean followsKeywordModifier(List<GreenNode> siblings, int index) {
        for (int i = 0; i < index; i++) {
            if (siblings.get(i).kind() != SyntaxKind.ANNOTATION) {
                return true;
            }
        }
        return false;
    }

    /**
     * Whether a node is, or ends with, an annotation on the declaration.
     *
     * <p>The last annotation of a modifier list is followed by the declaration itself, so the decision
     * about the line break belongs to whoever emits the declaration, not to the modifier list. One
     * written after a keyword modifier belongs to the type and is followed by a space.
     */
    protected static boolean endsWithAnnotation(GreenNode node) {
        if (node.kind() == SyntaxKind.ANNOTATION) {
            return true;
        }
        List<GreenNode> modifiers = node.children();
        return node.kind() == SyntaxKind.MODIFIERS &&
            !modifiers.isEmpty() &&
            modifiers.getLast().kind() == SyntaxKind.ANNOTATION &&
            !followsKeywordModifier(modifiers, modifiers.size() - 1);
    }

    protected static boolean startsNewLine(GreenNode node) {
        SyntaxToken token = firstToken(node);
        return token != null && token.startsNewLine();
    }

    protected static Doc space() {
        return Doc.text(" ");
    }

    protected static Doc spaceIf(boolean condition) {
        return condition ? space() : Doc.EMPTY;
    }

    protected static boolean startsWithFoldEnd(GreenNode node) {
        SyntaxToken token = firstToken(node);
        return token != null &&
            !token.leadingComments().isEmpty() &&
            FoldMarkers.isEnd(token.leadingComments().getFirst());
    }

    /** Copies the path to the first token and removes that token's leading trivia. */
    private static GreenNode withoutLeadingTrivia(GreenNode node) {
        if (node instanceof GreenNode.Leaf leaf) {
            SyntaxToken token = leaf.token();
            return GreenNode.leaf(new SyntaxToken(List.of(), token.token(), token.trailing()));
        }
        List<GreenNode> children = node.children();
        if (children.isEmpty()) {
            return node;
        }
        List<GreenNode> copy = new ArrayList<>(children);
        copy.set(0, withoutLeadingTrivia(copy.getFirst()));
        return GreenNode.branch(node.kind(), copy);
    }

    /** The index of the next comment in a trivia list, or -1 when there is none. */
    private static int nextComment(List<Token> leading, int index) {
        for (int i = index + 1; i < leading.size(); i++) {
            if (leading.get(i).kind().isComment()) {
                return i;
            }
        }
        return -1;
    }

    /** Line breaks between the trivia at {@code index} and the next comment or the token itself. */
    private static int newlinesAfter(List<Token> leading, int index) {
        int newlines = 0;
        for (int i = index + 1; i < leading.size(); i++) {
            Token trivia = leading.get(i);
            if (trivia.kind().isComment()) {
                break;
            }
            newlines += trivia.lineTerminatorCount();
        }
        return newlines;
    }

    /**
     * The author's indent in front of the comment at {@code commentIndex}: the whitespace after the
     * last line break that precedes it.
     */
    private static String rawIndent(List<Token> leading, int commentIndex) {
        StringBuilder text = new StringBuilder();
        for (int i = commentIndex - 1; i >= 0; i--) {
            Token trivia = leading.get(i);
            if (trivia.kind().isComment()) {
                break;
            }
            text.insert(0, trivia.decodedText());
        }
        String whitespace = text.toString();
        int lastBreak = -1;
        for (int i = 0; i < whitespace.length(); i++) {
            char current = whitespace.charAt(i);
            if (current == '\n' || current == '\r') {
                lastBreak = i;
            }
        }
        return lastBreak < 0 ? whitespace : whitespace.substring(lastBreak + 1);
    }

    /** Records which closing parentheses in {@code root} a brace follows. */
    protected void findClosersBeforeBraces(GreenNode root) {
        List<GreenNode.Leaf> leaves = ProgramTokens.leaves(root);
        for (int i = 1; i < leaves.size(); i++) {
            if (is(leaves.get(i), "{") && is(leaves.get(i - 1), ")")) {
                beforeBrace.add(leaves.get(i - 1));
            }
        }
    }

    /** Whether the closing parenthesis of a wrapped list takes a line of its own. */
    protected boolean closesOnOwnLine(GreenNode close) {
        return switch (rule(WrappingRules.CLOSING_DELIMITER)) {
            case ATTACHED -> false;
            case OWN_LINE -> true;
            case OWN_LINE_UNLESS_BRACE -> !beforeBrace.contains(close);
        };
    }

    protected abstract Doc emit(GreenNode node);

    // ------------------------------------------------------------- options

    protected <T> T rule(Option<T> option) {
        return style.get(option);
    }

    protected int indentSize() {
        return rule(IndentRules.SIZE);
    }

    protected int continuation() {
        return rule(IndentRules.CONTINUATION);
    }

    // ------------------------------------------------------------ alignment

    /**
     * A zero-width mark for an alignment rule, or nothing at all when the rule is off.
     *
     * <p>The mark carries no width and no break, so a document with marks in it prints to exactly the
     * text it would have printed without them. What the rule turns on is only whether the printed text
     * is offered to {@link zone.rong.formatj.core.layout.ColumnAligner} to pad afterwards.
     *
     * <p>{@link AlignmentPolicy#ALIGN_ON_COLUMN} and {@link AlignmentPolicy#ALIGN_WHEN_MULTILINE} both
     * mean the same thing here, for the reason given on the enum: alignment is padding in front of
     * something, and padding only exists once a line has been broken.
     */
    protected Doc alignmentMark(AlignmentSite site) {
        Option<AlignmentPolicy> option = switch (site) {
            case FIELD_NAME -> AlignmentRules.CONSECUTIVE_FIELDS;
            case VARIABLE_NAME -> AlignmentRules.CONSECUTIVE_VARIABLES;
            case ASSIGNMENT -> AlignmentRules.CONSECUTIVE_ASSIGNMENTS;
            case ANNOTATION_VALUE -> AlignmentRules.ANNOTATION_VALUES;
            case SWITCH_ARROW -> AlignmentRules.SWITCH_ARROWS;
            case TRAILING_COMMENT -> AlignmentRules.TRAILING_COMMENTS;
            case TRAILING_COMMENT_COLUMN -> null;
        };
        if (option == null) {
            return Doc.EMPTY;
        }
        return rule(option) == AlignmentPolicy.NONE ? Doc.EMPTY : Doc.mark(site);
    }

    /** Whether an alignment rule asks for a construct's own continuation lines to hang at its column. */
    protected boolean alignsOnColumn(Option<AlignmentPolicy> option) {
        return rule(option) != AlignmentPolicy.NONE;
    }

    // ------------------------------------------------------- author's lines

    /**
     * Whether a construct the author wrote on one line may stay on one line.
     *
     * <p>This is the seam every rule in the keep-on-one-line group goes through: the rule says
     * whether the style tolerates the shape at all, {@link AuthorLines} says whether the author
     * actually chose it, and the layout engine still decides whether it fits. Answering "yes" only
     * makes the single line <em>possible</em>; it never widens a line past the margin.
     */
    protected boolean keepsOnOneLine(GreenNode node, Option<Boolean> option) {
        return rule(option) && AuthorLines.onOneLine(node);
    }

    /**
     * Whether lines the author kept apart inside this node may be joined.
     *
     * <p>The dual reading of the same question, and what {@code preservation.never-join-lines} turns
     * on. It is consulted wherever the layout engine has an optional break to take, which is every
     * wrapping decision; where the emitter writes a fixed space there is no break to keep and the
     * author's own one is gone whatever this says.
     */
    protected boolean mayJoin(GreenNode node) {
        return !rule(PreservationRules.NEVER_JOIN_LINES) || AuthorLines.onOneLine(node);
    }

    /** A group that starts out broken when the author's own line breaks have to survive. */
    protected Doc authorGroup(GreenNode node, Doc content) {
        return authorGroup(node, content, Doc.GroupKind.IF_NEEDED);
    }

    /** An author-aware group using the requested fit rule when joining is allowed. */
    protected Doc authorGroup(GreenNode node, Doc content, Doc.GroupKind kind) {
        return mayJoin(node) ? Doc.group(content, kind) : Doc.breakingGroup(content);
    }

    /** What separates a construct's header from its opening brace. */
    protected Doc braceLead(BracePlacement placement) {
        return switch (placement) {
            case END_OF_LINE -> space();
            case NEXT_LINE -> Doc.hardLine();
            case NEXT_LINE_INDENTED -> Doc.indent(indentSize(), Doc.hardLine());
        };
    }

    /** What separates a statement from its terminating semicolon. */
    protected Doc semicolonLead() {
        return spaceIf(rule(SpacingRules.BEFORE_SEMICOLON));
    }

    // --------------------------------------------------------- blank lines

    /** Blank lines to leave before {@code node}, honouring the author within the configured cap. */
    protected int blankLinesBefore(GreenNode node, int minimum) {
        SyntaxToken token = firstToken(node);
        int author = token == null ? 0 : token.blankLinesBefore();
        return Math.max(minimum, Math.min(author, rule(BlankLineRules.MAX_CONSECUTIVE)));
    }

    /** A separator before {@code node} of at least {@code minimum} blank lines. */
    protected Doc separatorBefore(GreenNode node, int minimum) {
        return lineBreaks(blankLinesBefore(node, minimum));
    }

    // ------------------------------------------------------------- tokens

    /** Renders one token with the comments attached to it. */
    protected Doc leaf(GreenNode.Leaf node) {
        return leaf(node, true);
    }

    /** Renders one token, optionally without the comments that lead it. */
    protected Doc leaf(GreenNode.Leaf node, boolean includeLeadingComments) {
        SyntaxToken token = node.token();
        List<Doc> parts = new ArrayList<>();
        if (includeLeadingComments) {
            parts.add(leadingTrivia(token));
        }
        if (token.token().kind() != TokenKind.END_OF_FILE) {
            parts.add(tokenText(token.token()));
        }
        boolean first = true;
        for (Token comment : token.trailingComments()) {
            // Only the first comment of a line has a column of its own to share with its neighbours,
            // or to pad out to comments.trailing-comment-column. Marks sit at the start of the comment
            // so that column is the column the comment actually starts at.
            Doc columnMark = first && rule(CommentRules.TRAILING_COMMENT_COLUMN) > 0
                ? Doc.mark(AlignmentSite.TRAILING_COMMENT_COLUMN)
                : Doc.EMPTY;
            Doc alignMark = first ? alignmentMark(AlignmentSite.TRAILING_COMMENT) : Doc.EMPTY;
            first = false;
            // A trailing comment ends its line, which the printer reads from the break it forces. A
            // block comment the author followed with code on the same line leads that code instead.
            Doc end = Doc.breakParent();
            parts.add(Doc.lineSuffix(Doc.concat(
                trailingSpacing(),
                columnMark,
                alignMark,
                comments.trailing(comment),
                end
            )));
        }
        return Doc.concat(parts);
    }

    /**
     * The comments leading a node, separated as the author had them but with no break after the last.
     *
     * <p>Used where the comments belong inside a construct but the token they are attached to sits
     * outside it, such as a comment on the last line of an otherwise empty block.
     */
    protected Doc commentsBefore(GreenNode node) {
        SyntaxToken token = firstToken(node);
        if (token == null) {
            return Doc.EMPTY;
        }
        List<Token> leading = token.leading();
        List<Doc> parts = new ArrayList<>();
        boolean first = true;
        for (int i = 0; i < leading.size(); i++) {
            if (!leading.get(i).kind().isComment()) {
                continue;
            }
            if (!first) {
                parts.add(Doc.hardLine());
            }
            first = false;
            parts.add(placedOwnLine(List.of(leading.get(i)), leading, i));
        }
        return Doc.concat(parts);
    }

    /**
     * The trivia leading a node, lifted out of the document that node will produce.
     *
     * <p>A comment ends its line, and a break inside a group is a break that group can never print
     * flat. Left where it is attached — on the first token, which is the innermost thing the
     * construct emits — that break reaches every group around it, and a chain or an argument list is
     * chopped down for no reason other than a comment sitting above the statement. Emitting the
     * trivia here, in front of the construct, puts the break where it belongs: between the comment
     * and the code, in the body that separates its statements with breaks anyway.
     *
     * <p>The returned node is an immutable copy whose first token no longer carries that trivia, so
     * emission order cannot consume hidden state or make a discarded document affect a later one.
     */
    protected HoistedLeading hoistLeadingTrivia(GreenNode node) {
        return hoistLeadingTrivia(node, true);
    }

    /**
     * @param ownLine whether the comments may start a line of their own; {@code false} where the
     *     token in front of them may not end a line, which is only an opening angle bracket
     */
    protected HoistedLeading hoistLeadingTrivia(GreenNode node, boolean ownLine) {
        return hoistLeadingTrivia(node, ownLine, 0);
    }

    /** @param afterFold minimum blank lines below the comments that close a fold above the node */
    protected HoistedLeading hoistLeadingTrivia(GreenNode node, boolean ownLine, int afterFold) {
        SyntaxToken token = firstToken(node);
        if (token == null || token.leadingComments().isEmpty()) {
            return new HoistedLeading(Doc.EMPTY, node);
        }
        return new HoistedLeading(leadingTrivia(token, ownLine, afterFold), withoutLeadingTrivia(node));
    }

    /** A comment, re-indented but never re-worded. */
    protected Doc commentDoc(Token comment) {
        return comments.verbatim(comment);
    }

    /** Token text; multi-line tokens such as text blocks are emitted exactly as written. */
    protected Doc tokenText(Token token) {
        String text = token.text();
        if (token.kind() == TokenKind.TEXT_BLOCK &&
            !token.hasUnicodeEscape() &&
            rule(TextBlockRules.INDENT_POLICY) != TextBlockIndentPolicy.PRESERVE &&
            TextBlocks.isTextBlock(text)) {
            return textBlock(text);
        }
        if (!token.hasLineTerminator()) {
            return Doc.text(text);
        }
        // A text block carries its own line structure, so it must break every group around it.
        return Doc.concat(Doc.breakParent(), Doc.text(text));
    }

    // ------------------------------------------------------- formatter off

    /**
     * Where a node's leading comments turn formatting off.
     *
     * <p>The escape hatch is deliberately coarse: formatting stops at a whole member or statement and
     * resumes at another one. A marker in the middle of an expression would leave the region with no
     * well-defined boundaries in the tree, and reproducing half a construct verbatim is how a
     * formatter starts emitting code that no longer parses.
     *
     * @return the index in the node's leading trivia of the off marker, or {@code -1}
     */
    protected int formatterOffIndex(GreenNode node) {
        return markerIndex(node, rule(CommentRules.OFF_MARKER));
    }

    /** Whether a node's leading comments turn formatting back on. */
    protected boolean turnsFormattingOn(GreenNode node) {
        return markerIndex(node, rule(CommentRules.ON_MARKER)) >= 0;
    }

    /**
     * A run of nodes reproduced exactly, from the off marker to the end of the last one.
     *
     * <p>Comments that came before the marker are still the formatter's to place, so they are emitted
     * normally and only what follows the marker is copied through.
     *
     * @param run the nodes the region covers, the first of which carries the marker
     * @param offIndex index of the marker in the first node's leading trivia
     */
    protected Doc formatterOffRegion(List<GreenNode> run, int offIndex) {
        GreenNode first = run.getFirst();
        SyntaxToken token = firstToken(first);
        int prefix = 0;
        for (int i = 0; i < offIndex; i++) {
            prefix += token.leading().get(i).length();
        }
        StringBuilder out = new StringBuilder();
        out.append(first.text(), prefix, first.text().length());
        for (int i = 1; i < run.size(); i++) {
            out.append(run.get(i).text());
        }
        List<Doc> parts = new ArrayList<>();
        for (int i = 0; i < offIndex; i++) {
            Token trivia = token.leading().get(i);
            if (trivia.kind().isComment()) {
                parts.add(placed(commentDoc(trivia), trivia, token.leading(), i));
                parts.add(Doc.hardLine());
            }
        }
        // Text with its own line structure has to break every group around it, as a text block does.
        parts.add(Doc.breakParent());
        parts.add(Doc.text(stripTrailing(out.toString())));
        return Doc.concat(parts);
    }

    // ------------------------------------------------------------ verbatim

    /**
     * A region reproduced exactly, used for unparsed and formatter-off code.
     *
     * <p>Only its first line is placed. The lines after it keep the columns they were written at,
     * because indenting them again would move them further on every pass.
     */
    protected Doc verbatim(GreenNode node) {
        String text = node.text().strip();
        if (rule(FileRules.TRIM_TRAILING_WHITESPACE)) {
            text = text.replaceAll("[ \\t]+(?=[\\r\\n])", "");
        }
        // Text with its own line structure has to break every group around it, as a text block does.
        return text.contains("\n") || text.contains("\r")
            ? Doc.concat(Doc.breakParent(), Doc.text(text))
            : Doc.text(text);
    }

    /** What separates an annotation on a declaration from what follows it. */
    protected Doc annotationSeparator(GreenNode next, List<GreenNode> siblings) {
        return annotationSeparator(next, rule(AnnotationRules.DECLARATION_PLACEMENT), siblings);
    }

    /**
     * What separates an annotation from what follows it, per the given placement rule.
     *
     * <p>A same-line separator is a breakable group measured against everything that follows it on the
     * line. A declaration that fits keeps the annotation beside it; one that does not sends the
     * annotation to a line of its own. That fallback is what keeps the closing parenthesis of an
     * annotation whose arguments cannot fit from ending up stranded with code printed after it —
     * without a break the declaration could take, the annotation's own arguments are the only thing
     * that can wrap, and no setting asks for them broken apart.
     */
    protected Doc annotationSeparator(GreenNode next, AnnotationPlacement placement, List<GreenNode> siblings) {
        if (rule(AnnotationRules.SINGLE_MARKER_INLINE) && isLoneMarkerAnnotation(siblings)) {
            // One bare @Override reads as part of the signature, not as a line of its own.
            return space();
        }
        return switch (placement) {
            case NEW_LINE -> Doc.hardLine();
            case SAME_LINE -> sameLineWhenFits();
            case SAME_LINE_WHEN_SHORT -> sameLineWhenFits();
            case PRESERVE -> startsNewLine(next) ? Doc.hardLine() : space();
        };
    }

    protected Doc joinAll(List<GreenNode> nodes, Doc separator) {
        List<Doc> parts = new ArrayList<>(nodes.size());
        for (GreenNode node : nodes) {
            parts.add(emit(node));
        }
        return Doc.join(separator, parts);
    }

    private Doc trailingSpacing() {
        return Doc.text(" ".repeat(Math.max(1, rule(CommentRules.TRAILING_COMMENT_MIN_SPACES))));
    }

    /** Comments that come before a token, each followed by whatever separated it from what follows. */
    private Doc leadingTrivia(SyntaxToken token) {
        return leadingTrivia(token, true, 0);
    }

    /**
     * @param ownLine whether the first comment may start a line of its own. Where it may not — only
     *     in front of an opening angle bracket, which the layout keeps off the end of a line — it
     *     takes the space a trailing comment would, and the code it leads follows on that line.
     * @param afterFold minimum blank lines below the run of fold-closing comments the trivia starts with
     */
    private Doc leadingTrivia(SyntaxToken token, boolean ownLine, int afterFold) {
        List<Token> leading = token.leading();
        List<Doc> parts = new ArrayList<>();
        boolean first = true;
        for (int i = 0; i < leading.size(); i++) {
            Token trivia = leading.get(i);
            if (!trivia.kind().isComment()) {
                continue;
            }
            // A paragraph of // lines is one unit: refilling them one at a time could only ever make
            // each line shorter, never move a word from the end of one onto the next.
            int last = i;
            List<Token> run = new ArrayList<>();
            run.add(trivia);
            while (newlinesAfter(leading, last) == 1) {
                int next = nextComment(leading, last);
                if (next < 0 || !comments.joinsLineComments(trivia, leading.get(next))) {
                    break;
                }
                run.add(leading.get(next));
                last = next;
            }
            int newlines = newlinesAfter(leading, last);
            if (newlines == 0 && leading.get(last).kind() != TokenKind.LINE_COMMENT) {
                // A block comment the author kept inline stays inline, spaced from the code as it was.
                // Only a closing token has no space of its own in front for the comment to use.
                boolean spacedBefore = i > 0 && !leading.get(i - 1).hasLineTerminator();
                parts.add(spaceIf(spacedBefore && CLOSERS.contains(token.token().text())));
                parts.add(comments.ownLine(run));
                parts.add(spaceIf(last + 1 < leading.size()));
            } else {
                if (first && !ownLine) {
                    parts.add(trailingSpacing());
                } else if (i > 0 && leading.get(i - 1).hasLineTerminator()) {
                    // A comment the author put on a line of its own starts one, even where the layout
                    // has no break of its own in front of the code it leads.
                    parts.add(Doc.freshLine());
                }
                parts.add(placedOwnLine(run, leading, i));
                int blankLines = Math.min(Math.max(0, newlines - 1), rule(BlankLineRules.MAX_CONSECUTIVE));
                int next = nextComment(leading, last);
                if (afterFold > 0 && (next < 0 || !FoldMarkers.isEnd(leading.get(next)))) {
                    blankLines = Math.max(afterFold, blankLines);
                    afterFold = 0;
                }
                parts.add(lineBreaks(blankLines));
            }
            first = false;
            i = last;
        }
        return Doc.concat(parts);
    }

    /**
     * An own-line comment run, honouring {@code comments.keep-first-column-comments} and
     * {@code comments.indent-with-code}.
     *
     * <p>Default is to take the indent of the code that follows, which is what the printer already
     * does. The two rules only wrap the document when they need a different column: first-column
     * comments pinned to the left margin, or comments that keep the indent the author wrote.
     */
    private Doc placedOwnLine(List<Token> run, List<Token> leading, int firstIndex) {
        return placed(comments.ownLine(run), run.getFirst(), leading, firstIndex);
    }

    private Doc placed(Doc body, Token comment, List<Token> leading, int index) {
        if (comment.isSynthetic()) {
            return body;
        }
        if (rule(CommentRules.KEEP_FIRST_COLUMN_COMMENTS) && comment.column() == 1) {
            return Doc.lineIndent(0, body);
        }
        if (!rule(CommentRules.INDENT_WITH_CODE)) {
            return Doc.lineIndent(visualIndent(rawIndent(leading, index)), body);
        }
        return body;
    }

    private int visualIndent(String indent) {
        int columns = 0;
        int tabWidth = rule(FileRules.TAB_WIDTH);
        for (int i = 0; i < indent.length(); i++) {
            columns = indent.charAt(i) == '\t' ? (columns / tabWidth + 1) * tabWidth : columns + 1;
        }
        return columns;
    }

    /**
     * A text block re-indented by the layout engine.
     *
     * <p>Safe to do here, and only here, because the amount of indentation a text block carries is
     * incidental: the language strips whatever every line of it shares. Shifting all of them by the
     * same amount therefore denotes the same string, which is why re-indenting is layout and the
     * other two {@code text-blocks.*} rules — which do change the string — are rewrites.
     *
     * <p>The two policies differ only in what "the same amount" is measured from.
     * {@code reindent-to-block} lets the ordinary indentation of the enclosing block carry the block,
     * so it moves with the code it belongs to. {@code minimal} pins it to the column the opening
     * delimiter landed in, which is the least indentation the content can be given without the
     * incidental whitespace becoming somebody's problem.
     */
    private Doc textBlock(String text) {
        List<String> lines = TextBlocks.strippedLines(text);
        List<Doc> parts = new ArrayList<>();
        parts.add(Doc.breakParent());
        parts.add(Doc.text("\"\"\"" + TextBlocks.openingTail(text)));
        for (int i = 0; i < lines.size(); i++) {
            parts.add(Doc.hardLine());
            String line = lines.get(i);
            parts.add(Doc.text(i == lines.size() - 1 ? line + "\"\"\"" : line));
        }
        Doc block = Doc.concat(parts);
        return rule(TextBlockRules.INDENT_POLICY) == TextBlockIndentPolicy.MINIMAL ? Doc.align(block) : block;
    }

    /** Drops the trailing spaces of a comment or verbatim line, unless the file rule keeps them. */
    private String stripTrailing(String text) {
        if (!rule(FileRules.TRIM_TRAILING_WHITESPACE)) {
            return text;
        }
        int end = text.length();
        while (end > 0 && (text.charAt(end - 1) == ' ' || text.charAt(end - 1) == '\t')) {
            end--;
        }
        return text.substring(0, end);
    }

    private int markerIndex(GreenNode node, String marker) {
        if (!rule(CommentRules.HONOUR_FORMATTER_OFF) || marker.isBlank()) {
            return -1;
        }
        SyntaxToken token = firstToken(node);
        if (token == null) {
            return -1;
        }
        List<Token> leading = token.leading();
        for (int i = 0; i < leading.size(); i++) {
            Token trivia = leading.get(i);
            if (trivia.kind().isComment() && trivia.decodedText().contains(marker)) {
                return i;
            }
        }
        return -1;
    }

    /**
     * Same line while the annotated declaration fits the line, otherwise the annotation takes its own.
     * {@code same-line} and {@code same-line-when-short} therefore meet here: neither can hold a line
     * that will not fit, and a forced space cannot wrap. An annotation whose arguments broke onto lines
     * of their own leaves its closing parenthesis alone on a line, and the declaration starts the next.
     */
    private Doc sameLineWhenFits() {
        return Doc.group(Doc.line(), Doc.GroupKind.NOT_AFTER_CLOSERS);
    }

    /** A node paired with the leading trivia lifted out of its first token. */
    protected record HoistedLeading(Doc leading, GreenNode node) { }

}
