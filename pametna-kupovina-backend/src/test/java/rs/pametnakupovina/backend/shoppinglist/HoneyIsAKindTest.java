package rs.pametnakupovina.backend.shoppinglist;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;
import rs.pametnakupovina.backend.TestCallers;
import rs.pametnakupovina.backend.priceimport.PriceImportService;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * "med" had no kind: it was looked up by the word in names, and in Lidl the
 * cheapest name with the word "med" was breaded chicken medallions
 * ("pan. med."), with tea, soap, air fresheners and a honey spoon close
 * behind (live check after V177, 12.12.2026). Honey is a kind (V178).
 */
@SpringBootTest(properties = {
        "price-import.http.request-timeout-seconds=5",
        "price-import.minimum-snapshot-date="
})
@Testcontainers
class HoneyIsAKindTest {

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

    private static final String TOKEN = "honey-is-a-kind";
    private static final LocalDate PRICE_DATE = LocalDate.of(2026, 9, 13);

    private static final String HONEY = "MED CVETNI 250G KRNJEVAC";
    private static final String ACACIA = "BAGREMOV MED 900G";
    private static final String ORGANIC = "BIO MED LIVADSKI 450G";
    private static final String MEDALLIONS = "AMADORI PAN. MED. OD PIL. FIL. MK8 300G";
    private static final String SPOON = "KASIKA ZA MED";
    private static final String TOOTHBRUSH = "MED CETKICA ZA ZUBE ORAL-B";
    private static final String TEA = "CAJ KAMILICA MED 20X1.5G";
    private static final String AIR = "AIRWICK VANILA MED 250ML";
    private static final String SOAP = "MED I MLEKO TECNI SAPUN 500ML";
    private static final String PEANUTS = "KIKIRIKI MED SENF 100G";
    private static final String GINGERBREAD = "MEDENJACI 300G";

    private static final String HEADER = "KATEGORIJA;NAZIV KATEGORIJE;"
            + "Naziv proizvoda;Robna marka;Barkod proizvoda;Jedinica mere;"
            + "Naziv trgovca - formata*;Redovna cena;Snižena cena;"
            + "Datum cenovnika;Cena po jedinici mere;Datum početka sniženja;"
            + "Datum kraja sniženja;Stopa PDV\n";

    private static int barcode = 7800;

    private static final String CATALOGUE = HEADER
            + row(HONEY, "303,57")
            + row(ACACIA, "899,99")
            + row(ORGANIC, "649,99")
            + row(MEDALLIONS, "199,99")
            + row(SPOON, "99,99")
            + row(TOOTHBRUSH, "149,99")
            + row(TEA, "99,99")
            + row(AIR, "299,99")
            + row(SOAP, "189,99")
            + row(PEANUTS, "89,99")
            + row(GINGERBREAD, "159,99");

    private static String row(String name, String price) {
        barcode++;
        return ";;" + name + ";Testna;86000000" + barcode + ";KOM"
                + ";Test format;" + price + ";;13-09-2026;" + price + ";;;20\n";
    }

    private static HttpServer csvServer;

    @Autowired
    private TestCallers callers;

    @Autowired
    private PriceImportService priceImportService;

    @Autowired
    private ShoppingListService shoppingListService;

    @Autowired
    private ShoppingListMatchingService matchingService;

    @Autowired
    private StoreShoppingOfferRepository offerRepository;

    @Autowired
    private JdbcClient jdbcClient;

    @BeforeAll
    static void startCsvServer() throws IOException {
        csvServer = HttpServer.create(new InetSocketAddress(0), 0);
        for (Map.Entry<String, String> list : Map.of("/honey.csv", CATALOGUE).entrySet()) {
            csvServer.createContext(list.getKey(), exchange -> {
                byte[] body = list.getValue().getBytes(StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(200, body.length);
                try (OutputStream out = exchange.getResponseBody()) {
                    out.write(body);
                }
            });
        }
        csvServer.setExecutor(Executors.newSingleThreadExecutor(Thread.ofPlatform().daemon().factory()));
        csvServer.start();
    }

    @AfterAll
    static void stopCsvServer() {
        if (csvServer != null) {
            csvServer.stop(0);
        }
    }

    private long shop(String code, String path) {
        return jdbcClient.sql("SELECT id FROM app.store WHERE external_code = ?")
                .param(code + "-1")
                .query(Long.class)
                .optional()
                .orElseGet(() -> newShop(code, path));
    }

    private long newShop(String code, String path) {
        long retailerId = jdbcClient.sql("""
                        INSERT INTO app.retailer (code, name, dataset_url)
                        VALUES (?, ?, ?)
                        RETURNING id
                        """)
                .param(code)
                .param("Honey " + code)
                .param("http://127.0.0.1:" + csvServer.getAddress().getPort() + path)
                .query(Long.class)
                .single();

        assertThat(priceImportService.importPrices(code).status())
                .isEqualTo("SUCCEEDED");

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
                        VALUES (?, ?, ?, 'Objekat', 'Test adresa', 'Beograd', TRUE)
                        RETURNING id
                        """)
                .param(retailerId)
                .param(formatId)
                .param(code + "-1")
                .query(Long.class)
                .single();
    }

    private Map<String, StoreItemOffer> offers(long shop, String text) {
        var list = shoppingListService.create(
                new CreateShoppingListRequest("Med"), callers.account(TOKEN));
        shoppingListService.addPastedItems(
                list.id(), callers.account(TOKEN), new PasteShoppingListItemsRequest(text));
        matchingService.match(list.id(), callers.caller(TOKEN), true);
        return offerRepository.findPriceListOffers(list.id(), List.of(shop), PRICE_DATE)
                .stream()
                .collect(Collectors.toMap(StoreItemOffer::requestedName, offer -> offer, (a, b) -> a));
    }

    private static String seen(Map<String, StoreItemOffer> offers) {
        return offers.values().stream()
                .map(offer -> offer.requestedName() + " -> " + offer.productName()
                        + (offer.wantedMissing() ? " (zamena)" : ""))
                .sorted()
                .collect(Collectors.joining("\n"));
    }

    @Test
    void honeyIsWhatTheListSaysMed() {
        long shop = shop("HONEY", "/honey.csv");
        var offers = offers(shop, "med\nbagremov med");
        String seen = seen(offers);

        // Cheaper, but chicken medallions, a spoon, tea and soap are not honey.
        assertThat(offerFor(offers, "med", "bagrem").productName()).as(seen).isEqualTo(HONEY);
        assertThat(productFor(offers, "bagrem")).as(seen).isEqualTo(ACACIA);
        assertThat(offers.values()).as(seen).noneMatch(StoreItemOffer::wantedMissing);
    }

    /** Meat, a spoon, a toothbrush, tea, soap or a snack with the word is not honey. */
    @Test
    void whatOnlySaysTheWordIsNotHoney() {
        shop("HONEY", "/honey.csv");
        Map<String, String> kinds = jdbcClient.sql("""
                        SELECT product.name, COALESCE(type.code, '-') AS code
                        FROM app.retailer_product AS product
                        JOIN app.retailer AS retailer
                          ON retailer.id = product.retailer_id
                         AND retailer.code = 'HONEY'
                        LEFT JOIN app.retailer_product_type AS assignment
                          ON assignment.retailer_product_id = product.id
                        LEFT JOIN app.product_type AS type
                          ON type.id = assignment.product_type_id
                        """)
                .query((resultSet, row) -> Map.entry(resultSet.getString("name"), resultSet.getString("code")))
                .list()
                .stream()
                .collect(Collectors.toMap(Map.Entry::getKey, Map.Entry::getValue, (a, b) -> a));

        assertThat(kinds).as(kinds.toString())
                .containsEntry(HONEY, "HONEY")
                .containsEntry(ACACIA, "HONEY")
                .containsEntry(ORGANIC, "HONEY");
        for (String other : List.of(MEDALLIONS, SPOON, TOOTHBRUSH, TEA, AIR, SOAP, PEANUTS, GINGERBREAD)) {
            assertThat(kinds.get(other)).as(other + " " + kinds).isNotEqualTo("HONEY");
        }
    }

    private static StoreItemOffer offerFor(Map<String, StoreItemOffer> offers, String word, String... not) {
        return offers.entrySet().stream()
                .filter(entry -> entry.getKey().toLowerCase().contains(word))
                .filter(entry -> java.util.Arrays.stream(not)
                        .noneMatch(other -> entry.getKey().toLowerCase().contains(other)))
                .map(Map.Entry::getValue)
                .findFirst()
                .orElseThrow(() -> new AssertionError("Nema stavke sa „" + word + "“: " + offers.keySet()));
    }

    private static String productFor(Map<String, StoreItemOffer> offers, String word) {
        return offerFor(offers, word).productName();
    }
}
