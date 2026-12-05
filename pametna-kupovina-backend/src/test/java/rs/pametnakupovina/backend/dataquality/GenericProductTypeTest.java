package rs.pametnakupovina.backend.dataquality;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.web.server.ResponseStatusException;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;
import rs.pametnakupovina.backend.priceimport.PriceImportService;
import rs.pametnakupovina.backend.product.ProductCatalogMaintenanceService;
import rs.pametnakupovina.backend.shoppinglist.AddShoppingListItemRequest;
import rs.pametnakupovina.backend.shoppinglist.CreateShoppingListRequest;
import rs.pametnakupovina.backend.shoppinglist.FlexibleItemConstraints;
import rs.pametnakupovina.backend.shoppinglist.ShoppingItemRule;
import rs.pametnakupovina.backend.shoppinglist.ShoppingListService;
import rs.pametnakupovina.backend.shoppinglist.StoreItemOffer;
import rs.pametnakupovina.backend.shoppinglist.StoreShoppingOfferRepository;
import rs.pametnakupovina.backend.TestCallers;

import java.io.IOException;
import java.io.OutputStream;
import java.math.BigDecimal;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.util.List;
import java.util.concurrent.Executors;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Everyday words on a list find the right products: a product gets such a type
 * when its name and the chain's category agree. "meso" is fresh meat, not
 * salami, and not trotters either; "voće" is fruit and "povrće" vegetables;
 * "riba" is fresh fish, while "tunjevina" and "sardine" are cans. Frozen meat
 * and fish count only where a shop has no fresh, and never for "sveže meso"
 * or "sveža riba". Galettes with sea salt, cat food with salmon, dog pâté,
 * sauerkraut, fish sticks and burek get none of them. A type removed on the
 * admin page stays removed after the next catalogue refresh, and nothing
 * waits for a decision that is already made.
 */
@SpringBootTest(properties = {
        "price-import.http.request-timeout-seconds=5",
        "price-import.minimum-snapshot-date="
})
@Testcontainers
class GenericProductTypeTest {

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

    private static final String HEADER = "KATEGORIJA;NAZIV KATEGORIJE;"
            + "Naziv proizvoda;Robna marka;Barkod proizvoda;Jedinica mere;"
            + "Naziv trgovca - formata*;Redovna cena;Snižena cena;"
            + "Datum cenovnika;Cena po jedinici mere;Datum početka sniženja;"
            + "Datum kraja sniženja;Stopa PDV\n";

    private static final String SALT = "SO KUHINJSKA 1KG SOPRODUKT";
    private static final String GALETTES = "KUKURUZNE GALETE MORSKA SO 130G";
    private static final String PADS = "ULOŠCI DNEVNI SO SLIM 32/1";
    private static final String CANNED_TUNA = "TUNJEVINA KOMADI U ULJU 160G BARBA";
    private static final String SEA_BREAM = "ORADA SVEŽA 400/600";
    private static final String CAT_FOOD = "SHEBA KESICA LOSOS SOS 85G";
    private static final String SALAMI = "SALAMA BUDIMSKA 100G ZLATIBORAC";
    private static final String DOG_PATE = "PASTETA ZA PSE 300G";
    private static final String BEEF = "JUNEĆI BUT BEZ KOSTI 1KG";
    private static final String TROTTERS = "SVINJSKE NOGICE SVEŽE 1KG";
    private static final String APPLE = "JABUKA GLOSTER";
    private static final String CARROT = "ŠARGAREPA 1KG";
    private static final String SAUERKRAUT = "KUPUS KISELI RIBANAC 500G";
    private static final String FROZEN_HAKE = "OSLIĆ FILET 400G FRIKOM";
    private static final String FISH_STICKS = "RIBLJI ŠTAPIĆI PANIRANI 250G FROZY";
    private static final String FROZEN_CHICKEN = "ZAMRZNUTI PILEĆI FILE 1KG";
    private static final String MEAT_BUREK = "BUREK MESO 600G";
    private static final String ONLY_FROZEN_HAKE = "OSLIĆ HEK 800G LAMARGO";
    private static final String ONLY_FROZEN_BEEF = "ZAM. JUNEĆI BIFTEK VAKUUM 1KG";
    private static final String CAT_TREAT = "DREAMIES SIR 60G";
    private static final String CAT_POUCH = "KITEKAT EX LOSOS KESA 85G";
    private static final String DOG_KIBBLE = "FRISKIES GR ZA PSE JUNIOR 500G";
    private static final String BABY_PUREE = "JUVITANA KAS.128GR BRESKVA";
    private static final String SCOURING_POWDER = "HIPP GRAND 600G PANONIJA";
    private static final String ENERGY_SOFTENER = "OMEKŠIVAČ AURA ENERGY 1.4L";
    private static final String FELIX_WINE = "VINO BELO FELIX SOLIS 0.75L";

    private static final LocalDate PRICE_DAY = LocalDate.of(2026, 9, 13);

    private static String row(String code, String category, String name, String barcode, String price) {
        return code + ";" + category + ";" + name + ";Testna;" + barcode + ";KOM;Test format;"
                + price + ";;13-09-2026;" + price + ";;;20\n";
    }

    private static HttpServer csvServer;

    @Autowired
    private TestCallers callers;

    @Autowired
    private PriceImportService priceImportService;

    @Autowired
    private ProductCatalogMaintenanceService catalogMaintenanceService;

    @Autowired
    private ProductReviewService reviewService;

    @Autowired
    private ShoppingListService shoppingListService;

    @Autowired
    private StoreShoppingOfferRepository offerRepository;

    @Autowired
    private JdbcClient jdbcClient;

    @BeforeAll
    static void startCsvServer() throws IOException {
        String csv = HEADER
                + row("18", "So i začini", SALT, "8600000001011", "59,99")
                + row("18", "So i začini", GALETTES, "8600000001028", "129,99")
                + row("21", "Lična higijena i kozmetika", PADS, "8600000001097", "299,99")
                + row("9", "Sveža i prerađena riba", CANNED_TUNA, "8600000001035", "189,99")
                + row("9", "Sveža i prerađena riba", SEA_BREAM, "8600000001103", "699,99")
                + row("25", "Hrana za kućne ljubimce", CAT_FOOD, "8600000001042", "79,99")
                + row("8", "Sveže i prerađeno meso", SALAMI, "8600000001059", "149,99")
                + row("25", "Hrana za kućne ljubimce", DOG_PATE, "8600000001066", "199,99")
                + row("8", "Sveže i prerađeno meso", BEEF, "8600000001110", "899,99")
                + row("8", "Sveže i prerađeno meso", TROTTERS, "8600000001127", "199,99")
                + row("3", "Sveže voće i povrće", APPLE, "8600000001073", "119,99")
                + row("3", "Sveže voće i povrće", CARROT, "8600000001134", "69,99")
                + row("3", "Sveže voće i povrće", SAUERKRAUT, "8600000001080", "139,99")
                + row("7", "Smrznuti proizvodi", FROZEN_HAKE, "8600000001141", "449,99")
                + row("7", "Smrznuti proizvodi", FISH_STICKS, "8600000001158", "299,99")
                + row("7", "Smrznuti proizvodi", FROZEN_CHICKEN, "8600000001165", "599,99")
                + row("7", "Smrznuti proizvodi", MEAT_BUREK, "8600000001172", "349,99")
                + row("25", "Hrana za kućne ljubimce", CAT_TREAT, "8600000001202", "149,99")
                + row("25", "Hrana za kućne ljubimce", CAT_POUCH, "8600000001219", "69,99")
                + row("25", "Hrana za kućne ljubimce", DOG_KIBBLE, "8600000001226", "299,99")
                + row("22", "Hrana za bebe", BABY_PUREE, "8600000001233", "99,99")
                + row("19", "Kućna hemija", SCOURING_POWDER, "8600000001240", "159,99")
                + row("19", "Kućna hemija", ENERGY_SOFTENER, "8600000001257", "349,99")
                + row("24", "Alkoholna pića", FELIX_WINE, "8600000001264", "599,99");
        // A shop that sells meat and fish only frozen.
        String frozenOnly = HEADER
                + row("7", "Smrznuti proizvodi", ONLY_FROZEN_HAKE, "8600000001189", "699,99")
                + row("7", "Smrznuti proizvodi", ONLY_FROZEN_BEEF, "8600000001196", "1499,99");
        csvServer = HttpServer.create(new InetSocketAddress(0), 0);
        serve("/generic.csv", csv);
        serve("/frozen.csv", frozenOnly);
        csvServer.setExecutor(Executors.newSingleThreadExecutor(Thread.ofPlatform().daemon().factory()));
        csvServer.start();
    }

    private static void serve(String path, String csv) {
        csvServer.createContext(path, exchange -> {
            byte[] body = csv.getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, body.length);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(body);
            }
        });
    }

    @AfterAll
    static void stopCsvServer() {
        if (csvServer != null) {
            csvServer.stop(0);
        }
    }

    private String typeOf(String productName) {
        return jdbcClient.sql("""
                        SELECT type.code
                        FROM app.retailer_product AS product
                        LEFT JOIN app.retailer_product_type AS assignment
                          ON assignment.retailer_product_id = product.id
                        LEFT JOIN app.product_type AS type
                          ON type.id = assignment.product_type_id
                        WHERE product.name = ?
                        """)
                .param(productName)
                .query(String.class)
                .optional()
                .orElse(null);
    }

    private long productId(String productName) {
        return jdbcClient.sql("SELECT id FROM app.retailer_product WHERE name = ?")
                .param(productName)
                .query(Long.class)
                .single();
    }

    private String chosenFor(String word, long listId, long shop) {
        shoppingListService.addItem(listId, callers.account("generic"), new AddShoppingListItemRequest(
                word, word, null, BigDecimal.ONE, ShoppingItemRule.FLEXIBLE_CATEGORY,
                new FlexibleItemConstraints(word, null, null, null, null)));
        return offerRepository.findPriceListOffers(listId, List.of(shop), PRICE_DAY)
                .stream()
                .filter(offer -> offer.requestedName().equals(word))
                .filter(StoreItemOffer::available)
                .map(StoreItemOffer::productName)
                .findFirst()
                .orElse(null);
    }

    private long importChain(String code, String path) {
        long retailerId = jdbcClient.sql("""
                        INSERT INTO app.retailer (code, name, dataset_url)
                        VALUES (?, ?, ?)
                        RETURNING id
                        """)
                .param(code)
                .param(code)
                .param("http://127.0.0.1:" + csvServer.getAddress().getPort() + path)
                .query(Long.class)
                .single();
        assertThat(priceImportService.importPrices(code).status()).isEqualTo("SUCCEEDED");
        return retailerId;
    }

    private long shopOf(long retailerId, String code) {
        long formatId = jdbcClient.sql("""
                        INSERT INTO app.store_format (retailer_id, code, name)
                        VALUES (?, 'TEST', 'Test format')
                        RETURNING id
                        """)
                .param(retailerId)
                .query(Long.class)
                .single();
        return jdbcClient.sql("""
                        INSERT INTO app.store (retailer_id, store_format_id, external_code, name, address, city, active)
                        VALUES (?, ?, ?, ?, 'Test adresa', 'Beograd', TRUE)
                        RETURNING id
                        """)
                .param(retailerId)
                .param(formatId)
                .param(code + "-1")
                .param(code + " objekat")
                .query(Long.class)
                .single();
    }

    @Test
    void everydayWordsFindFreshAndCannedFoodAndARemovedTypeStaysRemoved() {
        long retailerId = importChain("GENERIC", "/generic.csv");

        assertThat(typeOf(SALT)).isEqualTo("SALT");
        assertThat(typeOf(CANNED_TUNA)).isEqualTo("CANNED_FISH");
        assertThat(typeOf(SEA_BREAM)).isEqualTo("FISH");
        assertThat(typeOf(BEEF)).isEqualTo("MEAT");
        assertThat(typeOf(TROTTERS)).isEqualTo("MEAT");
        assertThat(typeOf(APPLE)).isEqualTo("FRUIT");
        assertThat(typeOf(CARROT)).isEqualTo("VEGETABLE");
        assertThat(typeOf(GALETTES)).isNull();
        assertThat(typeOf(PADS)).isNull();
        // Since V144 pet food is its own kind, never fish or meat.
        assertThat(typeOf(CAT_FOOD)).isEqualTo("CAT_FOOD");
        assertThat(typeOf(SALAMI)).isNull();
        assertThat(typeOf(DOG_PATE)).isEqualTo("DOG_FOOD");
        assertThat(typeOf(SAUERKRAUT)).isNull();
        assertThat(typeOf(FROZEN_HAKE)).isEqualTo("FROZEN_FISH");
        assertThat(typeOf(FROZEN_CHICKEN)).isEqualTo("FROZEN_MEAT");
        assertThat(typeOf(FISH_STICKS)).isNull();
        assertThat(typeOf(MEAT_BUREK)).isNull();
        // Since V153 a kind stays in the department the price list names:
        // a cheese treat for cats is cat food, a Vim called "Hipp" is no baby
        // food, and a department of one kind is enough for that kind.
        assertThat(typeOf(CAT_TREAT)).isEqualTo("CAT_FOOD");
        assertThat(typeOf(CAT_POUCH)).isEqualTo("CAT_FOOD");
        assertThat(typeOf(DOG_KIBBLE)).isEqualTo("DOG_FOOD");
        assertThat(typeOf(BABY_PUREE)).isEqualTo("BABY_FOOD");
        assertThat(typeOf(SCOURING_POWDER)).isNull();
        assertThat(typeOf(ENERGY_SOFTENER)).isNull();
        assertThat(typeOf(FELIX_WINE)).isNotEqualTo("CAT_FOOD");

        long shop = shopOf(retailerId, "GENERIC");
        long list = shoppingListService.create(new CreateShoppingListRequest("Opšte reči"), callers.account("generic")).id();

        assertThat(chosenFor("so", list, shop)).isEqualTo(SALT);
        // Fresh beef, not the cheaper salami or trotters.
        assertThat(chosenFor("meso", list, shop)).isEqualTo(BEEF);
        assertThat(chosenFor("voće", list, shop)).isEqualTo(APPLE);
        assertThat(chosenFor("povrće", list, shop)).isEqualTo(CARROT);
        assertThat(chosenFor("jabuke", list, shop)).isEqualTo(APPLE);
        assertThat(chosenFor("šargarepa", list, shop)).isEqualTo(CARROT);
        assertThat(chosenFor("riba", list, shop)).isEqualTo(SEA_BREAM);
        assertThat(chosenFor("sveža riba", list, shop)).isEqualTo(SEA_BREAM);
        assertThat(chosenFor("tunjevina", list, shop)).isEqualTo(CANNED_TUNA);

        // Fresh first, even where frozen is cheaper; frozen where a shop has
        // no fresh, unless the list says fresh.
        long frozenShop = shopOf(importChain("FROZEN", "/frozen.csv"), "FROZEN");
        long frozenList = shoppingListService.create(new CreateShoppingListRequest("Samo smrznuto"), callers.account("generic")).id();
        assertThat(typeOf(ONLY_FROZEN_BEEF)).isEqualTo("FROZEN_MEAT");
        assertThat(chosenFor("meso", frozenList, frozenShop)).isEqualTo(ONLY_FROZEN_BEEF);
        assertThat(chosenFor("riba", frozenList, frozenShop)).isEqualTo(ONLY_FROZEN_HAKE);
        assertThat(chosenFor("sveže meso", frozenList, frozenShop)).isNull();
        assertThat(chosenFor("sveža riba", frozenList, frozenShop)).isNull();

        // The owner removes the canned fish type from the tuna on the admin page.
        assertThat(reviewService.reviewTypeAssignments("CANNED_FISH", "tunjevina", 10))
                .extracting(ProductTypeAssignmentReview::productName)
                .containsExactly(CANNED_TUNA);
        long tuna = productId(CANNED_TUNA);
        assertThat(reviewService.rejectTypeAssignment(tuna, new ProductTypeRejectionRequest("canned_fish")).message())
                .contains("Uklonjeno");
        assertThat(typeOf(CANNED_TUNA)).isNull();
        assertThatThrownBy(() -> reviewService.rejectTypeAssignment(tuna, new ProductTypeRejectionRequest("CANNED_FISH")))
                .isInstanceOf(ResponseStatusException.class);

        catalogMaintenanceService.refreshAll();
        assertThat(typeOf(CANNED_TUNA)).isNull();
        assertThat(typeOf(SALT)).isEqualTo("SALT");
        assertThat(typeOf(BEEF)).isEqualTo("MEAT");
        assertThat(typeOf(FROZEN_HAKE)).isEqualTo("FROZEN_FISH");
        assertThat(typeOf(FROZEN_CHICKEN)).isEqualTo("FROZEN_MEAT");

        // Nothing waits for a type the product already has, and panty liners
        // named "so slim" are not suggested as salt.
        assertThat(jdbcClient.sql("""
                        SELECT COUNT(*)
                        FROM app.product_type_candidate AS candidate
                        JOIN app.retailer_product_type AS assignment
                          ON assignment.retailer_product_id = candidate.retailer_product_id
                         AND assignment.product_type_id = candidate.product_type_id
                        WHERE candidate.status = 'PENDING'
                        """)
                .query(Long.class)
                .single()).isZero();
        assertThat(jdbcClient.sql("""
                        SELECT COUNT(*)
                        FROM app.product_type_candidate
                        WHERE retailer_product_id = ?
                          AND status = 'PENDING'
                        """)
                .param(productId(PADS))
                .query(Long.class)
                .single()).isZero();
    }
}
