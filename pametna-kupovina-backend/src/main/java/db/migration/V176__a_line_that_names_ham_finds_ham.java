package db.migration;

import org.flywaydb.core.api.migration.BaseJavaMigration;
import org.flywaydb.core.api.migration.Context;
import rs.pametnakupovina.backend.matching.ProductNameNormalizer;
import rs.pametnakupovina.backend.matching.SerbianWordForms;
import rs.pametnakupovina.backend.shoppinglist.WantedWords;

import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.stream.Collectors;

/**
 * A line without a kind rules out names that are something else ("salama",
 * "šunka", "morska" …) unless it asks for that word itself. The word asked
 * for was looked for as written in the line's terms, which hold a long word
 * by its stem, so "šunka" ruled out every ham and the plan had no price for
 * it (test 11.12.2026). New lines read it by the stem too (WantedWords); the
 * kept lines lose from that list the words they ask for, and nothing else
 * of their expression changes.
 */
public class V176__a_line_that_names_ham_finds_ham extends BaseJavaMigration {

    private static final String OPEN = "(?!.*\\m(";
    private static final String CLOSE = ")\\M)";

    private record Row(long id, String pattern, String hint) {
    }

    @Override
    public void migrate(Context context) throws Exception {
        ProductNameNormalizer normalizer = new ProductNameNormalizer();
        List<Row> changed = new ArrayList<>();
        try (PreparedStatement select = context.getConnection().prepareStatement("""
                SELECT id, flexible_category, wanted_name_pattern
                FROM app.shopping_list_item
                WHERE matching_rule = 'FLEXIBLE_CATEGORY'
                  AND shopping_intent_id IS NULL
                  AND flexible_category IS NOT NULL
                  AND STRPOS(wanted_name_pattern, '(?!.*\\m(') > 0
                """);
             ResultSet rows = select.executeQuery()) {
            while (rows.next()) {
                String fixed = withoutAskedWords(rows.getString(3), rows.getString(2), normalizer);
                if (fixed != null) {
                    changed.add(new Row(rows.getLong(1), fixed, WantedWords.hint(fixed)));
                }
            }
        }
        try (PreparedStatement update = context.getConnection().prepareStatement("""
                UPDATE app.shopping_list_item
                SET wanted_name_pattern = ?, wanted_name_hint = ?
                WHERE id = ?
                """)) {
            for (Row row : changed) {
                update.setString(1, row.pattern());
                update.setString(2, row.hint());
                update.setLong(3, row.id());
                update.addBatch();
            }
            update.executeBatch();
        }
    }

    /** The expression without the ruled-out words the line names, or null when none is. */
    static String withoutAskedWords(String pattern, String category, ProductNameNormalizer normalizer) {
        int start = pattern.indexOf(OPEN);
        int end = start < 0 ? -1 : pattern.indexOf(CLOSE, start);
        if (end < 0) {
            return null;
        }
        List<String> stems = Arrays.stream(normalizer.normalize(category).split(" "))
                .filter(word -> !word.isBlank())
                .map(SerbianWordForms::stem)
                .filter(stem -> stem.length() >= 4)
                .toList();
        List<String> words = List.of(pattern.substring(start + OPEN.length(), end).split("\\|"));
        List<String> kept = words.stream()
                .filter(word -> {
                    String stem = SerbianWordForms.stem(word.replace("[a-z]*", ""));
                    return stem.length() < 4 || !stems.contains(stem);
                })
                .collect(Collectors.toList());
        if (kept.size() == words.size()) {
            return null;
        }
        String rest = pattern.substring(end + CLOSE.length());
        return pattern.substring(0, start)
                + (kept.isEmpty() ? "" : OPEN + String.join("|", kept) + CLOSE)
                + rest;
    }
}
