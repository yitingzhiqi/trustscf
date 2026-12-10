package io.github.yitingzhiqi.trustscf.knowledge.index;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Splits a Markdown or plain-text original into {@link Chunk}s (ADR-0016). Deterministic: the same text and
 * settings always give the same chunks, so re-indexing overwrites rather than duplicates.
 *
 * <ol>
 *   <li>ATX headings ({@code #} to {@code ######}, outside fenced code) open sections; a chunk never spans two
 *       sections and carries the heading path above it.</li>
 *   <li>Within a section, paragraphs (runs of non-blank lines) are packed greedily up to {@code maxChars}.</li>
 *   <li>A paragraph longer than {@code maxChars} is split after sentence ends (。！？；!?; or a line break), and a
 *       sentence still longer than that is cut hard.</li>
 *   <li>When a section needs several chunks, each one after the first starts up to {@code overlapChars} before
 *       the end of the previous one, so a fact cut at a boundary is still whole in one of them.</li>
 * </ol>
 *
 * <p>Lengths count UTF-16 characters; a cut never splits a surrogate pair. Chinese contract text runs at
 * roughly one token per 1-1.5 characters, so the default 500 stays far below the embedding model's input limit.
 */
public class MarkdownChunker {

    private static final Pattern HEADING = Pattern.compile("^ {0,3}(#{1,6})[ \\t]+(.*?)[ \\t]*#*[ \\t]*$");
    private static final Pattern FENCE = Pattern.compile("^ {0,3}(```|~~~)");
    private static final String SENTENCE_ENDS = "。！？；!?;\n";

    private final int maxChars;
    private final int overlapChars;

    public MarkdownChunker(int maxChars, int overlapChars) {
        if (maxChars < 50) {
            throw new IllegalArgumentException("maxChars must be at least 50");
        }
        if (overlapChars < 0 || overlapChars > maxChars / 2) {
            throw new IllegalArgumentException("overlapChars must be between 0 and maxChars / 2");
        }
        this.maxChars = maxChars;
        this.overlapChars = overlapChars;
    }

    public List<Chunk> chunk(String docId, int version, String text) {
        List<Chunk> chunks = new ArrayList<>();
        for (Section section : sections(text)) {
            for (int[] range : pack(text, units(text, section.start(), section.end()))) {
                chunks.add(new Chunk(docId, version, chunks.size(), section.path(),
                        text.substring(range[0], range[1]), range[0], range[1]));
            }
        }
        return chunks;
    }

    private record Section(List<String> path, int start, int end) {
    }

    private record Heading(int level, String title) {
    }

    /** Body ranges between headings, each with the heading path above it. */
    private static List<Section> sections(String text) {
        List<Section> sections = new ArrayList<>();
        Deque<Heading> stack = new ArrayDeque<>();
        int bodyStart = 0;
        boolean inFence = false;
        int pos = 0;
        while (pos < text.length()) {
            int eol = text.indexOf('\n', pos);
            int next = eol < 0 ? text.length() : eol + 1;
            String line = text.substring(pos, eol < 0 ? text.length() : eol);
            if (line.endsWith("\r")) {
                line = line.substring(0, line.length() - 1);
            }
            if (FENCE.matcher(line).find()) {
                inFence = !inFence;
            } else if (!inFence) {
                Matcher m = HEADING.matcher(line);
                if (m.matches()) {
                    sections.add(new Section(path(stack), bodyStart, pos));
                    int level = m.group(1).length();
                    while (!stack.isEmpty() && stack.peekLast().level() >= level) {
                        stack.removeLast();
                    }
                    stack.addLast(new Heading(level, m.group(2)));
                    bodyStart = next;
                }
            }
            pos = next;
        }
        sections.add(new Section(path(stack), bodyStart, text.length()));
        return sections;
    }

    private static List<String> path(Deque<Heading> stack) {
        return stack.stream().map(Heading::title).filter(t -> !t.isBlank()).toList();
    }

    /** Paragraphs of the section, split further into sentences and hard cuts where one is too long. */
    private List<int[]> units(String text, int start, int end) {
        List<int[]> units = new ArrayList<>();
        int pos = start;
        while (pos < end) {
            // Skip blank lines, then take lines up to the next blank line.
            int lineEnd = lineEnd(text, pos, end);
            if (text.substring(pos, lineEnd).isBlank()) {
                pos = Math.min(lineEnd + 1, end);
                continue;
            }
            int paraStart = pos;
            int paraEnd = lineEnd;
            pos = Math.min(lineEnd + 1, end);
            while (pos < end) {
                lineEnd = lineEnd(text, pos, end);
                if (text.substring(pos, lineEnd).isBlank()) {
                    break;
                }
                paraEnd = lineEnd;
                pos = Math.min(lineEnd + 1, end);
            }
            int[] trimmed = trim(text, paraStart, paraEnd);
            if (trimmed != null) {
                split(text, trimmed[0], trimmed[1], units);
            }
        }
        return units;
    }

    private static int lineEnd(String text, int pos, int end) {
        int eol = text.indexOf('\n', pos);
        return eol < 0 || eol > end ? end : eol;
    }

    private void split(String text, int start, int end, List<int[]> out) {
        if (end - start <= maxChars) {
            out.add(new int[] {start, end});
            return;
        }
        int pieceStart = start;
        for (int i = start; i < end; i++) {
            if (SENTENCE_ENDS.indexOf(text.charAt(i)) >= 0) {
                addHardCut(text, pieceStart, i + 1, out);
                pieceStart = i + 1;
            }
        }
        addHardCut(text, pieceStart, end, out);
    }

    private void addHardCut(String text, int start, int end, List<int[]> out) {
        int[] trimmed = trim(text, start, end);
        if (trimmed == null) {
            return;
        }
        int pos = trimmed[0];
        while (trimmed[1] - pos > maxChars) {
            int cut = pos + maxChars;
            if (Character.isLowSurrogate(text.charAt(cut))) {
                cut--; // keep the pair together and stay within maxChars
            }
            out.add(new int[] {pos, cut});
            pos = cut;
        }
        out.add(new int[] {pos, trimmed[1]});
    }

    /** Greedily joins units into chunks of at most maxChars, with an overlap between consecutive chunks. */
    private List<int[]> pack(String text, List<int[]> units) {
        List<int[]> chunks = new ArrayList<>();
        int i = 0;
        int carriedStart = -1;
        while (i < units.size()) {
            int start = carriedStart >= 0 ? carriedStart : units.get(i)[0];
            int end = units.get(i)[1];
            int j = i + 1;
            while (j < units.size() && units.get(j)[1] - start <= maxChars) {
                end = units.get(j)[1];
                j++;
            }
            int[] trimmed = trim(text, start, end);
            chunks.add(trimmed);
            carriedStart = -1;
            if (j < units.size() && overlapChars > 0) {
                int overlapStart = safeCut(text, Math.max(trimmed[0] + 1, end - overlapChars));
                if (units.get(j)[1] - overlapStart <= maxChars && trim(text, overlapStart, end) != null) {
                    carriedStart = trim(text, overlapStart, end)[0];
                }
            }
            i = j;
        }
        return chunks;
    }

    /** Moves a cut off the low half of a surrogate pair. */
    private static int safeCut(String text, int index) {
        return index > 0 && index < text.length() && Character.isLowSurrogate(text.charAt(index)) ? index + 1 : index;
    }

    /** The range without leading and trailing whitespace, or null when nothing is left. */
    private static int[] trim(String text, int start, int end) {
        while (start < end && Character.isWhitespace(text.charAt(start))) {
            start++;
        }
        while (end > start && Character.isWhitespace(text.charAt(end - 1))) {
            end--;
        }
        return start < end ? new int[] {start, end} : null;
    }
}
