package com.orbita.ide;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

final class OrbitUnifiedDiff {
    private static final Pattern HUNK = Pattern.compile(
            "^@@ -(\\d{1,12})(?:,(\\d{1,12}))? \\+(\\d{1,12})(?:,(\\d{1,12}))? @@");

    enum Kind { HEADER, HUNK, CONTEXT, ADD, REMOVE }

    static final class Line {
        final Kind kind;
        final long before;
        final long after;
        final String text;

        Line(Kind kind, long before, long after, String text) {
            this.kind = kind;
            this.before = before;
            this.after = after;
            this.text = text;
        }
    }

    static final class FilePatch {
        String path = "";
        int added;
        int removed;
        final List<Line> lines = new ArrayList<>();

        boolean empty() {
            return path.isEmpty() && lines.isEmpty();
        }
    }

    static List<FilePatch> parse(String diff) {
        List<FilePatch> patches = new ArrayList<>();
        FilePatch current = new FilePatch();
        String[] lines = diff.split("\n", -1);
        long oldLine = 0;
        long newLine = 0;
        long oldRemaining = 0;
        long newRemaining = 0;
        boolean git = false;
        for (int i = 0; i < lines.length; i++) {
            String line = lines[i];
            if (line.isEmpty() && i == lines.length - 1) break;
            boolean gitHeader = line.startsWith("diff --git ");
            boolean patchHeader = oldRemaining == 0 && newRemaining == 0 && line.startsWith("--- ")
                    && i + 1 < lines.length && lines[i + 1].startsWith("+++ ");
            if (gitHeader || (patchHeader && !git && !current.empty())) {
                if (!current.empty()) patches.add(current);
                current = new FilePatch();
                oldRemaining = newRemaining = 0;
                git = gitHeader;
            }
            if (patchHeader) {
                String previous = path(line.substring(4), git);
                String target = path(lines[++i].substring(4), git);
                current.path = target.equals("/dev/null") ? previous : target;
                continue;
            }
            if (line.startsWith("rename to ")) current.path = path(line.substring(10), false);
            if (line.startsWith("copy to ")) current.path = path(line.substring(8), false);
            Matcher range = HUNK.matcher(line);
            char prefix = line.isEmpty() ? 0 : line.charAt(0);
            if (range.find()) {
                oldLine = Long.parseLong(range.group(1));
                newLine = Long.parseLong(range.group(3));
                oldRemaining = range.group(2) == null ? 1 : Long.parseLong(range.group(2));
                newRemaining = range.group(4) == null ? 1 : Long.parseLong(range.group(4));
                current.lines.add(new Line(Kind.HUNK, 0, 0, line));
            } else if (prefix == '+' && newRemaining > 0) {
                current.added++;
                newRemaining--;
                current.lines.add(new Line(Kind.ADD, 0, newLine++, line));
            } else if (prefix == '-' && oldRemaining > 0) {
                current.removed++;
                oldRemaining--;
                current.lines.add(new Line(Kind.REMOVE, oldLine++, 0, line));
            } else if (prefix == ' ' && oldRemaining > 0 && newRemaining > 0) {
                oldRemaining--;
                newRemaining--;
                current.lines.add(new Line(Kind.CONTEXT, oldLine++, newLine++, line));
            } else if (!line.isEmpty()) {
                current.lines.add(new Line(Kind.HEADER, 0, 0, line));
            }
        }
        if (!current.empty()) patches.add(current);
        return patches;
    }

    private static String path(String raw, boolean git) {
        String path = raw.split("\t", 2)[0].trim();
        return git && (path.startsWith("a/") || path.startsWith("b/")) ? path.substring(2) : path;
    }
}
