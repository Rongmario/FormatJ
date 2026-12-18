package zone.rong.formatj.core.layout;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.Iterator;
import java.util.List;

import zone.rong.formatj.core.ir.AlignmentSite;
import zone.rong.formatj.core.ir.Doc;
import zone.rong.formatj.core.ir.DocBreaks;

/**
 * Renders a {@link Doc} to text, choosing which optional breaks to take.
 *
 * <p>The algorithm is the usual one: walk the document with an explicit stack, and when a group is
 * reached, look ahead to see whether it fits flat on what remains of the line. If it does, print it
 * flat; if it does not, break it and reconsider each nested group on its own. Line suffixes are held
 * back until the next line break, which is how a trailing comment stays trailing.
 */
public final class DocPrinter {

    // The indent of a command measured by fits whose fluids end the line, as they would in broken content.
    private static final int FLUID_ENDS = -1;

    private final int maxWidth;
    private final boolean useTabs;
    private final int tabWidth;
    private final String lineSeparator;
    private final boolean trimTrailingWhitespace;
    private final boolean indentBlankLines;
    private final boolean fromLineStart;

    private Doc.Fluid stoppedAt;

    /**
     * @param maxWidth columns a line may occupy before groups must break
     * @param useTabs whether indentation is written with tab characters
     * @param tabWidth columns one tab occupies, used both to write and to measure indentation
     * @param lineSeparator the terminator written at every line break
     * @param trimTrailingWhitespace whether a line's trailing spaces are dropped as it is closed
     * @param indentBlankLines whether a line with nothing on it still carries its indentation. The
     *     two settings meet on exactly those lines: trimming would strip the indentation away again,
     *     so this exempts a blank line from it and leaves every other line trimmed as before.
     * @param fromLineStart whether an indent counts from the start of the line it opens on rather than
     *     from the indent of the construct around it
     */
    public DocPrinter(
        int maxWidth,
        boolean useTabs,
        int tabWidth,
        String lineSeparator,
        boolean trimTrailingWhitespace,
        boolean indentBlankLines,
        boolean fromLineStart
    ) {
        this.maxWidth = maxWidth;
        this.useTabs = useTabs;
        this.tabWidth = tabWidth;
        this.lineSeparator = lineSeparator;
        this.trimTrailingWhitespace = trimTrailingWhitespace;
        this.indentBlankLines = indentBlankLines;
        this.fromLineStart = fromLineStart;
    }

    /** A printer indenting with spaces and ending lines with a newline. */
    public static DocPrinter ofSpaces(int maxWidth) {
        return new DocPrinter(maxWidth, false, 4, "\n", true, false, false);
    }

    private static void pushReversed(Deque<Command> commands, List<Doc> parts, int indent, Mode mode) {
        for (int i = parts.size() - 1; i >= 0; i--) {
            commands.push(new Command(indent, mode, parts.get(i)));
        }
    }

    private static boolean endsLine(List<Doc> lineSuffixes) {
        for (Doc suffix : lineSuffixes) {
            if (DocBreaks.forcesBreak(suffix)) {
                return true;
            }
        }
        return false;
    }

    private static void trimTrailingSpaces(StringBuilder out) {
        int end = out.length();
        while (end > 0 && (out.charAt(end - 1) == ' ' || out.charAt(end - 1) == '\t')) {
            end--;
        }
        out.setLength(end);
    }

    private static boolean endsWithHorizontalWhitespace(String text) {
        char last = text.charAt(text.length() - 1);
        return last == ' ' || last == '\t';
    }

    /** Whether the doc ends in a braced body, which only punctuation, such as a comma, may follow. */
    private static boolean endsInBracedBody(Doc doc) {
        return switch (doc) {
            case Doc.Rebase ignored -> true;
            case Doc.Concat concat -> {
                List<Doc> parts = concat.parts();
                int last = parts.size() - 1;
                while (last >= 0 && isText(parts.get(last))) {
                    last--;
                }
                yield last >= 0 && endsInBracedBody(parts.get(last));
            }
            case Doc.Group group -> endsInBracedBody(group.content());
            case Doc.Fluid fluid -> endsInBracedBody(fluid.content());
            case Doc.Indent indent -> endsInBracedBody(indent.content());
            case Doc.IndentIfBreak indent -> endsInBracedBody(indent.content());
            default -> false;
        };
    }

    private static boolean isText(Doc doc) {
        return doc instanceof Doc.Text ||
            doc instanceof Doc.Concat concat && concat.parts().stream().allMatch(DocPrinter::isText);
    }

    /** The printed text, for callers with no alignment to apply. */
    public String print(Doc document) {
        return printMarked(document).text();
    }

    public Printed printMarked(Doc document) {
        Doc prepared = DocBreaks.propagate(document);
        StringBuilder out = new StringBuilder();
        List<Mark> marks = new ArrayList<>();
        List<Doc> lineSuffixes = new ArrayList<>();
        Deque<Command> commands = new ArrayDeque<>();
        commands.push(new Command(0, Mode.BREAK, prepared));
        int column = 0;
        int lineIndent = 0;
        boolean preserveTrailingWhitespace = false;

        while (!commands.isEmpty() || !lineSuffixes.isEmpty()) {
            if (commands.isEmpty()) {
                // Suffixes held back past the last break: the end of the file, with no break left to
                // flush them at. They are printed here rather than by a second printer so that a mark
                // inside one — a comment trailing the last line — is still recorded.
                for (int i = lineSuffixes.size() - 1; i >= 0; i--) {
                    commands.push(new Command(0, Mode.BREAK, lineSuffixes.get(i)));
                }
                lineSuffixes.clear();
                continue;
            }
            Command command = commands.pop();
            Doc doc = command.doc();
            int indent = command.indent();
            Mode mode = command.mode();
            // Where a nested indent counts from: constructs opened on one line share that line's indent.
            int base = fromLineStart ? Math.min(indent, lineIndent) : indent;

            switch (doc) {
                case Doc.Text text -> {
                    if (!text.value().isEmpty() && endsLine(lineSuffixes)) {
                        // A line comment is still waiting for the end of this line, and nothing may
                        // follow it there. Code the layout put on the same line moves to the next,
                        // and the space that would have separated them is dropped.
                        if (!text.value().isBlank()) {
                            commands.push(command);
                        }
                        commands.push(new Command(indent, Mode.BREAK, Doc.hardLine()));
                        break;
                    }
                    out.append(text.value());
                    int newline = text.value().lastIndexOf('\n');
                    column = newline < 0 ? column + text.value().length() : text.value().length() - newline - 1;
                    if (!text.value().isEmpty()) {
                        preserveTrailingWhitespace = text.preserveTrailingWhitespace() &&
                            endsWithHorizontalWhitespace(text.value());
                    }
                }
                case Doc.Concat concat -> pushReversed(commands, concat.parts(), indent, mode);
                case Doc.Indent nested -> commands.push(new Command(base + nested.columns(), mode, nested.content()));
                case Doc.IndentIfBreak nested ->
                    commands.push(new Command(
                        mode == Mode.BREAK ? base + nested.columns() : indent,
                        mode,
                        nested.content()
                    ));
                case Doc.Rebase rebase -> commands.push(new Command(base, mode, rebase.content()));
                case Doc.Align align -> commands.push(new Command(column, mode, align.content()));
                case Doc.LineIndent absolute -> {
                    if (lineIsAllWhitespace(out)) {
                        int start = out.lastIndexOf(lineSeparator);
                        int lineStart = start < 0 ? 0 : start + lineSeparator.length();
                        out.setLength(lineStart);
                        out.append(indentation(absolute.columns()));
                        column = absolute.columns();
                        lineIndent = absolute.columns();
                    }
                    commands.push(new Command(absolute.columns(), mode, absolute.content()));
                }
                case Doc.Group group -> {
                    boolean always = group.kind() == Doc.GroupKind.ALWAYS;
                    boolean forcedFlat = group.kind() == Doc.GroupKind.FORCED_FLAT;
                    boolean afterClosers = group.kind() == Doc.GroupKind.NOT_AFTER_CLOSERS && holdsOnlyClosers(out);
                    boolean firstLine = group.kind() == Doc.GroupKind.FIRST_LINE;
                    boolean flat = forcedFlat ||
                        !always &&
                            !afterClosers &&
                            mode != Mode.FLAT &&
                            fits(group.content(), maxWidth - column, commands, firstLine) ||
                        mode == Mode.FLAT && !always;
                    Mode chosen = !flat ? Mode.BREAK : firstLine && mode != Mode.FLAT ? Mode.HUG : Mode.FLAT;
                    commands.push(new Command(indent, chosen, group.content()));
                }
                case Doc.Fluid fluid -> {
                    boolean spaced = fluid.separator().kind() == Doc.BreakKind.LINE;
                    if (mode == Mode.FLAT ||
                        startFits(fluid.content(), maxWidth - column - (spaced ? 1 : 0), commands)) {
                        commands.push(new Command(indent, mode, fluid.content()));
                        commands.push(new Command(indent, Mode.FLAT, fluid.separator()));
                    } else {
                        commands.push(new Command(base + fluid.columns(), Mode.BREAK, fluid.content()));
                        commands.push(new Command(base + fluid.columns(), Mode.BREAK, fluid.separator()));
                    }
                }
                case Doc.Fill fill -> printFill(commands, fill.parts(), indent, mode, maxWidth - column);
                case Doc.IfBreak ifBreak ->
                    commands.push(new Command(indent, mode, mode == Mode.BREAK ? ifBreak.broken() : ifBreak.flat()));
                case Doc.LineSuffix suffix -> lineSuffixes.add(suffix.content());
                case Doc.Mark mark -> marks.add(new Mark(out.length(), mark.site()));
                case Doc.BreakParent ignored -> {
                    // Handled by DocBreaks.propagate before printing starts.
                }
                case Doc.Break lineBreak -> {
                    boolean hard = lineBreak.kind() == Doc.BreakKind.HARD || lineBreak.kind() == Doc.BreakKind.FRESH;
                    if (lineBreak.kind() == Doc.BreakKind.FRESH && lineSuffixes.isEmpty() && lineIsAllWhitespace(out)) {
                        break;
                    }
                    // An optional break taken at the start of a line would only open an empty one: the
                    // break separates content from content, and there is none above it. The content
                    // stays where it is, keeping the indent that line already carries.
                    if (!hard && mode == Mode.BREAK && lineSuffixes.isEmpty() && lineIsAllWhitespace(out)) {
                        break;
                    }
                    if (mode != Mode.BREAK && !hard && !endsLine(lineSuffixes)) {
                        if (lineBreak.kind() == Doc.BreakKind.LINE) {
                            out.append(' ');
                            column++;
                        }
                        break;
                    }
                    if (!lineSuffixes.isEmpty()) {
                        commands.push(new Command(indent, Mode.BREAK, lineBreak));
                        for (int i = lineSuffixes.size() - 1; i >= 0; i--) {
                            commands.push(new Command(indent, mode, lineSuffixes.get(i)));
                        }
                        lineSuffixes.clear();
                        break;
                    }
                    if (trimTrailingWhitespace &&
                        !preserveTrailingWhitespace &&
                        !(indentBlankLines && lineIsAllWhitespace(out))) {
                        trimTrailingSpaces(out);
                    }
                    out.append(lineSeparator).append(indentation(indent));
                    column = indent;
                    lineIndent = indent;
                    preserveTrailingWhitespace = false;
                }
            }
        }

        return new Printed(out.toString(), List.copyOf(marks));
    }

    /** Indentation text for a column count, honouring the tab settings. */
    private String indentation(int columns) {
        if (!useTabs) {
            return " ".repeat(columns);
        }
        return "\t".repeat(columns / tabWidth) + " ".repeat(columns % tabWidth);
    }

    /**
     * Fills as many parts onto the current line as fit.
     *
     * <p>Parts alternate content and separator. Each step decides only about the part in hand and the
     * one after it, then pushes the remainder back as another fill, which is what lets a list wrap
     * mid-line instead of collapsing all at once the way a broken group does.
     */
    private void printFill(Deque<Command> commands, List<Doc> parts, int indent, Mode mode, int remaining) {
        if (parts.isEmpty()) {
            return;
        }
        if (mode != Mode.BREAK) {
            pushReversed(commands, parts, indent, mode);
            return;
        }
        Doc content = parts.getFirst();
        if (content instanceof Doc.Fluid fluid &&
            !startFits(
                fluid.content(),
                remaining - (fluid.separator().kind() == Doc.BreakKind.LINE ? 1 : 0),
                parts.size() > 2 ? new ArrayDeque<>() : commands
            )) {
            // A part that moves to the next line takes the fill with it, so the parts after it fill
            // from there.
            List<Doc> moved = new ArrayList<>(parts);
            moved.set(0, fluid.content());
            commands.push(new Command(indent + fluid.columns(), mode, Doc.fill(moved)));
            commands.push(new Command(indent + fluid.columns(), Mode.BREAK, fluid.separator()));
            return;
        }
        // A fill decides one line at a time. A hard break in what follows ends this line; it does not
        // make the words before it too wide, even when an enclosing first-line group is flat.
        // Content that spans lines does not fit either: what follows it starts a line of its own, whether
        // the lines came from the margin or from breaks the content was always going to take.
        boolean multiline = DocBreaks.forcesBreak(content);
        // What follows the fill shares a line only with its last part. Before that the line can end at
        // the next separator, so the closing bracket after the list is not this part's to make room for.
        Deque<Command> afterContent = parts.size() > 2 ? new ArrayDeque<>() : commands;
        Deque<Command> afterPair = parts.size() > 3 ? new ArrayDeque<>() : commands;
        // A last part cannot end the line at the following separator: the closing delimiter comes after
        // it. A delimiter that may take its own line does not excuse it either — the list has to fit
        // the way it would with the delimiter attached — so the measurement goes on past soft lines.
        boolean lastPart = parts.size() <= 2;
        boolean contentFits = !multiline &&
            fitsWithDelimiter(content, content, remaining, indent, afterContent, true, lastPart);
        if (parts.size() == 1) {
            commands.push(new Command(indent, contentFits ? Mode.FLAT : Mode.BREAK, content));
            return;
        }
        Doc separator = parts.get(1);
        if (parts.size() == 2) {
            Mode chosen = contentFits ? Mode.FLAT : Mode.BREAK;
            commands.push(new Command(indent, chosen, separator));
            commands.push(new Command(indent, chosen, content));
            return;
        }
        List<Doc> rest = parts.subList(2, parts.size());
        Doc pair = Doc.concat(List.of(content, separator, parts.get(2)));
        // The next part joins this line only if all of it fits. One that spans lines starts its own,
        // as it would have before it was first broken. A pair that reaches the closing delimiter with
        // no remaining element to break before it is measured the way the last part is.
        boolean pairFits = !multiline &&
            (fitsWithDelimiter(pair, parts.get(2), remaining, indent, afterPair, false, parts.size() <= 3) ||
                fitsUpToFluid(Doc.concat(content, separator), parts.get(2), remaining, indent, afterPair));

        commands.push(new Command(indent, mode, Doc.fill(rest)));
        if (pairFits) {
            commands.push(new Command(indent, Mode.FLAT, separator));
            commands.push(new Command(indent, Mode.FLAT, content));
        } else if (contentFits) {
            commands.push(new Command(indent, Mode.BREAK, separator));
            commands.push(new Command(indent, Mode.FLAT, content));
        } else {
            // Indenting from line starts, a part that ends in a braced body closes level with the line
            // it opened on, so the next part may follow the closing brace when it fits there.
            boolean afterBrace = fromLineStart && multiline && endsInBracedBody(content);
            commands.push(new Command(indent, Mode.BREAK, afterBrace ? Doc.group(separator) : separator));
            commands.push(new Command(indent, Mode.BREAK, content));
        }
    }

    /**
     * Whether {@code next}, printed flat after {@code lead}, reaches a fluid before the line runs out.
     * The fluid can take the part's break later, so the part may join this line as far as it.
     */
    private boolean fitsUpToFluid(Doc lead, Doc next, int remaining, int indent, Deque<Command> after) {
        Deque<Command> rest = new ArrayDeque<>();
        rest.push(new Command(FLUID_ENDS, Mode.FLAT, next));
        stoppedAt = null;
        if (!fits(lead, Mode.FLAT, remaining, rest, false, false) || stoppedAt == null) {
            return false;
        }
        // Only a part that prints on one line can move below whole; one with a body of lines stays.
        return stoppedAt.lead() == Doc.Lead.ALWAYS || !fits(next, Mode.FLAT, maxWidth - indent, after, false, true);
    }

    /**
     * Whether a fill part fits, measured together with the closing delimiter when it reaches one.
     *
     * <p>Breaking before the last part only helps when that part then fits on a continuation line
     * with the delimiter and what follows it. When even that line overflows, the overflow lies past
     * the delimiter and is not the list's to make room for, so the part is measured on its own.
     *
     * @param last the part a break would move to a continuation line
     * @param indent the column a continuation line starts at
     */
    private boolean fitsWithDelimiter(
        Doc doc,
        Doc last,
        int remaining,
        int indent,
        Deque<Command> rest,
        boolean stopAtHardBreak,
        boolean withDelimiter
    ) {
        if (fits(doc, Mode.FLAT, remaining, rest, stopAtHardBreak, withDelimiter)) {
            return true;
        }
        return withDelimiter &&
            !fits(last, Mode.FLAT, maxWidth - indent, rest, true, true) &&
            fits(doc, Mode.FLAT, remaining, rest, stopAtHardBreak, false);
    }

    /**
     * Whether {@code doc}, printed flat, fits in what is left of the line.
     *
     * <p>What follows the document on the same line counts too: a group that fits on its own can
     * still push the closing bracket and semicolon after it past the margin, and deciding without
     * looking at them is how formatters end up emitting lines one or two characters too long.
     *
     * @param stopAtHardBreak whether a break the content forces ends the measurement rather than
     *     failing it. A document holding one cannot print flat, so the ordinary answer is that it
     *     does not fit; a {@linkplain Doc.GroupKind#FIRST_LINE first-line group} asks the narrower
     *     question of whether the line up to that break fits, which is the one it is judged on.
     */
    private boolean fits(Doc doc, int remaining, Deque<Command> rest, boolean stopAtHardBreak) {
        return fits(doc, Mode.FLAT, remaining, rest, stopAtHardBreak, false);
    }

    private boolean fits(
        Doc doc,
        Mode start,
        int remaining,
        Deque<Command> rest,
        boolean stopAtHardBreak,
        boolean pastSoftLines
    ) {
        if (remaining < 0) {
            return false;
        }
        Deque<Command> queue = new ArrayDeque<>();
        queue.push(new Command(0, start, doc));
        Iterator<Command> following = rest.iterator();
        int left = remaining;
        boolean lineEnded = false;
        boolean measuringRest = false;

        while (left >= 0) {
            if (queue.isEmpty()) {
                if (!following.hasNext()) {
                    return true;
                }
                queue.push(following.next());
                measuringRest = true;
                continue;
            }
            Command command = queue.pop();
            Mode mode = command.mode();
            switch (command.doc()) {
                case Doc.Text text -> {
                    // The printer moves text that follows a line comment to the next line. Inside the
                    // document that is a break it did not plan for, so the document does not fit flat.
                    // After it, the line simply ends there.
                    if (lineEnded && !text.value().isEmpty()) {
                        return measuringRest;
                    }
                    // Text written as it stands, such as a preserved text block, can span lines. Only
                    // its first line shares this one, and the line ends where that does.
                    int newline = text.value().indexOf('\n');
                    if (newline >= 0) {
                        left -= newline;
                        if (left < 0) {
                            return false;
                        }
                        return measuringRest || stopAtHardBreak;
                    }
                    left -= text.value().length();
                }
                case Doc.Concat concat -> pushReversed(queue, concat.parts(), command.indent(), mode);
                case Doc.Fill fill -> pushReversed(queue, fill.parts(), command.indent(), mode);
                case Doc.Fluid fluid -> {
                    if (command.indent() == FLUID_ENDS && fluid.lead() != Doc.Lead.NONE) {
                        stoppedAt = fluid;
                        return true;
                    }
                    if (mode != Mode.FLAT) {
                        // The line may end here, so everything measured so far did fit.
                        return true;
                    }
                    queue.push(new Command(command.indent(), mode, fluid.content()));
                    queue.push(new Command(command.indent(), mode, fluid.separator()));
                }
                // Only what follows the document can be hugged. A group there decides for itself when
                // printed, as it would in broken content, so its first line may end the measurement.
                case Doc.Group group ->
                    queue.push(new Command(
                        command.indent(),
                        group.kind() == Doc.GroupKind.FORCED_FLAT
                            ? Mode.FLAT
                            : group.kind() == Doc.GroupKind.ALWAYS || mode == Mode.HUG ? Mode.BREAK : mode,
                        group.content()
                    ));
                case Doc.Indent indent -> queue.push(new Command(command.indent(), mode, indent.content()));
                // Indentation has no width on the line being measured: it is spent after a break.
                case Doc.IndentIfBreak indent -> queue.push(new Command(command.indent(), mode, indent.content()));
                case Doc.Align align -> queue.push(new Command(command.indent(), mode, align.content()));
                case Doc.Rebase rebase -> queue.push(new Command(command.indent(), mode, rebase.content()));
                case Doc.LineIndent indent -> queue.push(new Command(command.indent(), mode, indent.content()));
                case Doc.IfBreak ifBreak ->
                    queue.push(new Command(
                        command.indent(),
                        mode,
                        mode == Mode.BREAK ? ifBreak.broken() : ifBreak.flat()
                    ));
                case Doc.LineSuffix suffix -> lineEnded |= DocBreaks.forcesBreak(suffix.content());
                case Doc.BreakParent ignored -> {
                    // Break propagation happens before printing.
                }
                case Doc.Mark ignored -> {
                    // A mark has no width, so it can never be what pushes a line past the margin.
                }
                case Doc.Break lineBreak -> {
                    if (mode == Mode.BREAK ||
                        lineBreak.kind() != Doc.BreakKind.LINE && lineBreak.kind() != Doc.BreakKind.SOFT) {
                        // The line ends here. Past the document that is simply where the measuring stops; inside
                        // it, a break the document was always going to take counts only for a first-line
                        // measurement. A soft line in what follows is the one exception: a last fill part is
                        // measured together with the closing delimiter after it, so the delimiter's soft line
                        // does not end the measurement — the delimiter may sit flat after the part, and the
                        // part has to leave room for it.
                        if (lineBreak.kind() == Doc.BreakKind.SOFT && measuringRest && pastSoftLines) {
                            continue;
                        }
                        return measuringRest || stopAtHardBreak;
                    }
                    if (lineBreak.kind() == Doc.BreakKind.LINE) {
                        left--;
                    }
                }
            }
        }
        return false;
    }

    /** Whether {@code doc} fits up to the first place it could break. */
    private boolean startFits(Doc doc, int remaining, Deque<Command> rest) {
        return fits(doc, Mode.BREAK, remaining, rest, true, false);
    }

    /** Whether nothing but whitespace has been written since the last line separator. */
    private boolean holdsOnlyClosers(StringBuilder out) {
        int start = out.lastIndexOf(lineSeparator);
        boolean closer = false;
        for (int i = start < 0 ? 0 : start + lineSeparator.length(); i < out.length(); i++) {
            char current = out.charAt(i);
            if (current == ')' || current == ']' || current == '}') {
                closer = true;
            } else if (current != ' ' && current != '\t') {
                return false;
            }
        }
        return closer;
    }

    private boolean lineIsAllWhitespace(StringBuilder out) {
        int start = out.lastIndexOf(lineSeparator);
        for (int i = start < 0 ? 0 : start + lineSeparator.length(); i < out.length(); i++) {
            char current = out.charAt(i);
            if (current != ' ' && current != '\t') {
                return false;
            }
        }
        return true;
    }

    private enum Mode {

        FLAT,
        BREAK,

        /**
         * A first-line group printed flat. Its own optional breaks stay flat, but nested groups and
         * fluids are measured again, because the lines after its first forced break still have to fit.
         */
        HUG

    }

    private record Command(int indent, Mode mode, Doc doc) { }

    /** Where one {@link Doc.Mark} ended up in the printed text. */
    public record Mark(int offset, AlignmentSite site) { }

    /** Printed text, and where the marks in it landed. */
    public record Printed(String text, List<Mark> marks) { }

}
