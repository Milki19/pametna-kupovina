package rs.pametnakupovina.backend.receipt;

import org.springframework.http.MediaType;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Stavka sa računa se uparuje sa katalogom samo pri skeniranju. Ono što tada
 * nije bilo sigurno ostaje bez proizvoda, iako ga današnji katalog možda
 * zna. Ovo ponovo upari samo takve stavke, po nazivu sa kase koji je već
 * sačuvan, istim pravilom kao pri skeniranju (samo sigurno poklapanje).
 *
 * <p>Bez {@code apply=true} samo broji i ništa ne menja. Odgovor su samo
 * brojevi, bez naziva i naloga.
 */
@RestController
public class ReceiptRematch {

    private final JdbcClient jdbcClient;
    private final ReceiptItemMatcher itemMatcher;

    public ReceiptRematch(JdbcClient jdbcClient, ReceiptItemMatcher itemMatcher) {
        this.jdbcClient = jdbcClient;
        this.itemMatcher = itemMatcher;
    }

    @Transactional
    @PostMapping(path = "/api/v1/imports/receipts/rematch", produces = MediaType.APPLICATION_JSON_VALUE)
    public Result rematch(@RequestParam(name = "apply", defaultValue = "false") boolean apply) {
        List<String> names = jdbcClient.sql("""
                        SELECT DISTINCT name
                        FROM app.receipt_item
                        WHERE product_family_id IS NULL
                        """)
                .query(String.class)
                .list();

        // Isti naziv sa kase je ista odluka, ma na koliko računa stoji.
        Map<String, Long> found = new HashMap<>();
        for (String name : names) {
            Optional<Long> family = itemMatcher.productFamilyFor(name);
            family.ifPresent(id -> found.put(name, id));
        }

        int items = count("SELECT COUNT(*) FROM app.receipt_item WHERE product_family_id IS NULL");
        int matchedItems = 0;
        int changed = 0;
        for (Map.Entry<String, Long> entry : found.entrySet()) {
            matchedItems += jdbcClient.sql("""
                            SELECT COUNT(*)
                            FROM app.receipt_item
                            WHERE product_family_id IS NULL AND name = :name
                            """)
                    .param("name", entry.getKey())
                    .query(Integer.class)
                    .single();
            if (apply) {
                changed += jdbcClient.sql("""
                                UPDATE app.receipt_item
                                   SET product_family_id = :familyId
                                 WHERE product_family_id IS NULL AND name = :name
                                """)
                        .param("familyId", entry.getValue())
                        .param("name", entry.getKey())
                        .update();
            }
        }
        return new Result(
                count("SELECT COUNT(*) FROM app.receipt_item"),
                items,
                names.size(),
                found.size(),
                matchedItems,
                changed,
                apply
        );
    }

    private int count(String sql) {
        return jdbcClient.sql(sql).query(Integer.class).single();
    }

    /**
     * @param allItems          sve stavke sa računa
     * @param withoutProduct    stavke bez proizvoda pre ovoga
     * @param namesWithout      različiti nazivi sa kase među njima
     * @param namesMatched      nazivi koje današnji katalog sigurno zna
     * @param itemsMatched      stavke sa tim nazivima
     * @param itemsChanged      upisano (0 bez apply)
     */
    public record Result(
            int allItems,
            int withoutProduct,
            int namesWithout,
            int namesMatched,
            int itemsMatched,
            int itemsChanged,
            boolean applied
    ) {
    }
}
