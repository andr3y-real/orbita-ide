package com.orbita.ide;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Parses the Markdown used in chat prose. Fenced code is handled by the chat view. */
final class OrbitChatMarkdown {
    enum Style { BOLD, ITALIC, CODE, LINK, CITATION, HEADING, LIST, QUOTE }

    static final class Run {
        final Style style;
        final int start, end, level;
        final String target;

        Run(Style style, int start, int end, int level, String target) {
            this.style = style;
            this.start = start;
            this.end = end;
            this.level = level;
            this.target = target;
        }
    }

    static final String FENCE_MARKER = "`{2,}|~{3,}";

    static Matcher fenceEnd(String source, String fence) {
        return Pattern.compile("(?m)^ {0,3}" + Pattern.quote(fence)
                + Pattern.quote(fence.substring(0, 1)) + "*[ \\t]*\\r?$").matcher(source);
    }

    private static final Pattern HEADING = Pattern.compile("^ {0,3}(#{1,6})[ \\t]+(.+)$");
    private static final Pattern HEADING_END = Pattern.compile("[ \\t]+#+[ \\t]*$");
    private static final Pattern LIST = Pattern.compile("^([ \\t]*)([-+*]|[0-9]{1,9}[.)])[ \\t]+(.+)$");
    private static final Pattern QUOTE = Pattern.compile("^ {0,3}>[ \\t]?(.*)$");
    private static final Pattern INLINE = Pattern.compile(
            "\\\\(?<escaped>[\\\\`*_#>\\[\\]()+.!-])"
            + "|(?<!`)(?<ticks>`{1,6})(?!`)(?<code>.+?)(?<!`)\\k<ticks>(?!`)"
            + "|\\[(?<label>[^\\[\\]]+)\\]\\((?<target>https?://[^\\s<>]+?)\\)"
            + "|(?<url>https?://[^\\s<>\\[\\]()`*]+|(?<![\\w@.])(?:localhost|127\\.0\\.0\\.1):[0-9]{1,5}\\b(?:[/#?][^\\s<>\\[\\]()`*]*)?)"
            + "|(?<citation>\\[[0-9]{1,2}\\])"
            + "|\\*\\*\\*(?<both>\\S(?:.*?\\S)?)\\*\\*\\*(?!\\*)"
            + "|\\*\\*(?<bold>\\S(?:.*?\\S)?)\\*\\*(?!\\*)"
            + "|(?<![\\p{L}\\p{N}_])__(?<under>\\S(?:.*?\\S)?)__(?![\\p{L}\\p{N}_])"
            + "|(?<![\\p{L}\\p{N}*])\\*(?<italic>[^*\\s](?:[^*]*?[^*\\s])?)\\*(?![\\p{L}\\p{N}*])"
            + "|(?<![\\p{L}\\p{N}_])_(?<underitalic>[^_\\s](?:[^_]*?[^_\\s])?)_(?![\\p{L}\\p{N}_])");

    final String text;
    final List<Run> runs;

    private OrbitChatMarkdown(String text, List<Run> runs) {
        this.text = text;
        this.runs = runs;
    }

    static OrbitChatMarkdown parse(String source) {
        StringBuilder text = new StringBuilder(source.length());
        List<Run> runs = new ArrayList<>();
        int offset = 0;
        while (offset < source.length()) {
            int next = source.indexOf('\n', offset);
            int end = next < 0 ? source.length() : next;
            if (end > offset && source.charAt(end - 1) == '\r') end--;
            appendLine(source.substring(offset, end), text, runs);
            if (next < 0) break;
            text.append('\n');
            offset = next + 1;
        }
        return new OrbitChatMarkdown(text.toString(), runs);
    }

    private static final Pattern RULE = Pattern.compile("^ {0,3}(?:- *- *-[- ]*|\\* *\\* *\\*[* ]*|_ *_ *_[ _]*)$");

    private static void appendLine(String line, StringBuilder text, List<Run> runs) {
        if (RULE.matcher(line).matches()) return;
        Matcher block = HEADING.matcher(line);
        Style style = null;
        int level = 0;
        int start = text.length();
        if (block.matches()) {
            style = Style.HEADING;
            level = block.group(1).length();
            line = HEADING_END.matcher(block.group(2)).replaceFirst("");
        } else {
            block = LIST.matcher(line);
            if (block.matches()) {
                style = Style.LIST;
                level = Math.min(4, block.group(1).replace("\t", "    ").length() / 2);
                String marker = block.group(2);
                text.append(marker.length() == 1 ? "•" : marker).append(' ');
                line = block.group(3);
            } else {
                block = QUOTE.matcher(line);
                if (block.matches()) {
                    style = Style.QUOTE;
                    line = block.group(1);
                }
            }
        }
        appendInline(line, text, runs, 0);
        if (style != null && text.length() > start) runs.add(new Run(style, start, text.length(), level, null));
    }

    private static void appendInline(String source, StringBuilder text, List<Run> runs, int depth) {
        if (depth == 4 || source.length() > 16000) {
            text.append(source);
            return;
        }
        Matcher matcher = INLINE.matcher(source);
        int last = 0;
        while (matcher.find()) {
            text.append(source, last, matcher.start());
            last = matcher.end();
            int start = text.length();
            if (matcher.group("escaped") != null) {
                text.append(matcher.group("escaped"));
            } else if (matcher.group("code") != null) {
                text.append(matcher.group("code"));
                runs.add(new Run(Style.CODE, start, text.length(), 0, null));
            } else if (matcher.group("label") != null) {
                appendInline(matcher.group("label"), text, runs, depth + 1);
                runs.add(new Run(Style.LINK, start, text.length(), 0, matcher.group("target")));
            } else if (matcher.group("url") != null) {
                String url = matcher.group("url");
                int end = url.length();
                while (end > 0 && ".,;:!?".indexOf(url.charAt(end - 1)) >= 0) end--;
                text.append(url, 0, end);
                String target = url.substring(0, end);
                if (!target.startsWith("http")) target = "http://" + target;
                runs.add(new Run(Style.LINK, start, text.length(), 0, target));
                text.append(url, end, url.length());
            } else if (matcher.group("citation") != null) {
                String badge = matcher.group("citation");
                text.append(badge);
                runs.add(new Run(Style.CITATION, start, text.length(), Integer.parseInt(badge.substring(1, badge.length() - 1)), null));
            } else {
                String both = matcher.group("both");
                String bold = matcher.group("bold");
                if (bold == null) bold = matcher.group("under");
                String italic = matcher.group("italic");
                if (italic == null) italic = matcher.group("underitalic");
                appendInline(both != null ? both : bold != null ? bold : italic, text, runs, depth + 1);
                if (both != null || bold != null) runs.add(new Run(Style.BOLD, start, text.length(), 0, null));
                if (both != null || italic != null) runs.add(new Run(Style.ITALIC, start, text.length(), 0, null));
            }
        }
        text.append(source, last, source.length());
    }
}
