package io.github.yitingzhiqi.trustscf.knowledge.index;

import java.util.regex.Pattern;

/**
 * The opening of a document, attached to every chunk of it for retrieval (T208, ADR-0019).
 *
 * <p>A chunk such as "年化融资利率：8.26%" does not say whose contract it belongs to; the parties are named once,
 * near the top. Contracts and policies put who and what they are about first (number, date, parties, scope), so
 * the first few lines of body text, with Markdown markers removed, stand in for a document summary without a
 * model call. The lead is only used to rank chunks (embedding input, keyword field, rerank input); what an answer
 * cites is always the chunk's own characters of the anchored original.
 *
 * @param text the opening, markers stripped and lines joined by a space; empty when the document has no body
 * @param startOffset UTF-16 index in the original of the first character the lead was taken from
 * @param endOffset UTF-16 index after the last character the lead was taken from
 */
public record DocumentLead(String text, int startOffset, int endOffset) {

    public static final int DEFAULT_MAX_CHARS = 200;

    /** Marks the lead line in embedding and rerank input, so the model reads it as context, not as the clause. */
    public static final String LABEL = "文档开头：";

    private static final DocumentLead NONE = new DocumentLead("", 0, 0);
    private static final Pattern HEADING = Pattern.compile("^ {0,3}#{1,6}[ \\t]+(.*?)[ \\t]*#*[ \\t]*$");
    private static final Pattern FENCE = Pattern.compile("^ {0,3}(`{3,}|~{3,}).*$");
    /** Block quote, list bullet or ordered-list number in front of a line. */
    private static final Pattern MARKER = Pattern.compile("^ {0,3}(?:>[ \\t]?|[-*+][ \\t]+|\\d{1,9}[.)][ \\t]+)+");

    /**
     * Takes lines from the top until {@code maxChars} characters are collected. A heading equal to the title is
     * skipped (it would repeat the title, which retrieval already has); other headings are kept, since a heading
     * like "合同双方" tells what the next lines are. Collection stops at the first fenced code block.
     */
    public static DocumentLead of(String original, String title, int maxChars) {
        if (maxChars <= 0 || original == null || original.isEmpty()) {
            return NONE;
        }
        StringBuilder lead = new StringBuilder();
        int start = -1;
        int end = 0;
        int lineStart = 0;
        while (lineStart < original.length() && lead.length() < maxChars) {
            int nl = original.indexOf('\n', lineStart);
            int lineEnd = nl < 0 ? original.length() : nl;
            String line = original.substring(lineStart, lineEnd);
            if (line.endsWith("\r")) {
                line = line.substring(0, line.length() - 1);
            }
            if (FENCE.matcher(line).matches()) {
                break;
            }
            var heading = HEADING.matcher(line);
            String content;
            int contentFrom;
            if (heading.matches()) {
                content = heading.group(1).strip();
                contentFrom = lineStart + heading.start(1);
                if (content.equals(title == null ? null : title.strip())) {
                    content = "";
                }
            } else {
                var marker = MARKER.matcher(line);
                int skip = marker.lookingAt() ? marker.end() : 0;
                content = line.substring(skip).strip();
                contentFrom = lineStart + skip + (line.substring(skip).length() - line.substring(skip).stripLeading()
                        .length());
            }
            if (!content.isEmpty()) {
                if (!lead.isEmpty()) {
                    if (lead.length() + 1 >= maxChars) {
                        // No room for even one character after the separator.
                        break;
                    }
                    lead.append(' ');
                }
                int room = maxChars - lead.length();
                if (content.length() > room) {
                    // Never leave half a surrogate pair at the end.
                    int cut = Character.isHighSurrogate(content.charAt(room - 1)) ? room - 1 : room;
                    content = content.substring(0, cut);
                }
                lead.append(content);
                if (start < 0) {
                    start = contentFrom;
                }
                end = contentFrom + content.length();
            }
            lineStart = lineEnd + 1;
        }
        String text = lead.toString().strip();
        return text.isEmpty() ? NONE : new DocumentLead(text, start, end);
    }

    public boolean isEmpty() {
        return text.isEmpty();
    }

    /** Whether {@code c} already holds every character the lead was taken from. */
    public boolean coveredBy(Chunk c) {
        return c.startOffset() <= startOffset && c.endOffset() >= endOffset;
    }
}
