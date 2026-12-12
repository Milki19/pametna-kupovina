package rs.pametnakupovina.backend.shoppinglist;

import org.junit.jupiter.api.Test;
import rs.pametnakupovina.backend.matching.ProductNameNormalizer;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * „šunka“ nije imala cenu u planu (temeljni test 11.12.2026): „sunka“ je u
 * rečima koje znače nešto drugo („pica sa šunkom“), a poređena je sa
 * korenom reči sa spiska („\msunk“), pa je stavka isključivala svaku šunku.
 */
class HamLineFindsHamTest {

    private final ProductNameNormalizer normalizer = new ProductNameNormalizer();

    @Test
    void aLineThatNamesHamFindsHam() {
        String wanted = WantedWords.pattern("šunka", null, normalizer);

        assertThat(wanted).isNotNull();
        assertThat(PgRegex.matches("sunka pileca 200g", wanted)).as(wanted).isTrue();
    }
}
