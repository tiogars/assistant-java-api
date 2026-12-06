package fr.tiogars.domaintemplate.api.proposals;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/** Line-based diff (longest common subsequence) between two plain texts, rendered server-side. */
final class LineDiff {
    static final int MAX_LINES = 2000;
    private static final String OP = "op";
    private static final String TEXT = "text";

    private LineDiff() {
    }

    /** Returns {op: equal|delete|insert, text} entries; large inputs degrade to delete-all/insert-all. */
    static List<Map<String, String>> diff(String before, String after) {
        String[] a = lines(before);
        String[] b = lines(after);
        List<Map<String, String>> out = new ArrayList<>();
        if (a.length > MAX_LINES || b.length > MAX_LINES) {
            for (String line : a) {
                out.add(Map.of(OP, "delete", TEXT, line));
            }
            for (String line : b) {
                out.add(Map.of(OP, "insert", TEXT, line));
            }
            return out;
        }
        int[][] lcs = new int[a.length + 1][b.length + 1];
        for (int i = a.length - 1; i >= 0; i--) {
            for (int j = b.length - 1; j >= 0; j--) {
                lcs[i][j] = a[i].equals(b[j]) ? lcs[i + 1][j + 1] + 1 : Math.max(lcs[i + 1][j], lcs[i][j + 1]);
            }
        }
        int i = 0;
        int j = 0;
        while (i < a.length || j < b.length) {
            if (i < a.length && j < b.length && a[i].equals(b[j])) {
                out.add(Map.of(OP, "equal", TEXT, a[i]));
                i++;
                j++;
            } else if (j < b.length && (i == a.length || lcs[i][j + 1] >= lcs[i + 1][j])) {
                out.add(Map.of(OP, "insert", TEXT, b[j]));
                j++;
            } else {
                out.add(Map.of(OP, "delete", TEXT, a[i]));
                i++;
            }
        }
        return out;
    }

    private static String[] lines(String text) {
        return text == null || text.isEmpty() ? new String[0] : text.split("\n", -1);
    }
}
