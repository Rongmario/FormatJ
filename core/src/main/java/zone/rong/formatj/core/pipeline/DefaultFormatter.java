package zone.rong.formatj.core.pipeline;

import java.util.ArrayList;
import java.util.List;

import zone.rong.formatj.api.Diagnostic;
import zone.rong.formatj.api.FormatRequest;
import zone.rong.formatj.api.FormatResult;
import zone.rong.formatj.api.Formatter;
import zone.rong.formatj.api.LanguageLevel;
import zone.rong.formatj.api.Style;
import zone.rong.formatj.api.rules.CommentReflow;
import zone.rong.formatj.api.rules.CommentRules;
import zone.rong.formatj.api.rules.FileRules;
import zone.rong.formatj.api.rules.IndentRules;
import zone.rong.formatj.api.rules.WrappingRules;
import zone.rong.formatj.core.comment.CommentFormatter;
import zone.rong.formatj.core.cst.GreenNode;
import zone.rong.formatj.core.cst.SyntaxNode;
import zone.rong.formatj.core.emit.DocEmitter;
import zone.rong.formatj.core.layout.ColumnAligner;
import zone.rong.formatj.core.layout.DocPrinter;
import zone.rong.formatj.core.lexer.JavaLexer;
import zone.rong.formatj.core.lexer.Token;
import zone.rong.formatj.core.parser.JavaParser;
import zone.rong.formatj.core.parser.ParseResult;
import zone.rong.formatj.core.rewrite.Rewrite;
import zone.rong.formatj.core.rewrite.RewriteResult;
import zone.rong.formatj.core.rewrite.RewriteStage;
import zone.rong.formatj.core.rewrite.StringSplit;
import zone.rong.formatj.core.rewrite.TokenEdit;

/**
 * The formatting pipeline: lex, parse, rewrite, emit, lay out, verify.
 *
 * <p>Verification is not optional decoration. Formatting must be a fixed point: formatting twice
 * changes nothing the second time, and when it does the original source is returned with a
 * diagnostic.
 *
 * <p>What the output is checked against depends on whether any rule that adds or removes code is
 * turned on. With none of them on, the program's tokens must come out exactly as they went in. With
 * one of them on, the rewrite stage declares every token it added or removed, and the output must be
 * the original with precisely those edits applied and nothing else; see {@link RewriteVerification}.
 * Either way the optional semicolon after a no-argument enum constant list is a style choice and is
 * allowed to appear or disappear.
 *
 * <p>Comments are checked separately, because they are not significant tokens and the check above
 * cannot see them: the words of every comment must come out in the same order, and a code sample
 * inside one character for character; see {@link ProsePreservation}.
 *
 * <p>When a rewrite fails verification the file is not abandoned. The pipeline runs again with
 * rewriting switched off and returns that result with a warning, so an unsound rule costs the file
 * its rewrites rather than all of its formatting.
 */
public final class DefaultFormatter implements Formatter {

    // A split piece only moves when the layout around it changes, which settles within a pass or two.
    private static final int MAX_SPLIT_PASSES = 8;

    private final Style style;
    private final LanguageLevel languageLevel;
    private final boolean previewFeatures;
    private final boolean verify;
    private final boolean rewritesEnabled;
    private final List<Rewrite> rewrites;

    public DefaultFormatter(Style style, LanguageLevel languageLevel, boolean previewFeatures, boolean verify) {
        this(style, languageLevel, previewFeatures, verify, true, RewriteStage.defaults());
    }

    public DefaultFormatter(
        Style style,
        LanguageLevel languageLevel,
        boolean previewFeatures,
        boolean verify,
        boolean rewritesEnabled
    ) {
        this(style, languageLevel, previewFeatures, verify, rewritesEnabled, RewriteStage.defaults());
    }

    /**
     * A formatter running a chosen set of rewrites.
     *
     * <p>Only verification's own tests need this: they have to feed the pipeline a rewrite that
     * misbehaves on purpose, which is the one thing no shipped rewrite will do.
     */
    DefaultFormatter(
        Style style,
        LanguageLevel languageLevel,
        boolean previewFeatures,
        boolean verify,
        List<Rewrite> rewrites
    ) {
        this(style, languageLevel, previewFeatures, verify, true, rewrites);
    }

    DefaultFormatter(
        Style style,
        LanguageLevel languageLevel,
        boolean previewFeatures,
        boolean verify,
        boolean rewritesEnabled,
        List<Rewrite> rewrites
    ) {
        this.style = style;
        this.languageLevel = languageLevel;
        this.previewFeatures = previewFeatures;
        this.verify = verify;
        this.rewritesEnabled = rewritesEnabled;
        this.rewrites = List.copyOf(rewrites);
    }

    private static String stripTrailingBlankLines(String text) {
        int end = text.length();
        while (end > 0 && Character.isWhitespace(text.charAt(end - 1))) {
            end--;
        }
        return text.substring(0, end);
    }

    /** The file's own first line ending. A file with no line ending yet falls back to LF. */
    private static String sourceSeparator(String source) {
        int newline = source.indexOf('\n');
        return newline > 0 && source.charAt(newline - 1) == '\r' ? "\r\n" : "\n";
    }

    private static boolean hasOverlongTrailingComment(String text, int maxWidth) {
        return text.lines()
            .anyMatch(line -> line.length() > maxWidth && line.contains("//") && !line.stripLeading().startsWith("//"));
    }

    @Override
    public Style style() {
        return style;
    }

    @Override
    public LanguageLevel languageLevel() {
        return languageLevel;
    }

    @Override
    public FormatResult format(FormatRequest request) {
        String source = request.source();
        List<Diagnostic> diagnostics = new ArrayList<>();
        boolean wholeFile = request.isWholeFile() ||
            (request.ranges().size() == 1 &&
                request.ranges().getFirst().startOffset() == 0 &&
                request.ranges().getFirst().endOffset() >= source.length());

        List<Token> tokens = JavaLexer.tokenize(source);
        if (!JavaLexer.toSource(tokens).equals(source)) {
            // A lexer that loses characters would make every later stage unsafe.
            return FormatResult.failed(
                source,
                List.of(Diagnostic.error("Lexer did not round-trip the source; file left unchanged"))
            );
        }
        ParseResult parsed = JavaParser.parse(tokens, languageLevel, previewFeatures);
        diagnostics.addAll(parsed.diagnostics());
        if (parsed.hasErrors()) {
            return FormatResult.failed(source, diagnostics);
        }
        boolean incomplete = !parsed.complete();
        if (incomplete) {
            diagnostics.add(Diagnostic.info(
                "Unparsed regions were left unchanged; the rest of the file was formatted"
            ));
        }

        // Rewrites need a complete tree. Layout still runs: UNPARSED nodes are reproduced verbatim,
        // so one broken statement does not cost the rest of the file its formatting.
        Attempt attempt = attempt(parsed, rewritesEnabled && !incomplete && wholeFile, source);
        String text;
        if (attempt.failed() && attempt.rewrote()) {
            Attempt withoutRewrites = attempt(parsed, false, source);
            if (withoutRewrites.failed()) {
                return FormatResult.failed(source, List.of(Diagnostic.error(withoutRewrites.problem())));
            }
            diagnostics.add(Diagnostic.warning(
                "Rules that add or remove code were skipped for this file: " + attempt.problem()
            ));
            text = withoutRewrites.text();
        } else if (attempt.failed()) {
            return FormatResult.failed(source, List.of(Diagnostic.error(attempt.problem())));
        } else {
            text = attempt.text();
            diagnostics.addAll(attempt.warnings());
        }

        if (!wholeFile) {
            // Diff hunks can cross syntax and comment boundaries, so the selected result needs the same
            // safety checks as a whole-file result.
            // A selection keeps the file's own line ending, so the result never mixes two.
            text = text.replaceAll("\\r?\\n", sourceSeparator(source));
            String spliced = LineDiffer.splice(source, text, request.ranges());
            if (verify && !spliced.equals(source)) {
                ParseResult splicedTree = JavaParser.parse(spliced, languageLevel, previewFeatures);
                if (splicedTree.hasErrors() || parsed.complete() && !splicedTree.complete()) {
                    return FormatResult.failed(
                        source,
                        List.of(Diagnostic.error("Formatting the selection would leave the file unparsable"))
                    );
                }
                String difference = TokenEquivalence.firstDifference(parsed.root().green(), splicedTree.root().green());
                if (difference != null) {
                    return FormatResult.failed(
                        source,
                        List.of(Diagnostic.error("Formatting the selection would change the program: " + difference))
                    );
                }
                String prose = ProsePreservation.firstDifference(
                    parsed.root().green(),
                    splicedTree.root().green(),
                    style
                );
                if (prose != null) {
                    return FormatResult.failed(
                        source,
                        List.of(Diagnostic.error("Formatting the selection would change what a comment says: " + prose))
                    );
                }
            }
            text = spliced;
        }

        return FormatResult.formatted(source, text).withDiagnostics(diagnostics);
    }

    /**
     * Lays out a parsed file and normalises how it ends.
     *
     * <p>Column alignment happens after the text has been printed, not while it is being printed:
     * where a run of lines should share a column is not known until every line in it has been laid
     * out. Because it only ever inserts padding into finished text, it cannot change which breaks were
     * taken, and formatting stays a fixed point — see {@link ColumnAligner}.
     *
     * @param allowed whether rules that add or remove code ran, and so could run again
     */
    String layout(SyntaxNode root, String source, boolean allowed) {
        String separator = lineSeparator(source);
        String text = print(root, separator);
        int maxWidth = style.get(WrappingRules.MAX_LINE_LENGTH);
        CommentFormatter comments = new CommentFormatter(style);
        // ponytail: a file holding the off marker keeps its long trailing comments, and tab indentation
        // is measured in characters. Track the off regions and visual columns if either matters.
        String off = style.get(CommentRules.OFF_MARKER);
        boolean suspended = style.get(CommentRules.HONOUR_FORMATTER_OFF) && !off.isBlank() && text.contains(off);
        boolean hoists = style.get(CommentRules.REFLOW) == CommentReflow.REFLOW_TO_LINE_LENGTH && !suspended;
        while (hoists && hasOverlongTrailingComment(text, maxWidth)) {
            GreenNode printed = JavaParser.parse(text, languageLevel, previewFeatures).root().green();
            List<Token> moved = new ArrayList<>();
            GreenNode hoisted = TrailingCommentHoist.apply(
                printed,
                maxWidth,
                comment -> comments.reflows(comment) && moved.add(comment)
            );
            if (allowed && unsettles(hoisted)) {
                // A comment on a token keeps a rewrite from deleting that token. Moving such a comment
                // would let the rewrite run on the next pass, so it stays where it is.
                moved.removeIf(comment -> unsettles(TrailingCommentHoist.apply(
                    printed,
                    maxWidth,
                    other -> other == comment
                )));
                hoisted = TrailingCommentHoist.apply(printed, maxWidth, moved::contains);
                if (unsettles(hoisted)) {
                    break;
                }
            }
            if (hoisted == printed) {
                break;
            }
            text = print(SyntaxNode.root(hoisted), separator);
        }
        String trimmed = stripTrailingBlankLines(text);
        return style.get(FileRules.FINAL_NEWLINE) ? trimmed + separator : trimmed;
    }

    /**
     * One run of rewrite, emit, lay out and verify.
     *
     * @param allowed whether rules that add or remove code may run
     */
    private Attempt attempt(ParseResult parsed, boolean allowed, String source) {
        GreenNode original = parsed.root().green();
        RewriteResult rewritten = allowed ? rewrite(original) : new RewriteResult(original, List.of());

        // Not "did it declare an edit" but "did it touch anything": a rewrite that changed the tree
        // and declared nothing is the worst case, and the one most in need of the fallback.
        boolean rewrote = !rewritten.unchanged() || rewritten.root() != original;

        if (verify && rewrote) {
            String problem = RewriteVerification.verifyRewrite(original, rewritten.root());
            if (problem != null) {
                return Attempt.failure(problem, true);
            }
            // A rule that keeps changing its mind would cost every file it touches the fixed point.
            if (!rewrite(rewritten.root()).unchanged()) {
                return Attempt.failure("rewriting did not settle after one pass", true);
            }
        }

        Laid laid = allowed
            ? layoutSplitting(original, rewritten.root(), source)
            : new Laid(layout(SyntaxNode.root(rewritten.root()), source, false), List.of());
        String formatted = laid.text();
        List<TokenEdit> edits = rewritten.edits();
        if (!laid.edits().isEmpty()) {
            edits = new ArrayList<>(edits);
            edits.addAll(laid.edits());
            rewrote = true;
        }
        if (!verify) {
            return Attempt.success(formatted, rewrote, rewritten.warnings());
        }

        ParseResult formattedTree = JavaParser.parse(formatted, languageLevel, previewFeatures);
        if (formattedTree.hasErrors()) {
            return Attempt.failure("Formatting produced source that no longer parses", rewrote);
        }
        // An UNPARSED region in the input is still UNPARSED after layout. That is not a new
        // parse failure; refusing it would throw away formatting of the neighbouring types.
        if (!formattedTree.complete() && parsed.complete()) {
            return Attempt.failure("Formatting produced source that no longer parses", rewrote);
        }

        String problem = rewrote
            ? RewriteVerification.verifyOutput(original, formattedTree.root().green(), edits, style)
            : TokenEquivalence.firstDifference(original, formattedTree.root().green());
        if (problem != null) {
            return Attempt.failure("Formatting would change the program: " + problem, rewrote);
        }

        // Comments are not significant tokens, so nothing above has looked at a word of them. This
        // is anchored at the rewritten tree rather than the original because rewriting is allowed to
        // move a comment and has already been held to keeping every one of them; what is left to
        // check is that laying the file out did not reword one.
        String prose = ProsePreservation.firstDifference(rewritten.root(), formattedTree.root().green(), style);
        if (prose != null) {
            return Attempt.failure("Formatting would change what a comment says: " + prose, rewrote);
        }

        String twice = allowed
            ? layoutSplitting(formattedTree.root().green(), rewrite(formattedTree.root().green()).root(), source).text()
            : layout(formattedTree.root(), source, false);
        if (!twice.equals(formatted)) {
            return Attempt.failure("Formatting is not stable; file left unchanged", rewrote);
        }

        return Attempt.success(formatted, rewrote, rewritten.warnings());
    }

    /**
     * Lays out a rewritten tree, then splits the string literals that came out too long and lays it
     * out again, until a pass splits nothing.
     *
     * @param original the tree the split edits are stated against
     */
    private Laid layoutSplitting(GreenNode original, GreenNode tree, String source) {
        String text = layout(SyntaxNode.root(tree), source, true);
        if (!style.get(WrappingRules.SPLIT_LONG_STRINGS)) {
            return new Laid(text, List.of());
        }
        StringSplit split = new StringSplit(
            original,
            style.get(WrappingRules.MAX_LINE_LENGTH),
            style.get(FileRules.TAB_WIDTH)
        );
        GreenNode current = tree;
        for (int pass = 0; pass < MAX_SPLIT_PASSES; pass++) {
            GreenNode next = split.apply(tree, current, text);
            if (next == current) {
                break;
            }
            current = next;
            text = layout(SyntaxNode.root(current), source, true);
        }
        return new Laid(text, split.edits(current));
    }

    private boolean unsettles(GreenNode tree) {
        RewriteResult rewritten = rewrite(tree);
        return !rewritten.unchanged() || rewritten.root() != tree;
    }

    private RewriteResult rewrite(GreenNode tree) {
        return RewriteStage.apply(tree, style, rewrites, languageLevel, previewFeatures);
    }

    private String print(SyntaxNode root, String separator) {
        DocPrinter.Printed printed = printer(separator).printMarked(new DocEmitter(style).emit(root));
        return new ColumnAligner(style.get(FileRules.TAB_WIDTH), style.get(CommentRules.TRAILING_COMMENT_COLUMN)).align(
            printed
        );
    }

    private DocPrinter printer(String separator) {
        return new DocPrinter(
            style.get(WrappingRules.MAX_LINE_LENGTH),
            style.get(IndentRules.USE_TABS),
            style.get(FileRules.TAB_WIDTH),
            separator,
            style.get(FileRules.TRIM_TRAILING_WHITESPACE),
            style.get(IndentRules.BLANK_LINES),
            style.get(IndentRules.FROM_LINE_START)
        );
    }

    private String lineSeparator(String source) {
        return switch (style.get(FileRules.LINE_ENDING)) {
            case CRLF -> "\r\n";
            case SYSTEM -> System.lineSeparator();
            case LF -> "\n";
            case PRESERVE -> sourceSeparator(source);
        };
    }

    private record Laid(String text, List<TokenEdit> edits) { }

    /**
     * The outcome of one run.
     *
     * @param rewrote whether the run actually changed the program, and so whether dropping the
     *     rewrites is a fallback worth trying
     * @param warnings what the rewrites reported, which only a successful run passes on
     */
    private record Attempt(String text, String problem, boolean rewrote, List<Diagnostic> warnings) {

        static Attempt success(String text, boolean rewrote, List<Diagnostic> warnings) {
            return new Attempt(text, null, rewrote, warnings);
        }

        static Attempt failure(String problem, boolean rewrote) {
            return new Attempt(null, problem, rewrote, List.of());
        }

        boolean failed() {
            return problem != null;
        }

    }

}
