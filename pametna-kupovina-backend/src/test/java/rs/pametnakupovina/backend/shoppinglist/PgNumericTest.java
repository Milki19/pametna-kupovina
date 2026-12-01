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

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Random;

import static org.assertj.core.api.Assertions.assertThat;

/** Quotients, ceilings and roundings in Java give the digits PostgreSQL's NUMERIC gives. */
@SpringBootTest
@Testcontainers
class PgNumericTest {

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

    @Test
    void javaDividesAsTheDatabaseDoes() {
        Random random = new Random(26112026);
        String[] sizes = {"1", "0.2", "0.5", "1.5", "2", "3", "6", "10", "12", "30", "100", "125", "200",
                "250", "330", "500", "750", "1000", "1500", "2500", "0.001", "0.333", "7", "9999", "10000",
                "123456.789", "0.0001", "3.000"};
        List<String> left = new ArrayList<>();
        List<String> right = new ArrayList<>();
        for (String a : sizes) {
            for (String b : sizes) {
                left.add(a);
                right.add(b);
            }
        }
        for (int i = 0; i < 2000; i++) {
            left.add(new BigDecimal(random.nextInt(1_000_000)).movePointLeft(random.nextInt(5)).toPlainString());
            right.add(new BigDecimal(1 + random.nextInt(100_000)).movePointLeft(random.nextInt(5)).toPlainString());
        }
        List<Map<String, Object>> rows = jdbcClient.sql("""
                        SELECT asked.a, asked.b, asked.a / asked.b AS quotient,
                               CEIL(asked.a / asked.b) AS ceiling,
                               ROUND(asked.a / asked.b, 3) AS rounded
                        FROM UNNEST(CAST(:a AS NUMERIC[]), CAST(:b AS NUMERIC[])) AS asked(a, b)
                        """)
                .param("a", left.toArray(String[]::new))
                .param("b", right.toArray(String[]::new))
                .query().listOfRows();
        for (Map<String, Object> row : rows) {
            BigDecimal a = (BigDecimal) row.get("a");
            BigDecimal b = (BigDecimal) row.get("b");
            BigDecimal quotient = PgNumeric.divide(a, b);
            assertThat(quotient.toPlainString()).as(a + " / " + b)
                    .isEqualTo(((BigDecimal) row.get("quotient")).toPlainString());
            assertThat(PgNumeric.ceil(quotient).toPlainString()).as("CEIL " + a + " / " + b)
                    .isEqualTo(((BigDecimal) row.get("ceiling")).toPlainString());
            assertThat(PgNumeric.round(quotient, 3).toPlainString()).as("ROUND " + a + " / " + b)
                    .isEqualTo(((BigDecimal) row.get("rounded")).toPlainString());
        }
    }
}
