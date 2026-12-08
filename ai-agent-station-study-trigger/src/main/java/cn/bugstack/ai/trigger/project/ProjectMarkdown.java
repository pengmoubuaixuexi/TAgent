package cn.bugstack.ai.trigger.project;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;

/** Character offsets always refer to the stored Markdown, including its original line endings. */
public final class ProjectMarkdown {
    private ProjectMarkdown() {}

    public record Paragraph(int index, int start, int end, String text) {}
    private static final Pattern LINE = Pattern.compile("([^\\r\\n]*)(?:\\r\\n|\\n|\\r|$)");
    private static final Pattern FENCE = Pattern.compile("^ {0,3}([~]{3,}|[\\x60]{3,})(.*)$");
    private static final Pattern HEADING = Pattern.compile("^ {0,3}#{1,6}(?:\\s+.*|$)");
    private static final String NUMBER = "[0-9]{1,18}+(?:\\.[0-9]{1,12}+)?";
    private static final Pattern NUMBERS = Pattern.compile(NUMBER);

    public static List<Paragraph> paragraphs(String markdown) {
        List<Paragraph> result = new ArrayList<>();
        int start = -1, end = -1;
        String fence = null;
        var lines = LINE.matcher(markdown);
        while (lines.find() && lines.start() < markdown.length()) {
            String line = lines.group(1);
            var marker = FENCE.matcher(line);
            if (fence != null) {
                end = lines.end(1);
                if (marker.matches() && marker.group(1).startsWith(fence) && marker.group(2).isBlank()) {
                    add(result, markdown, start, end);
                    start = -1;
                    fence = null;
                }
            } else if (marker.matches()) {
                add(result, markdown, start, end);
                start = lines.start(); end = lines.end(1);
                fence = marker.group(1);
            } else if (line.isBlank() || HEADING.matcher(line).matches()) {
                add(result, markdown, start, end);
                start = -1;
                if (!line.isBlank()) add(result, markdown, lines.start(), lines.end(1));
            } else {
                if (start < 0) start = lines.start();
                end = lines.end(1);
            }
        }
        add(result, markdown, start, end);
        return result;
    }

    private static void add(List<Paragraph> result, String markdown, int start, int end) {
        if (start >= 0) result.add(new Paragraph(result.size(), start, end, markdown.substring(start, end)));
    }

    static String replace(String markdown, Paragraph selected, String replacement) {
        return markdown.substring(0, selected.start()) + replacement + markdown.substring(selected.end());
    }

    static boolean uniqueQuote(String text, String quote) {
        int first = text.indexOf(quote);
        return !quote.isBlank() && first >= 0 && text.indexOf(quote, first + 1) < 0;
    }

    /** Suggest only a uniquely traceable replacement in the actual latest snapshot. */
    static String currentQuote(String oldText, String quote, String latest) {
        String row = quote.strip();
        if (row.contains("\n") || row.contains("\r")) return sameExcerpt(latest, quote) ? quote : null;
        boolean wholeRow = oldText.lines().anyMatch(line -> line.strip().equals(row));
        if (!wholeRow) return sameExcerpt(latest, quote) ? quote : numericUpdate(oldText, quote, latest);
        if (latest.lines().map(String::strip).filter(row::equals).limit(2).count() == 1) return quote;
        int start = row.startsWith("|") ? 1 : 0;
        for (int i = start; i < row.length(); i++) {
            if (",\t:：|=".indexOf(row.charAt(i)) < 0) continue;
            if (row.substring(start, i).isBlank()) return null;
            String key = row.substring(0, i + 1);
            if (!row.equals(uniqueRow(oldText, key))) return null;
            String candidate = uniqueRow(latest, key);
            return candidate != null && candidate.length() <= 2000 ? candidate : null;
        }
        return numericUpdate(oldText, quote, latest);
    }

    private static boolean sameExcerpt(String text, String quote) {
        if (!uniqueQuote(text, quote)) return false;
        int start = text.indexOf(quote), end = start + quote.length();
        // A literal "80" inside the new "800" or "80.5" is no longer the old numeric value.
        if (Character.isDigit(quote.charAt(0)) && start > 0 && (Character.isDigit(text.charAt(start - 1))
                || text.charAt(start - 1) == '.' && start >= 2 && Character.isDigit(text.charAt(start - 2)))) return false;
        return !Character.isDigit(quote.charAt(quote.length() - 1)) || end == text.length()
                || !Character.isDigit(text.charAt(end)) && !(text.charAt(end) == '.' && end + 1 < text.length()
                && Character.isDigit(text.charAt(end + 1)));
    }

    // Identical wording with revised numbers, e.g. “准确率达到 81.5%”. Never guess if either
    // version contains two passages with that wording, or if any surrounding words changed.
    private static String numericUpdate(String oldText, String quote, String latest) {
        if (quote.codePoints().filter(Character::isLetter).limit(4).count() < 4) return null;
        var numbers = NUMBERS.matcher(quote);
        StringBuilder pattern = new StringBuilder();
        int end = 0, count = 0;
        while (numbers.find()) {
            if (++count > 8) return null;
            pattern.append(Pattern.quote(quote.substring(end, numbers.start()))).append(NUMBER);
            end = numbers.end();
        }
        if (count == 0) return null;
        pattern.append(Pattern.quote(quote.substring(end)));
        // Numeric substrings cannot be clipped out of a longer decimal when they end the quotation.
        if (end == quote.length()) pattern.append("(?![0-9.])");
        if (Character.isDigit(quote.charAt(0))) pattern.insert(0, "(?<![0-9.])");
        Pattern template = Pattern.compile(pattern.toString());
        if (!quote.equals(singleMatch(oldText, template))) return null;
        String current = singleMatch(latest, template);
        return current != null && current.length() <= 2000 ? current : null;
    }

    private static String singleMatch(String text, Pattern pattern) {
        var match = pattern.matcher(text);
        if (!match.find()) return null;
        String result = match.group();
        return match.find() ? null : result;
    }

    private static String uniqueRow(String text, String key) {
        String match = null;
        var lines = LINE.matcher(text);
        while (lines.find() && lines.start() < text.length()) {
            String line = lines.group(1).strip();
            if (line.startsWith(key)) {
                if (match != null) return null;
                match = line;
            }
        }
        return match;
    }
}
