package rs.pametnakupovina.backend.privacy;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;
import rs.pametnakupovina.backend.account.AccountRepository;
import rs.pametnakupovina.backend.receipt.ReceiptService;
import rs.pametnakupovina.backend.shoppinglist.AddShoppingListItemRequest;
import rs.pametnakupovina.backend.shoppinglist.CreateShoppingListRequest;
import rs.pametnakupovina.backend.shoppinglist.ShoppingItemRule;
import rs.pametnakupovina.backend.shoppinglist.ShoppingListClientTokenPolicy;
import rs.pametnakupovina.backend.shoppinglist.ShoppingListService;

import java.math.BigDecimal;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Ono što politika privatnosti obećava da nestaje (pregled 10.12.2026):
 * obrisan spisak i račun odmah, istekla sesija i napušten nalog noću.
 */
@SpringBootTest(properties = "price-import.minimum-snapshot-date=")
@Testcontainers
class PersonalDataCleanupTest {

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

    @Autowired
    private JdbcClient jdbcClient;

    @Autowired
    private AccountRepository accounts;

    @Autowired
    private ShoppingListClientTokenPolicy tokens;

    @Autowired
    private ShoppingListService lists;

    @Autowired
    private ReceiptService receipts;

    @Autowired
    private PersonalDataCleanup cleanup;

    @Test
    void aDeletedListLeavesTheDatabaseWithItsItems() {
        long account = newAccount();
        long list = lists.create(new CreateShoppingListRequest("Brisanje"), account).id();
        lists.addItem(list, account, new AddShoppingListItemRequest(
                "mleko", "mleko", null, BigDecimal.ONE, ShoppingItemRule.EXACT_PRODUCT));
        assertThat(count("app.shopping_list_item WHERE shopping_list_id = " + list)).isOne();

        lists.deleteList(list, account);

        assertThat(count("app.shopping_list WHERE id = " + list)).isZero();
        assertThat(count("app.shopping_list_item WHERE shopping_list_id = " + list)).isZero();
    }

    @Test
    void aListHiddenBeforeTheFixGoesAtNight() {
        long account = newAccount();
        long hidden = jdbcClient.sql("INSERT INTO app.shopping_list (name, account_id, active) VALUES ('Stari', ?, FALSE) RETURNING id")
                .param(account).query(Long.class).single();
        long kept = jdbcClient.sql("INSERT INTO app.shopping_list (name, account_id) VALUES ('Živ', ?) RETURNING id")
                .param(account).query(Long.class).single();

        cleanup.run();

        assertThat(count("app.shopping_list WHERE id = " + hidden)).isZero();
        assertThat(count("app.shopping_list WHERE id = " + kept)).isOne();
    }

    @Test
    void aShopperDeletesOneReceiptAndOnlyTheirOwn() {
        long mine = newAccount();
        long theirs = newAccount();
        long receipt = jdbcClient.sql("""
                        INSERT INTO app.receipt (account_id, verification_key, shop_name, issued_at, total_amount)
                        VALUES (?, ?, 'Prodavnica', NOW(), 100) RETURNING id
                        """)
                .params(mine, UUID.randomUUID().toString()).query(Long.class).single();
        jdbcClient.sql("""
                        INSERT INTO app.receipt_item (receipt_id, line_number, name, quantity, total_price)
                        VALUES (?, 1, 'Mleko', 1, 100)
                        """)
                .param(receipt).update();

        assertThatThrownBy(() -> receipts.delete(theirs, receipt)).hasMessageContaining("404");
        assertThat(count("app.receipt WHERE id = " + receipt)).isOne();

        receipts.delete(mine, receipt);

        assertThat(count("app.receipt WHERE id = " + receipt)).isZero();
        assertThat(count("app.receipt_item WHERE receipt_id = " + receipt)).isZero();
    }

    @Test
    void anAccountNoPhoneHasOpenedFor18MonthsGoesWithEverythingOnIt() {
        long gone = newAccount();
        long active = newAccount();
        for (long account : new long[]{gone, active}) {
            jdbcClient.sql("INSERT INTO app.shopping_list (name, account_id) VALUES ('Spisak', ?)")
                    .param(account).update();
        }
        jdbcClient.sql("UPDATE app.account SET created_at = NOW() - INTERVAL '600 days' WHERE id IN (?, ?)")
                .params(gone, active).update();
        jdbcClient.sql("UPDATE app.account_device SET last_seen_at = NOW() - INTERVAL '600 days' WHERE account_id = ?")
                .param(gone).update();

        PersonalDataCleanup.Result result = cleanup.run();

        assertThat(result.accounts()).isGreaterThanOrEqualTo(1);
        assertThat(count("app.account WHERE id = " + gone)).isZero();
        assertThat(count("app.shopping_list WHERE account_id = " + gone)).isZero();
        assertThat(count("app.account WHERE id = " + active)).isOne();
    }

    private long newAccount() {
        return accounts.forDevice(tokens.validateAndHash("cleanup-" + UUID.randomUUID()));
    }

    private long count(String fromWhere) {
        return jdbcClient.sql("SELECT COUNT(*) FROM " + fromWhere).query(Long.class).single();
    }
}
