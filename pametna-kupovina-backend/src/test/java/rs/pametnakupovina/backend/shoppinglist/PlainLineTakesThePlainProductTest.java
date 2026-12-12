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
 * Temeljni test, 11.12.2026: „coca cola“ je postala Coca Cola LIME, „nutella“
 * Nutella Biscuits, „med“ porcija od 15 g, a „šunka“ nije imala cenu jer je
 * reč isključivala samu sebe. Obična stavka uzima običan proizvod (V177),
 * pakovanje manje od trećine uobičajenog ide posle ostalih, a šunka je
 * šunka (V176). Upit i katalog u memoriji biraju isto.
 */
@SpringBootTest(properties = {
        "price-import.http.request-timeout-seconds=5",
        "price-import.minimum-snapshot-date="
})
@Testcontainers
class PlainLineTakesThePlainProductTest {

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

    private static final String TOKEN = "plain-line";
    private static final LocalDate PRICE_DATE = LocalDate.of(2026, 9, 13);

    private static final String COLA = "COCA COLA 1,5L";
    private static final String COLA_LIME = "COCA COLA LIME 1,5L";
    private static final String NUTELLA = "NUTELLA 400G";
    private static final String NUTELLA_BISCUITS = "NUTELLA BISCUITS 304G";
    private static final String HONEY = "MED LIVADSKI 900G";
    private static final String HONEY_HALF = "MED LIVADSKI 450G";
    private static final String HONEY_SACHET = "MED LIVADSKI PORCIJA 15G";
    private static final String HAM = "SUNKA PILECA 200G";

    private static final String HEADER = "KATEGORIJA;NAZIV KATEGORIJE;"
            + "Naziv proizvoda;Robna marka;Barkod proizvoda;Jedinica mere;"
            + "Naziv trgovca - formata*;Redovna cena;Snižena cena;"
            + "Datum cenovnika;Cena po jedinici mere;Datum početka sniženja;"
            + "Datum kraja sniženja;Stopa PDV\n";

    private static int barcode = 7300;

    /** The variant and the sachet are cheaper, as in the shop that misled the plan. */
    private static final String PRICE_LIST = HEADER
            + row(COLA, "149,99")
            + row(COLA_LIME, "139,99")
            + row(NUTELLA, "449,99")
            + row(NUTELLA_BISCUITS, "399,99")
            + row(HONEY, "1199,99")
            + row(HONEY_HALF, "649,99")
            + row(HONEY_SACHET, "29,99")
            + row(HAM, "259,99");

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
    private PlanFacts planFacts;

    @Autowired
    private JdbcClient jdbcClient;

    @BeforeAll
    static void startCsvServer() throws IOException {
        csvServer = HttpServer.create(new InetSocketAddress(0), 0);
        csvServer.createContext("/plain.csv", exchange -> {
            byte[] body = PRICE_LIST.getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, body.length);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(body);
            }
        });
        csvServer.setExecutor(Executors.newSingleThreadExecutor(Thread.ofPlatform().daemon().factory()));
        csvServer.start();
    }

    @AfterAll
    static void stopCsvServer() {
        if (csvServer != null) {
            csvServer.stop(0);
        }
    }

    private long shop() {
        return jdbcClient.sql("SELECT id FROM app.store WHERE external_code = 'PLAIN-1'")
                .query(Long.class)
                .optional()
                .orElseGet(this::newShop);
    }

    private long newShop() {
        long retailerId = jdbcClient.sql("""
                        INSERT INTO app.retailer (code, name, dataset_url)
                        VALUES ('PLAIN', 'Plain', ?)
                        RETURNING id
                        """)
                .param("http://127.0.0.1:" + csvServer.getAddress().getPort() + "/plain.csv")
                .query(Long.class)
                .single();
        assertThat(priceImportService.importPrices("PLAIN").status()).isEqualTo("SUCCEEDED");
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
                        VALUES (?, ?, 'PLAIN-1', 'Objekat', 'Test adresa', 'Beograd', TRUE)
                        RETURNING id
                        """)
                .param(retailerId)
                .param(formatId)
                .query(Long.class)
                .single();
    }

    private Map<String, String> chosen(String text) {
        long shop = shop();
        var list = shoppingListService.create(new CreateShoppingListRequest("Obično"), callers.account(TOKEN));
        shoppingListService.addPastedItems(list.id(), callers.account(TOKEN), new PasteShoppingListItemsRequest(text));
        matchingService.match(list.id(), callers.caller(TOKEN), true);
        planFacts.build(PRICE_DATE);
        StoreShoppingOfferRepository.BothWays both = offerRepository.bothWays(list.id(), List.of(shop), PRICE_DATE, true);
        assertThat(both.fromCatalog()).as("katalog u memoriji bira isto").isEqualTo(both.fromQuery());
        return both.fromQuery().stream()
                .filter(StoreItemOffer::available)
                .collect(Collectors.toMap(
                        offer -> offer.requestedName().toLowerCase(),
                        StoreItemOffer::productName,
                        (a, b) -> a));
    }

    @Test
    void aPlainLineTakesThePlainProductBeforeACheaperVariant() {
        Map<String, String> chosen = chosen("coca cola\nnutella\ncoca cola lime\n");

        assertThat(chosen.get("coca cola")).as("%s", chosen).isEqualTo(COLA);
        assertThat(chosen.get("nutella")).as("%s", chosen).isEqualTo(NUTELLA);
        // The variant the line names is still the one it gets.
        assertThat(chosen.get("coca cola lime")).as("%s", chosen).isEqualTo(COLA_LIME);
    }

    @Test
    void aLineWithoutAnAmountDoesNotTakeASachet() {
        Map<String, String> chosen = chosen("med\n");

        assertThat(chosen.get("med")).as("%s", chosen).isIn(HONEY, HONEY_HALF);
    }

    @Test
    void hamIsHam() {
        Map<String, String> chosen = chosen("šunka\n");

        assertThat(chosen.get("šunka")).as("%s", chosen).isEqualTo(HAM);
    }
}
