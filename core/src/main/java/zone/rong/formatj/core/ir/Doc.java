package zone.rong.formatj.core.ir;

import java.util.ArrayList;
import java.util.List;

/**
 * The intermediate representation the emitter produces and the layout engine prints.
 *
 * <p>This is the Wadler/Oppen pretty-printing algebra with the extensions Prettier popularised: a
 * document describes what to print and where breaking is <em>allowed</em>, and the layout engine
 * decides which of those breaks are actually taken so that lines fit. Keeping that decision in one
 * place is what makes output stable, and what makes a rule such as "break every link of the chain if
 * any link breaks" expressible instead of ad hoc.
 */
public sealed interface Doc {

    Doc EMPTY = new Text("", false);

    static Doc text(String value) {
        return value.isEmpty() ? EMPTY : new Text(value, false);
    }

    /** Literal text whose trailing whitespace must survive the printer's file-wide trimming. */
    static Doc textPreservingTrailingWhitespace(String value) {
        return value.isEmpty() ? EMPTY : new Text(value, true);
    }

    static Doc concat(Doc... parts) {
        return new Concat(List.of(parts));
    }

    static Doc concat(List<Doc> parts) {
        return new Concat(List.copyOf(parts));
    }

    static Doc line() {
        return new Break(BreakKind.LINE);
    }

    static Doc softLine() {
        return new Break(BreakKind.SOFT);
    }

    static Doc hardLine() {
        return new Concat(List.of(new Break(BreakKind.HARD), new BreakParent()));
    }

    /** A hard line break that is skipped when the line is still empty; see {@link BreakKind#FRESH}. */
    static Doc freshLine() {
        return new Concat(List.of(new Break(BreakKind.FRESH), new BreakParent()));
    }

    static Doc group(Doc content) {
        return group(content, GroupKind.IF_NEEDED);
    }

    static Doc group(Doc content, GroupKind kind) {
        return new Group(content, kind);
    }

    static Doc breakingGroup(Doc content) {
        return group(content, GroupKind.ALWAYS);
    }

    /** A group judged by its first line alone; see {@link GroupKind#FIRST_LINE}. */
    static Doc firstLineGroup(Doc content) {
        return group(content, GroupKind.FIRST_LINE);
    }

    /** A group whose optional breaks can never be taken; see {@link GroupKind#FORCED_FLAT}. */
    static Doc flatGroup(Doc content) {
        return group(content, GroupKind.FORCED_FLAT);
    }

    static Doc indent(int columns, Doc content) {
        return new Indent(columns, content);
    }

    /** Indentation applied only when the enclosing group breaks; see {@link IndentIfBreak}. */
    static Doc indentIfBreak(int columns, Doc content) {
        return new IndentIfBreak(columns, content);
    }

    /** {@code content} indented from the start of the line it opens on; see {@link Rebase}. */
    static Doc rebase(Doc content) {
        return new Rebase(content);
    }

    static Doc align(Doc content) {
        return new Align(content);
    }

    /** Indentation measured from the left margin rather than from the enclosing indent. */
    static Doc lineIndent(int columns, Doc content) {
        return new LineIndent(columns, content);
    }

    static Doc fill(List<Doc> parts) {
        return new Fill(List.copyOf(parts));
    }

    /** A break taken only when what follows cannot start on this line; see {@link Fluid}. */
    static Doc fluid(int columns, boolean spaced, Doc content) {
        return fluid(columns, spaced, content, Lead.NONE);
    }

    static Doc fluid(int columns, boolean spaced, Doc content, Lead lead) {
        return new Fluid(columns, new Break(spaced ? BreakKind.LINE : BreakKind.SOFT), content, lead);
    }

    static Doc ifBreak(Doc broken, Doc flat) {
        return new IfBreak(broken, flat);
    }

    static Doc lineSuffix(Doc content) {
        return new LineSuffix(content);
    }

    /** A zero-width mark at this point in the output, for the given alignment rule. */
    static Doc mark(AlignmentSite site) {
        return new Mark(site);
    }

    /** Forces every enclosing group to break, printing nothing itself. */
    static Doc breakParent() {
        return new BreakParent();
    }

    /** {@code separator} between each part, as one document. */
    static Doc join(Doc separator, List<Doc> parts) {
        if (parts.isEmpty()) {
            return EMPTY;
        }
        List<Doc> joined = new ArrayList<>(parts.size() * 2 - 1);
        for (int i = 0; i < parts.size(); i++) {
            if (i > 0) {
                joined.add(separator);
            }
            joined.add(parts.get(i));
        }
        return new Concat(List.copyOf(joined));
    }

    /** How a {@link Break} renders when its group fits on one line. */
    enum BreakKind {

        /** Renders as a single space when flat, a line break when broken. */
        LINE,
        /** Renders as nothing when flat, a line break when broken. */
        SOFT,
        /** Always a line break; forces every enclosing group to break. */
        HARD,
        /** As {@link #HARD}, except that it prints nothing on a line that holds only indentation. */
        FRESH

    }

    /** How a {@link Group} decides whether its optional breaks are taken. */
    enum GroupKind {

        /** Print flat when the whole group fits, otherwise break. */
        IF_NEEDED,
        /** Always take the group's breaks. */
        ALWAYS,
        /** Print flat when the text before the first forced break fits. */
        FIRST_LINE,
        /** Never take the group's breaks: optional breaks inside always print flat. */
        FORCED_FLAT,
        /** As {@link #IF_NEEDED}, but break when the line so far holds only closing brackets. */
        NOT_AFTER_CLOSERS

    }

    /**
     * Literal text; must not contain a line terminator.
     *
     * @param preserveTrailingWhitespace whether trailing whitespace in this text is content
     */
    record Text(String value, boolean preserveTrailingWhitespace) implements Doc {

        public Text(String value) {
            this(value, false);
        }

    }

    /** A sequence of documents. */
    record Concat(List<Doc> parts) implements Doc { }

    /** A place a line break may be taken. */
    record Break(BreakKind kind) implements Doc { }

    /**
     * A unit that is printed flat if it fits, or broken as a whole if it does not.
     *
     * <p>A {@link GroupKind#FIRST_LINE} group narrows what "fits" means to the first line the group
     * would print: measuring stops at the first break the content forces rather than declaring the
     * group unable to be flat. A forced break still reaches the groups outside this one — the line
     * really is there — it just no longer decides this group.
     */
    record Group(Doc content, GroupKind kind) implements Doc { }

    /** Adds {@code columns} of indentation to line breaks inside {@code content}. */
    record Indent(int columns, Doc content) implements Doc { }

    /**
     * Adds {@code columns} of indentation only when the enclosing group breaks.
     *
     * <p>Ordinary {@link Indent} indents whatever breaks are inside it, and for every group that
     * either prints flat or has no breaks left inside it when flat, that is the same thing. A
     * {@linkplain GroupKind#FIRST_LINE first-line group} is the exception: it can print flat around
     * content that still breaks — a chain flat around a block lambda — and the lines that lambda
     * brings belong to the statement's indentation rather than to the wrapping that never happened.
     */
    record IndentIfBreak(int columns, Doc content) implements Doc { }

    /**
     * Gives {@code content} the indent of the line it opens on, when the printer indents from line
     * starts. A braced body opened deep in a wrapped expression then closes level with that line.
     */
    record Rebase(Doc content) implements Doc { }

    /** Indents {@code content} to the current column rather than by a fixed amount. */
    record Align(Doc content) implements Doc { }

    /**
     * Sets the indent of {@code content} to {@code columns} absolutely, rather than adding to the
     * indent that is already in force.
     *
     * <p>If this document is the first thing on its line, the indent that was just written is replaced
     * so the line actually starts at that column. That is how a comment can sit in column one, or keep
     * the indent the author wrote, while the code around it follows the ordinary indent rules.
     */
    record LineIndent(int columns, Doc content) implements Doc { }

    /**
     * A break in front of {@code content} that is taken only when the content's first line would not
     * fit after it. Taken, the content is indented by {@code columns}; left, the content stays on the
     * line and breaks inside itself.
     *
     * @param lead whether a fill may keep the part holding this fluid on its line as long as the line
     *     reaches the fluid, since the part can take its break here
     */
    record Fluid(int columns, Break separator, Doc content, Lead lead) implements Doc { }

    /** How a fluid lets a fill keep the part that holds it; see {@link Fluid#lead()}. */
    enum Lead {

        NONE,
        ALWAYS,

        /** Only while the whole part would not fit on a line of its own either. */
        UNLESS_PART_FITS_BELOW

    }

    /** Fills as many parts onto each line as fit, breaking between them as needed. */
    record Fill(List<Doc> parts) implements Doc { }

    /** Prints {@code broken} when the enclosing group breaks, {@code flat} when it does not. */
    record IfBreak(Doc broken, Doc flat) implements Doc { }

    /** Defers {@code content} to the end of the current line; how trailing comments are placed. */
    record LineSuffix(Doc content) implements Doc { }

    /** Forces every enclosing group to break without printing anything itself. */
    record BreakParent() implements Doc { }

    /**
     * Prints nothing, and records where it landed so a column alignment rule can pad there.
     *
     * <p>Nothing about the layout depends on a mark: it has no width, so the same document prints to
     * the same text whether the marks are there or not. That is the whole point — alignment is
     * applied to the printed text afterwards and can never change which breaks were taken.
     */
    record Mark(AlignmentSite site) implements Doc { }

}
