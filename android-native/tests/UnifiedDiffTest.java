package com.orbita.ide;

import java.util.List;

public final class UnifiedDiffTest {
    public static void main(String[] args) {
        String patch = "--- src/one.txt\n+++ src/one.txt\n@@ -1,2 +1,2 @@\n"
                + " title\n--- removed content, not a file header\n+++ added content\n"
                + "\n--- /dev/null\n+++ b/new.txt\n@@ -0,0 +1 @@\n+new\n"
                + "\\ No newline at end of file\n";
        List<OrbitUnifiedDiff.FilePatch> files = OrbitUnifiedDiff.parse(patch);
        check(files.size() == 2, "expected two files");
        check(files.get(0).removed == 1 && files.get(0).added == 1, "counts for a replacement");
        check(files.get(0).lines.get(2).before == 2 && files.get(0).lines.get(3).after == 2, "line numbers");
        check(files.get(1).path.equals("b/new.txt"), "real project directory preserved");
        check(files.get(1).added == 1 && files.get(1).removed == 0, "new file counts");

        files = OrbitUnifiedDiff.parse("diff --git a/test b/test\n--- a/test\n+++ b/test\n"
                + "@@ -9,2 +9,0 @@\n-old\n-unused\n");
        check(files.get(0).path.equals("test") && files.get(0).removed == 2, "Git paths and deletion");
        check(files.get(0).lines.get(3).before == 10, "old line index");

        System.out.println("Unified diff checks passed.");
    }

    private static void check(boolean condition, String explanation) {
        if (!condition) throw new AssertionError(explanation);
    }
}
