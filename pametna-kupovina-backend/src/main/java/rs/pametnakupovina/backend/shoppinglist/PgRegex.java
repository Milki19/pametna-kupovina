package rs.pametnakupovina.backend.shoppinglist;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * A pattern of the plan's rules, written for PostgreSQL's {@code ~} (ARE),
 * read by Java the same way, for the plan worked out in memory (arhitektura,
 * faza 3). The rules use few things Java reads otherwise: {@code \m} and
 * {@code \M}, the start and the end of a word, where a word is letters,
 * digits and {@code _} in any script, as in a UTF-8 database. The rest
 * (groups, look-ahead and look-behind, classes, quantifiers) reads the same.
 * Only whether a pattern matches is asked, and the first group of a match,
 * as {@code SUBSTRING(... FROM ...)} gives it.
 */
final class PgRegex {

    private static final String WORD = "[\\p{L}\\p{N}_]";
    private static final String WORD_START = "(?<!" + WORD + ")(?=" + WORD + ")";
    private static final String WORD_END = "(?<=" + WORD + ")(?!" + WORD + ")";

    private static final Map<String, Pattern> SENSITIVE = new ConcurrentHashMap<>();
    private static final Map<String, Pattern> INSENSITIVE = new ConcurrentHashMap<>();

    private PgRegex() {
    }

    /** {@code text ~ pattern}: null when either is null, as in SQL. */
    static Boolean matches(String text, String pattern) {
        if (text == null || pattern == null) {
            return null;
        }
        return compiled(pattern, false).matcher(text).find();
    }

    /** {@code text ~* pattern}. */
    static Boolean matchesIgnoringCase(String text, String pattern) {
        if (text == null || pattern == null) {
            return null;
        }
        return compiled(pattern, true).matcher(text).find();
    }

    /** {@code SUBSTRING(text FROM pattern)}: the first group of the first match, or null. */
    static String firstGroup(String text, String pattern) {
        if (text == null || pattern == null) {
            return null;
        }
        Matcher matcher = compiled(pattern, false).matcher(text);
        if (!matcher.find()) {
            return null;
        }
        return matcher.groupCount() >= 1 ? matcher.group(1) : matcher.group();
    }

    static Pattern compiled(String pattern, boolean ignoringCase) {
        Map<String, Pattern> cache = ignoringCase ? INSENSITIVE : SENSITIVE;
        Pattern known = cache.get(pattern);
        if (known != null) {
            return known;
        }
        int flags = ignoringCase ? Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE : 0;
        Pattern made = Pattern.compile(toJava(pattern), flags);
        if (cache.size() < 20_000) {
            cache.put(pattern, made);
        }
        return made;
    }

    /** The same pattern in Java's words. */
    static String toJava(String pattern) {
        StringBuilder java = new StringBuilder(pattern.length() + 32);
        boolean inClass = false;
        for (int index = 0; index < pattern.length(); index++) {
            char c = pattern.charAt(index);
            if (c == '\\' && index + 1 < pattern.length()) {
                char next = pattern.charAt(++index);
                if (!inClass && next == 'm') {
                    java.append(WORD_START);
                } else if (!inClass && next == 'M') {
                    java.append(WORD_END);
                } else if (!inClass && next == 'y') {
                    java.append("(?:").append(WORD_START).append('|').append(WORD_END).append(')');
                } else if (!inClass && next == 'Y') {
                    java.append("(?!").append(WORD_START).append('|').append(WORD_END).append(')');
                } else if (next == 'w') {
                    java.append(inClass ? "\\p{L}\\p{N}_" : WORD);
                } else if (next == 'W') {
                    java.append(inClass ? "\\W" : "[^\\p{L}\\p{N}_]");
                } else if (next == 'd') {
                    java.append(inClass ? "\\p{Nd}" : "\\p{Nd}");
                } else if (next == 'D') {
                    java.append(inClass ? "\\P{Nd}" : "\\P{Nd}");
                } else {
                    java.append('\\').append(next);
                }
                continue;
            }
            if (inClass) {
                if (c == ']' && !(java.charAt(java.length() - 1) == '[')
                        && !(java.length() >= 2 && java.charAt(java.length() - 1) == '^'
                             && java.charAt(java.length() - 2) == '[')) {
                    inClass = false;
                } else if (c == '[' && index + 1 < pattern.length() && pattern.charAt(index + 1) == ':') {
                    int close = pattern.indexOf(":]", index + 2);
                    if (close > 0) {
                        java.append(posixClass(pattern.substring(index + 2, close)));
                        index = close + 1;
                        continue;
                    }
                } else if (c == '[' || c == '&') {
                    // Java reads these inside a class; ARE takes them as themselves.
                    java.append('\\');
                }
                java.append(c);
                continue;
            }
            if (c == '[') {
                inClass = true;
            }
            java.append(c);
        }
        return java.toString();
    }

    private static String posixClass(String name) {
        return switch (name) {
            case "alnum" -> "\\p{L}\\p{N}";
            case "alpha" -> "\\p{L}";
            case "digit" -> "\\p{Nd}";
            case "space" -> "\\s";
            case "upper" -> "\\p{Lu}";
            case "lower" -> "\\p{Ll}";
            case "punct" -> "\\p{P}";
            default -> throw new IllegalArgumentException("A class the plan does not read: " + name);
        };
    }
}
