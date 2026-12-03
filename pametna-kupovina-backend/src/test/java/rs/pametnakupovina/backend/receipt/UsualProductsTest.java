package rs.pametnakupovina.backend.receipt;

import org.junit.jupiter.api.Test;
import rs.pametnakupovina.backend.product.CanonicalProductSearchItem;
import rs.pametnakupovina.backend.product.CanonicalProductSearchPage;
import rs.pametnakupovina.backend.product.CanonicalProductSearchService;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Cale traži „spanać" i prvi hoće svoj spanać sa računa, a ne nešto drugo
 * (03.12.2026). Red „Obično kupuješ" pokazuje samo ono što je kupio bar
 * dvaput i što bi i pretraga našla za te reči, najčešće kupljeno prvo.
 */
class UsualProductsTest {

    private static final long ACCOUNT = 7L;
    private static final long FROZEN_SPINACH = 1L;
    private static final long BABY_SPINACH = 2L;
    private static final long MILK = 3L;
    private static final long ONCE = 4L;

    private final ReceiptRepository receipts = mock(ReceiptRepository.class);
    private final CanonicalProductSearchService search = mock(CanonicalProductSearchService.class);
    private final UsualProducts usual = new UsualProducts(receipts, search);

    @Test
    void theirSpinachFromReceiptsMostBoughtFirst() {
        when(receipts.whatTheyBuy(anyLong(), anyInt())).thenReturn(List.of(
                habit(MILK, 9),
                habit(BABY_SPINACH, 2),
                habit(FROZEN_SPINACH, 5),
                habit(ONCE, 1)
        ));
        when(search.search(eq("spanać"), eq(0), eq(UsualProducts.SEARCHED), eq(false), isNull(), eq(false)))
                .thenReturn(page(item(99L), item(BABY_SPINACH), item(ONCE), item(FROZEN_SPINACH)));

        assertThat(usual.matching(ACCOUNT, "spanać", 3, null))
                .extracting(found -> found.product().productFamilyId())
                .containsExactly(FROZEN_SPINACH, BABY_SPINACH);
    }

    @Test
    void withoutReceiptsTheSearchIsNotAsked() {
        when(receipts.whatTheyBuy(anyLong(), anyInt())).thenReturn(List.of());

        assertThat(usual.matching(ACCOUNT, "spanać", 3, null)).isEmpty();
        verify(search, never()).search(anyString(), anyInt(), anyInt(), anyBoolean(), any(), anyBoolean());
    }

    @Test
    void oneLetterIsNotASearch() {
        assertThat(usual.matching(ACCOUNT, "s", 3, null)).isEmpty();
        verify(receipts, never()).whatTheyBuy(anyLong(), anyInt());
    }

    private static ReceiptRepository.Habit habit(long familyId, int times) {
        return new ReceiptRepository.Habit(familyId, "x", times, Instant.parse("2026-12-01T10:00:00Z"));
    }

    private static CanonicalProductSearchItem item(long familyId) {
        return new CanonicalProductSearchItem(
                familyId, familyId + 100, "x", null, null, null, null, null, null, 1,
                List.of(), BigDecimal.ONE, false, List.of(), 1, null);
    }

    private static CanonicalProductSearchPage page(CanonicalProductSearchItem... items) {
        return new CanonicalProductSearchPage("spanać", null, 0, UsualProducts.SEARCHED,
                items.length, 1, false, List.of(items), false);
    }
}
