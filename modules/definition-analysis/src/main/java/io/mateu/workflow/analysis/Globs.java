package io.mateu.workflow.analysis;

/**
 * Glob matching without a regular expression: {@code *} is any run of characters, {@code ?} (when asked for)
 * exactly one, everything else itself. A pattern compiled to a regex with one {@code .*} per star backtracks
 * exponentially on a text that almost matches; this walks both once, remembering only the last star, so its
 * cost is at worst the product of the two lengths whatever the pattern.
 */
final class Globs {

    private Globs() {
    }

    /** Whether the whole of {@code text} matches {@code pattern}. */
    static boolean matches(String pattern, String text, boolean questionMark) {
        int p = 0, t = 0, star = -1, resume = 0;
        while (t < text.length()) {
            if (p < pattern.length() && pattern.charAt(p) == '*') {
                star = p++;
                resume = t;
            } else if (p < pattern.length()
                    && ((questionMark && pattern.charAt(p) == '?') || pattern.charAt(p) == text.charAt(t))) {
                p++;
                t++;
            } else if (star >= 0) {
                p = star + 1;
                t = ++resume;
            } else {
                return false;
            }
        }
        while (p < pattern.length() && pattern.charAt(p) == '*') {
            p++;
        }
        return p == pattern.length();
    }
}
