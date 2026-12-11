package rs.pametnakupovina.backend.household;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.Duration;

/** Household events and trips are kept three days, then forgotten. */
@Component
public class HouseholdCleanup {

    static final Duration KEEP_FOR = Duration.ofDays(3);

    private static final Logger log = LoggerFactory.getLogger(HouseholdCleanup.class);

    private final HouseholdRepository repository;

    public HouseholdCleanup(HouseholdRepository repository) {
        this.repository = repository;
    }

    @Scheduled(initialDelayString = "PT10M", fixedDelayString = "PT1H")
    public void forgetOld() {
        try {
            int removed = repository.forgetOld(KEEP_FOR);
            if (removed > 0) {
                log.info("Household: forgot {} old events and trips", removed);
            }
        } catch (RuntimeException error) {
            log.warn("Household cleanup failed: {}", error.getMessage());
        }
    }
}
