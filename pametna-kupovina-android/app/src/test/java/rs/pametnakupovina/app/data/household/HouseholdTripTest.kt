package rs.pametnakupovina.app.data.household

import org.junit.Assert.assertEquals
import org.junit.Test
import rs.pametnakupovina.app.data.network.RecommendationItemDto
import rs.pametnakupovina.app.data.network.RecommendationItemStatusDto
import rs.pametnakupovina.app.data.network.ShoppingItemMatchingStatusDto
import rs.pametnakupovina.app.data.network.ShoppingItemRuleDto
import rs.pametnakupovina.app.data.purchase.ListEntry
import rs.pametnakupovina.app.data.purchase.PurchaseItemProgress
import rs.pametnakupovina.app.data.purchase.PurchaseSession
import rs.pametnakupovina.app.data.purchase.PurchaseSnapshot
import rs.pametnakupovina.app.data.purchase.PurchaseStatus
import rs.pametnakupovina.app.data.purchase.addedAfterPlan
import rs.pametnakupovina.app.data.purchase.boughtOnList
import rs.pametnakupovina.app.data.purchaseScenario

/** Tata je u kupovini, a ja sam u međuvremenu dodala mleko. */
class HouseholdTripTest {

    private val planned = RecommendationItemDto(
        itemId = 1, requestedName = "hleb", requestedQuantity = 1.0,
        matchingRule = ShoppingItemRuleDto.FLEXIBLE_CATEGORY,
        matchingStatus = ShoppingItemMatchingStatusDto.CONFIRMED,
        resultStatus = RecommendationItemStatusDto.AVAILABLE,
        storeId = 1, explanation = "Test"
    )

    private fun session(progress: Map<Long, PurchaseItemProgress>) = PurchaseSession(
        id = "s", createdAt = 0, archivedAt = null,
        snapshot = PurchaseSnapshot(
            listId = 10, listName = "Spisak", calculationDate = "2026-12-11",
            scenario = purchaseScenario(listOf(planned, planned.copy(itemId = 2, requestedName = "jaja")))
        ),
        progress = progress
    )

    @Test fun whatWasAddedAfterThePlanShowsUpInTheShop() {
        val list = listOf(ListEntry(1, "hleb"), ListEntry(2, "jaja"), ListEntry(7, "mleko"), ListEntry(null, "još se šalje"))
        assertEquals(listOf(ListEntry(7, "mleko")), session(emptyMap()).addedAfterPlan(list))
    }

    @Test fun anAddedItemTickedInTheShopIsTakenOffTheListWithTheRest() {
        val shopping = session(
            mapOf(
                1L to PurchaseItemProgress(status = PurchaseStatus.PURCHASED, boughtPackages = 1.0),
                7L to PurchaseItemProgress(status = PurchaseStatus.PURCHASED, boughtPackages = 1.0)
            )
        )
        val list = listOf(ListEntry(1, "hleb"), ListEntry(2, "jaja"), ListEntry(7, "mleko"))
        assertEquals(setOf(1L, 7L), shopping.boughtOnList(list).removable)
        assertEquals(listOf("jaja"), shopping.boughtOnList(list).remaining)
    }

    @Test fun theHouseholdHearsWhatWasBoughtAndWhatWasMissing() {
        val shopping = session(
            mapOf(
                1L to PurchaseItemProgress(status = PurchaseStatus.PURCHASED, boughtPackages = 1.0),
                2L to PurchaseItemProgress(status = PurchaseStatus.NOT_FOUND),
                7L to PurchaseItemProgress(status = PurchaseStatus.PURCHASED, boughtPackages = 1.0)
            )
        )
        val progress = shopping.tripProgress()
        assertEquals(3, progress.itemsTotal)
        assertEquals(listOf(1L, 7L), progress.boughtItemIds)
        assertEquals(listOf(2L), progress.missingItemIds)
    }
}
