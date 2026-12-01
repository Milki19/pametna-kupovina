package rs.pametnakupovina.backend.shoppinglist;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The plan's products in memory are used only while none of them changed
 * (V174): every transaction that writes the products, their types, brands
 * or typical prices adds one to the count, and folding the rows into the
 * total leaves the count as it is.
 */
@SpringBootTest
@Testcontainers
class PlanProductChangesTest {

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
    private TransactionTemplate transactions;

    private long changes() {
        return jdbcClient.sql("SELECT app.plan_product_changes()").query(Long.class).single();
    }

    @Test
    void eachTransactionThatWritesTheProductsCountsOnce() {
        long before = changes();

        jdbcClient.sql("UPDATE app.retailer_product SET name = name WHERE id = -1").update();
        assertThat(changes()).isEqualTo(before + 1);

        transactions.executeWithoutResult(status -> {
            jdbcClient.sql("UPDATE app.retailer_product_type SET reviewed = reviewed WHERE retailer_product_id = -1").update();
            jdbcClient.sql("UPDATE app.canonical_product SET brand = brand WHERE id = -1").update();
            jdbcClient.sql("UPDATE app.retailer SET name = name WHERE id = -1").update();
        });
        assertThat(changes()).isEqualTo(before + 2);

        jdbcClient.sql("SELECT COUNT(*) FROM app.shopping_list").query(Long.class).single();
        assertThat(changes()).isEqualTo(before + 2);

        assertThat(jdbcClient.sql("SELECT app.fold_plan_product_changes()").query(Long.class).single())
                .isPositive();
        assertThat(changes()).isEqualTo(before + 2);
        assertThat(jdbcClient.sql("SELECT COUNT(*) FROM app.plan_product_change").query(Long.class).single())
                .isZero();

        jdbcClient.sql("DELETE FROM app.product_family_typical_price WHERE product_family_id = -1").update();
        assertThat(changes()).isEqualTo(before + 3);
    }
}
