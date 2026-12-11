package rs.pametnakupovina.backend.privacy;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import java.time.Duration;

/**
 * Ono što politika privatnosti obećava da nestaje, nestaje noću
 * (pregled bezbednosti 10.12.2026):
 * <ul>
 *   <li>spisak koji je kupac obrisao (do 10.12.2026 je samo sakrivan),</li>
 *   <li>sesija koja se ne koristi duže od roka za obnovu (180 dana): broj
 *       uređaja i dalje otvara novu, pa telefon ništa ne gubi,</li>
 *   <li>nalog čiji se nijedan telefon nije javio {@code privacy.inactive-account-after}
 *       (18 meseci): posle brisanja aplikacije niko drugi ne može ni da ga
 *       obriše, a spiskovi, računi i kartice bi ostali zauvek.</li>
 * </ul>
 * U zapis ide samo koliko je čega obrisano.
 */
@Component
public class PersonalDataCleanup {

    private static final Logger log = LoggerFactory.getLogger(PersonalDataCleanup.class);

    private final JdbcClient jdbcClient;
    private final Duration inactiveAccountAfter;

    public PersonalDataCleanup(
            JdbcClient jdbcClient,
            @Value("${privacy.inactive-account-after:540d}") Duration inactiveAccountAfter
    ) {
        this.jdbcClient = jdbcClient;
        this.inactiveAccountAfter = inactiveAccountAfter;
    }

    /** 02:15 UTC: posle ponoći kod nas, pre backup-a (04:30) i uvoza cena. */
    @Scheduled(cron = "${privacy.cleanup.cron:0 15 2 * * *}", zone = "UTC")
    public void nightly() {
        Result result = run();
        log.info("Čišćenje ličnih podataka: obrisanih spiskova {}, isteklih sesija {}, neaktivnih naloga {}",
                result.lists(), result.sessions(), result.accounts());
    }

    @Transactional
    public Result run() {
        int lists = jdbcClient.sql("DELETE FROM app.shopping_list WHERE active = FALSE")
                .update();

        int sessions = jdbcClient.sql("DELETE FROM app.device_session WHERE refresh_expires_at < NOW()")
                .update();

        // Potvrde spajanja i prijave greške ostaju (služe pretrazi), ali bez
        // veze sa uređajem, kao pri brisanju iz aplikacije.
        String inactiveDevices = """
                SELECT device.client_token_hash
                FROM app.account_device AS device
                WHERE device.account_id IN (SELECT id FROM inactive)
                """;
        String inactive = """
                WITH inactive AS (
                    SELECT account.id
                    FROM app.account AS account
                    WHERE account.created_at < NOW() - make_interval(secs => :seconds)
                      AND NOT EXISTS (
                          SELECT 1 FROM app.account_device AS device
                          WHERE device.account_id = account.id
                            AND device.last_seen_at >= NOW() - make_interval(secs => :seconds)
                      )
                )
                """;
        for (String table : java.util.List.of("product_match_decision", "product_report")) {
            jdbcClient.sql(inactive + "UPDATE app." + table + " SET client_token_hash = NULL"
                            + " WHERE client_token_hash IN (" + inactiveDevices + ")")
                    .param("seconds", inactiveAccountAfter.toSeconds())
                    .update();
        }
        int accounts = jdbcClient.sql(inactive + "DELETE FROM app.account WHERE id IN (SELECT id FROM inactive)")
                .param("seconds", inactiveAccountAfter.toSeconds())
                .update();

        return new Result(lists, sessions, accounts);
    }

    public record Result(int lists, int sessions, int accounts) {
    }
}
