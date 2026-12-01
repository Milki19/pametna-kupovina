package rs.pametnakupovina.backend.shoppinglist;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;
import rs.pametnakupovina.backend.matching.ProductNameNormalizer;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The plan's name rules read by Java say what PostgreSQL's {@code ~} says,
 * for every rule the database holds (kinds, their aliases, product types),
 * the expressions of list lines and the plan's own, over names that try
 * the edges: words at the start and end, letters with marks, numbers,
 * sizes, a word inside another.
 */
@SpringBootTest
@Testcontainers
class PgRegexTest {

    @Container
    @ServiceConnection
    static final PostgreSQLContainer POSTGRES =
            new PostgreSQLContainer(
                    DockerImageName
                            .parse("ghcr.io/baosystems/postgis:16-3.5")
                            .asCompatibleSubstituteFor("postgres")
            )
                    .withDatabaseName("pametna_kupovina_test")
                    .withUsername("test")
                    .withPassword("test");

    private static final List<String> RAW_NAMES = List.of(
            "MLEKO 2,8% MM 1L", "Mleko sveže 3,2% 1l Imlek", "JOGURT 1,5L", "kisela voda 1,5l knjaz",
            "Mineralna voda ROSA 0,5L", "ŠEĆER KRISTAL 1KG", "Secer u prahu 500g", "BANANA", "BANANE KG",
            "Jabuka gloster", "JABUKA CRVENA 2KG", "MANGO KOMAD", "AVOKADO KOM", "Paradajz", "PARADAJZ MIKS 500G",
            "ĆEVAPI SA PULTA", "Pašteta Patelina losos 100g", "LOSOS DIMLJENI 100G", "KAKAO PRAH 100g",
            "KROASAN MONSTER KAKAO", "Hrana za mačke losos 85g", "Vafel proiz. kakao", "baget sa semenkama",
            "SEMENKE SUNCOKRETA", "Toalet papir 10/1", "TOALET PAPIR 3SL 8/1 ROLE", "Papirni ubrus 2/1",
            "Kafa mlevena 200g", "Nespresso kapsule 10 kom", "COCA COLA ZERO 1,5L", "Coca cola 2l", "PEPSI",
            "Sir feta 200g", "FETA SIR", "Kajmak 250g", "Puter 250g", "MASLAC 125G", "Sosiske pileće",
            "Sos paradajz", "Grill mix vrat kare slanina", "SVINJSKI VRAT", "Jaja L 10/1", "JAJA M 30 KOM",
            "Pivo Jelen 0,5l limenka", "PIVO 6X0,5L", "Vlažne maramice baby 72", "MARAMICE VLAŽNE BABY",
            "Deterdžent 4,5kg", "Tablete za sudove 50 kom", "Limun", "limun 3 kom", "Hleb beli 500g",
            "hleb_integralni", "Sok od pomorandže 1L", "Ulje suncokretovo 1l", "Ulje kominovo", "Rinfuz pirinač",
            "ORAH CCA 200G", "Brašno T-400 1kg", "Pečurke šampinjoni 250g", "Kafa 16 g x 13", "PUTER 82% 250 G",
            "Mleko za decu 1l", "Light jogurt", "lajt majonez", "Polumasni sir", "Kids sok", "Zajecarsko pivo",
            "ZAJEČARSKO 0,5", "Đumbir", "džem od šljiva", "Žvake", "123", "a", "x 1 kom", "Voće miks 1kg");

    private static final List<String> LINES = List.of(
            "mleko", "mleko 3,2%", "feta sir", "kisela voda", "losos", "kakao", "semenke", "toalet papir",
            "vlažne maramice", "kafa 200 g", "coca cola zero", "pivo jelen", "jaja 10", "limun 3", "puter",
            "sok od pomorandže", "hleb integralni", "pečurke", "kajmak", "tablete za sudove", "sos",
            "hrana za mačke", "ulje", "brašno t-400", "jogurt 1,5l");

    @Autowired
    private JdbcClient jdbcClient;

    @Test
    void javaReadsTheRulesAsTheDatabaseDoes() {
        ProductNameNormalizer normalizer = new ProductNameNormalizer();
        List<String> names = new ArrayList<>();
        for (String raw : RAW_NAMES) {
            names.add(normalizer.normalize(raw));
            names.add(raw);
        }
        Set<String> patterns = new LinkedHashSet<>(jdbcClient.sql("""
                        SELECT pattern FROM (
                            SELECT required_name_pattern AS pattern FROM app.shopping_intent_alias
                            UNION SELECT uncommon_name_pattern FROM app.shopping_intent_alias
                            UNION SELECT include_pattern FROM app.product_type_rule
                            UNION SELECT exclude_pattern FROM app.product_type_rule
                        ) AS every WHERE pattern IS NOT NULL
                        """).query(String.class).list());
        assertThat(patterns).hasSizeGreaterThan(20);
        for (String line : LINES) {
            addIfAny(patterns, WantedWords.pattern(line, null, normalizer));
            addIfAny(patterns, WantedWords.pattern(line, line.split(" ")[0], normalizer));
            String pattern = WantedWords.pattern(line, null, normalizer);
            if (pattern != null) {
                addIfAny(patterns, WantedWords.hint(pattern));
                if (pattern.startsWith(WantedWords.HEAD)) {
                    patterns.add(pattern.replace("([^ ]+ ){0,2}", ""));
                }
            }
        }
        patterns.addAll(List.of(
                "\\m(kom|komad)\\M",
                "\\m(kom|komad|komada|komadi|korpica|korpice|veza|vezica|saksija|glavica)\\M",
                "\\m[0-9]+ (g|gr|grama|kg|kgr|ml|l|caps|kaps|gx)\\M",
                "^maxi (pijaca|pekara|mesara|ribarnica|pakovano)( |$)"));

        List<String> askedPatterns = new ArrayList<>();
        List<String> askedNames = new ArrayList<>();
        for (String pattern : patterns) {
            for (String name : names) {
                askedPatterns.add(pattern);
                askedNames.add(name);
            }
        }
        List<Map<String, Object>> rows = jdbcClient.sql("""
                        SELECT asked.pattern, asked.name, asked.name ~ asked.pattern AS sensitive,
                               asked.name ~* asked.pattern AS insensitive
                        FROM UNNEST(CAST(:patterns AS TEXT[]), CAST(:names AS TEXT[])) AS asked(pattern, name)
                        """)
                .param("patterns", askedPatterns.toArray(String[]::new))
                .param("names", askedNames.toArray(String[]::new))
                .query().listOfRows();
        List<String> different = new ArrayList<>();
        int matched = 0;
        for (Map<String, Object> row : rows) {
            String pattern = (String) row.get("pattern");
            String name = (String) row.get("name");
            boolean sensitive = (Boolean) row.get("sensitive");
            if (sensitive) {
                matched++;
            }
            if (!PgRegex.matches(name, pattern).equals(sensitive)
                    || !PgRegex.matchesIgnoringCase(name, pattern).equals(row.get("insensitive"))) {
                different.add(name + " ~ " + pattern + " is " + sensitive);
            }
        }
        assertThat(matched).as("pairs that match").isGreaterThan(100);
        assertThat(different).as("of %d pairs", rows.size()).isEmpty();

        // SUBSTRING(... FROM ...): "10/1" is ten rolls (V126).
        String count = "(?:^|\\D)(\\d{1,3}) ?/ ?1(?:\\D|$)";
        for (String name : names) {
            String inDatabase = jdbcClient.sql("SELECT SUBSTRING(CAST(:name AS TEXT) FROM CAST(:pattern AS TEXT))")
                    .param("name", name).param("pattern", count).query(String.class).optional().orElse(null);
            assertThat(PgRegex.firstGroup(name, count)).as(name).isEqualTo(inDatabase);
        }
    }

    private static void addIfAny(Set<String> patterns, String pattern) {
        if (pattern != null) {
            patterns.add(pattern);
        }
    }
}
