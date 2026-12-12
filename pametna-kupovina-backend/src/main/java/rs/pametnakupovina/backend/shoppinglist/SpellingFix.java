package rs.pametnakupovina.backend.shoppinglist;

import rs.pametnakupovina.backend.matching.SerbianTextTransliterator;
import rs.pametnakupovina.backend.matching.SerbianWordForms;

import java.util.Optional;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * One letter off a word of the dictionary: "mlko" is "mleko", "jogrt"
 * "jogurt". Only where the line found nothing else, only words of four
 * letters or more that start with the same letter, and only when one word of
 * the dictionary is that close: "mlko" was one product nobody sells and left
 * the plan (provera spiska 11.12.2026).
 */
final class SpellingFix {

    private static final int SHORTEST = 4;
    private static final Pattern LETTERS = Pattern.compile("\\p{L}+");

    private SpellingFix() {
    }

    /** The line with its misspelled words written as the dictionary has them, or empty. */
    static Optional<String> fix(String written, Set<String> words) {
        if (written == null || words.isEmpty()) {
            return Optional.empty();
        }
        Matcher letters = LETTERS.matcher(written);
        StringBuilder out = new StringBuilder(written.length());
        int last = 0;
        boolean changed = false;
        while (letters.find()) {
            String word = SerbianTextTransliterator.toLatinAsciiLowercase(letters.group());
            String fixed = word.length() < SHORTEST || words.contains(word) ? null : closest(word, words);
            out.append(written, last, letters.start());
            out.append(fixed == null ? letters.group() : fixed);
            changed |= fixed != null;
            last = letters.end();
        }
        out.append(written.substring(last));
        return changed ? Optional.of(out.toString()) : Optional.empty();
    }

    private static String closest(String word, Set<String> words) {
        java.util.List<String> close = new java.util.ArrayList<>();
        for (String candidate : words) {
            if (candidate.length() < SHORTEST
                    || candidate.charAt(0) != word.charAt(0)
                    || Math.abs(candidate.length() - word.length()) > 1
                    || !oneEditApart(word, candidate)) {
                continue;
            }
            close.add(candidate);
        }
        if (close.size() == 1) {
            return close.getFirst();
        }
        // "mesa" is one letter off "meso" and "meda" (V178), but a form of
        // "meso" only: the word that shares its stem is the one meant.
        String stem = SerbianWordForms.stem(word);
        java.util.List<String> sameStem = close.stream()
                .filter(candidate -> SerbianWordForms.stem(candidate).equals(stem))
                .toList();
        return sameStem.size() == 1 ? sameStem.getFirst() : null;
    }

    /** One letter added, dropped, changed, or two side by side swapped. */
    static boolean oneEditApart(String a, String b) {
        if (a.equals(b)) {
            return false;
        }
        if (a.length() == b.length()) {
            int first = -1;
            int differences = 0;
            for (int i = 0; i < a.length(); i++) {
                if (a.charAt(i) != b.charAt(i)) {
                    if (differences++ == 0) {
                        first = i;
                    }
                }
            }
            if (differences == 1) {
                return true;
            }
            return differences == 2 && first + 1 < a.length()
                    && a.charAt(first) == b.charAt(first + 1)
                    && a.charAt(first + 1) == b.charAt(first)
                    && a.substring(first + 2).equals(b.substring(first + 2));
        }
        String longer = a.length() > b.length() ? a : b;
        String shorter = a.length() > b.length() ? b : a;
        int i = 0;
        while (i < shorter.length() && shorter.charAt(i) == longer.charAt(i)) {
            i++;
        }
        return shorter.substring(i).equals(longer.substring(i + 1));
    }
}
