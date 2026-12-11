package rs.pametnakupovina.app.data

import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Test
import rs.pametnakupovina.app.data.network.PasteShoppingListItemsResponseDto

class PastedTogetherTest {

    private val json = Json { ignoreUnknownKeys = true; explicitNulls = false }

    private fun item(id: Long, raw: String) =
        """{"id":$id,"name":"$raw","rawInput":"$raw","quantity":1,"matchingRule":"FLEXIBLE_CATEGORY","matchingStatus":"CONFIRMED","createdAt":"x","updatedAt":"x"}"""

    @Test
    fun `svaka stavka ide svom redu, odbijen red dobija razlog`() {
        val response = json.decodeFromString<PasteShoppingListItemsResponseDto>(
            """{"createdCount":3,"ignoredBlankLineCount":0,
               "items":[${item(1, "mleko 2")},${item(2, "hleb")},${item(3, "mleko 2")}],
               "rejectedLines":[{"lineNumber":3,"text":"jaja 5000","field":"quantity","message":"Količina mora biti od 0,01 do 999."}]}"""
        )

        val outcome = pastedOutcome(listOf("mleko 2", "hleb", "jaja 5000", "mleko 2", "Kupi:"), response)

        assertEquals(listOf(1L), (outcome.rows[0] as PastedRow.Saved).items.map { it.id })
        assertEquals(listOf(2L), (outcome.rows[1] as PastedRow.Saved).items.map { it.id })
        assertEquals("Količina mora biti od 0,01 do 999.", (outcome.rows[2] as PastedRow.Refused).reason)
        assertEquals(listOf(3L), (outcome.rows[3] as PastedRow.Saved).items.map { it.id })
        assertEquals(PastedRow.ReadOtherwise, outcome.rows[4])
        assertEquals(emptyList<Long>(), outcome.extra.map { it.id })
    }

    @Test
    fun `stavka koju nijedan red ne prepozna ide na kraj`() {
        val response = json.decodeFromString<PasteShoppingListItemsResponseDto>(
            """{"createdCount":2,"ignoredBlankLineCount":0,"items":[${item(1, "paradajz")},${item(2, "krastavac")}]}"""
        )

        val outcome = pastedOutcome(listOf("paradajz i krastavac"), response)

        assertEquals(PastedRow.ReadOtherwise, outcome.rows.single())
        assertEquals(listOf(1L, 2L), outcome.extra.map { it.id })
    }
}
