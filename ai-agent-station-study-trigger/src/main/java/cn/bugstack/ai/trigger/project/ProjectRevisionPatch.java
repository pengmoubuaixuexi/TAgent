package cn.bugstack.ai.trigger.project;

import com.fasterxml.jackson.databind.JsonNode;

import java.text.BreakIterator;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;

/** Maps model-visible units to exact offsets in the selected snapshot. */
final class ProjectRevisionPatch {
    private static final int MAX_UNITS = 256;
    private static final Pattern LINE = Pattern.compile("([^\\r\\n]*)(?:\\r\\n|\\r|\\n|$)");

    record Range(int start, int end) {}
    private record Edit(int start, int end, String text, boolean deletesUnits, int precedingSeparator) {}

    static List<Range> units(String source) {
        List<Range> ranges = new ArrayList<>();
        if (source.indexOf('\n') >= 0 || source.indexOf('\r') >= 0) {
            var lines = LINE.matcher(source);
            while (lines.find() && lines.start() < source.length()) ranges.add(new Range(lines.start(1), lines.end(1)));
        } else {
            var sentences = BreakIterator.getSentenceInstance(Locale.ROOT);
            sentences.setText(source);
            for (int start = sentences.first(), end; (end = sentences.next()) != BreakIterator.DONE; start = end) {
                int textEnd = end;
                if (end < source.length()) {
                    while (textEnd > start && Character.isWhitespace(source.charAt(textEnd - 1))) textEnd--;
                }
                ranges.add(new Range(start, textEnd));
            }
        }
        if (ranges.size() <= MAX_UNITS) return ranges;
        int step = (ranges.size() + MAX_UNITS - 1) / MAX_UNITS;
        List<Range> merged = new ArrayList<>();
        for (int i = 0; i < ranges.size(); i += step) {
            merged.add(new Range(ranges.get(i).start(), ranges.get(Math.min(i + step, ranges.size()) - 1).end()));
        }
        return merged;
    }

    /** Applies only resolvable, disjoint edits; the rest of the Markdown is copied verbatim. */
    static String apply(String source, List<Range> units, JsonNode patch) {
        if (!patch.isArray() || patch.size() > MAX_UNITS) throw invalid();
        List<Edit> edits = new ArrayList<>();
        for (JsonNode item : patch) {
            int first = unit(item.path("first"), units.size());
            int last = unit(item.path("last"), units.size());
            JsonNode text = item.path("text");
            if (last < first || !text.isTextual()) throw invalid();
            int start = units.get(first).start();
            int end = units.get(last).end();
            boolean deletesUnits = !item.has("old") && text.textValue().isEmpty();
            if (item.has("old")) {
                JsonNode old = item.path("old");
                if (!old.isTextual() || old.textValue().isEmpty()) throw invalid();
                String area = source.substring(start, end);
                int match = area.indexOf(old.textValue());
                if (match < 0 || area.indexOf(old.textValue(), match + 1) >= 0) throw invalid();
                start += match;
                end = start + old.textValue().length();
            } else if (deletesUnits && last < units.size() - 1) {
                end = units.get(last + 1).start();
            }
            int precedingSeparator = deletesUnits && first > 0 ? start - units.get(first - 1).end() : 0;
            edits.add(new Edit(start, end, text.textValue(), deletesUnits, precedingSeparator));
        }
        edits.sort(Comparator.comparingInt(Edit::start));
        StringBuilder result = new StringBuilder(source.length());
        int cursor = 0;
        int trimIfTailDeleted = 0;
        for (Edit edit : edits) {
            if (edit.start() < cursor || edit.end() == edit.start()) throw invalid();
            result.append(source, cursor, edit.start()).append(edit.text());
            if (!edit.deletesUnits()) trimIfTailDeleted = 0;
            else if (edit.start() > cursor) trimIfTailDeleted = Math.min(edit.precedingSeparator(), edit.start() - cursor);
            cursor = edit.end();
        }
        result.append(source, cursor, source.length());
        if (cursor == source.length()) result.setLength(result.length() - trimIfTailDeleted);
        return result.toString();
    }

    private static int unit(JsonNode index, int size) {
        if (!index.isIntegralNumber() || !index.canConvertToInt() || index.intValue() < 1 || index.intValue() > size) throw invalid();
        return index.intValue() - 1;
    }

    private static IllegalArgumentException invalid() {
        return new IllegalArgumentException("Invalid or overlapping revision edits");
    }
}
