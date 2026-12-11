package rs.pametnakupovina.app.data.purchase

import kotlinx.coroutines.flow.Flow
import kotlinx.serialization.Serializable
import rs.pametnakupovina.app.R
import rs.pametnakupovina.app.data.network.OptimizationScenarioDto
import rs.pametnakupovina.app.text.requireUser
import rs.pametnakupovina.app.text.uiText

@Serializable
data class PurchaseSnapshot(
    val version: Int = 1,
    val listId: Long,
    val listName: String,
    val calculationDate: String,
    val scenario: OptimizationScenarioDto,
    /** Plan je računat za put peške; Google mape onda vode peške. */
    val walking: Boolean = false
)

@Serializable
enum class PurchaseStatus { TO_BUY, PURCHASED, NOT_FOUND, SKIPPED }

@Serializable
data class PurchaseItemProgress(
    val status: PurchaseStatus = PurchaseStatus.TO_BUY,
    val boughtPackages: Double = 0.0,
    val note: String = "",
    // Decimal text prevents binary floating-point errors in user-entered money.
    val actualLineTotal: String? = null,
    /** Kupac je javio serveru da ovoga nema u prodavnici. */
    val reportedMissing: Boolean = false,
    /** Iz kupovine je obrisano i sa glavnog spiska („ne treba više"). */
    val removedFromList: Boolean = false
)

/**
 * Šalje serveru „nema u prodavnici"; posebna klasa da kupovina po planu
 * (i njen test) ne zavisi od celog ShoppingRepository-ja.
 */
class MissingProductReporter(
    private val send: suspend (canonicalProductId: Long, retailerProductId: Long, storeId: Long) -> Unit
) {
    suspend fun report(canonicalProductId: Long, retailerProductId: Long, storeId: Long) =
        send(canonicalProductId, retailerProductId, storeId)
}

/** Prazni spisak posle kupovine; kao [MissingProductReporter], bez celog ShoppingRepository-ja. */
class ShoppingListClearer(private val clear: suspend () -> Unit) {
    suspend fun clearList() = clear()
}

/** Stavka glavnog spiska kako je kupovina vidi: id sa servera (null dok se ne sinhronizuje) i naziv. */
data class ListEntry(val itemId: Long?, val name: String)

/**
 * Glavni spisak iz kupovine: šta je još na njemu i brisanje pojedinih
 * stavki. Brisanje ide istim putem kao na spisku, pa radi i bez mreže.
 */
class ShoppingListItems(
    private val entries: () -> Flow<List<ListEntry>>,
    private val remove: suspend (Set<Long>) -> Unit
) {
    fun observe(): Flow<List<ListEntry>> = entries()
    suspend fun remove(itemIds: Set<Long>) { if (itemIds.isNotEmpty()) remove.invoke(itemIds) }
}

/** Kupljeno koje je još na spisku, i šta na spisku ostaje kad se ono skloni. */
data class BoughtOnList(val removable: Set<Long>, val remaining: List<String>)

/**
 * Kupljeno je samo ono što je štiklirano kao kupljeno (ceo planirani broj);
 * delimično kupljeno, preskočeno i „nema u prodavnici" ostaju na spisku za
 * sledeći put. Stavka dodata na spisak posle plana takođe ostaje.
 */
fun PurchaseSession.boughtOnList(list: List<ListEntry>): BoughtOnList {
    val planned = snapshot.scenario.items.map { it.itemId }.toSet()
    val bought = snapshot.scenario.items
        .filter { progress[it.itemId]?.status == PurchaseStatus.PURCHASED }
        .map { it.itemId }
        .toSet() +
        // Dodato posle plana i štiklirano u kupovini.
        progress.filter { it.key !in planned && it.value.status == PurchaseStatus.PURCHASED }.keys
    val removable = list.mapNotNull { it.itemId }.filter { it in bought }.toSet()
    return BoughtOnList(removable, list.filter { it.itemId == null || it.itemId !in removable }.map { it.name })
}

/**
 * Stavke sa spiska koje plan ne zna: ukućanin ih je dodao posle plana (ili
 * dok je kupovina trajala). Nesinhronizovane (bez broja) se ne prikazuju.
 */
fun PurchaseSession.addedAfterPlan(list: List<ListEntry>): List<ListEntry> {
    val planned = snapshot.scenario.items.map { it.itemId }.toSet()
    return list.filter { it.itemId != null && it.itemId !in planned }
}

/** Gde stavka stoji u kupovini: gore ono što još treba, dole sklopljeno kupljeno i preskočeno. */
enum class PurchaseGroup { ACTIVE, BOUGHT, SKIPPED }

fun PurchaseItemProgress.group(): PurchaseGroup = when (status) {
    PurchaseStatus.PURCHASED -> PurchaseGroup.BOUGHT
    PurchaseStatus.SKIPPED -> PurchaseGroup.SKIPPED
    // „Nema u prodavnici" ostaje gore: odatle se javlja serveru i vraća na spisak.
    PurchaseStatus.TO_BUY, PurchaseStatus.NOT_FOUND -> PurchaseGroup.ACTIVE
}

data class PurchaseSession(
    val id: String,
    val createdAt: Long,
    val archivedAt: Long?,
    val snapshot: PurchaseSnapshot,
    val progress: Map<Long, PurchaseItemProgress>
) {
    // Stavke bez prodavnice u planu nema gde da se kupe, pa se ne broje.
    val shoppableCount get() = snapshot.scenario.items.count { it.storeId != null }
    val purchasedCount get() = snapshot.scenario.items.count {
        it.storeId != null && progress[it.itemId]?.status == PurchaseStatus.PURCHASED
    }
    val resolvedCount get() = snapshot.scenario.items.count {
        (progress[it.itemId]?.status ?: PurchaseStatus.TO_BUY) != PurchaseStatus.TO_BUY
    }
}

fun validatePurchaseProgress(progress: PurchaseItemProgress, plannedPackages: Double): PurchaseItemProgress {
    requireUser(plannedPackages.isFinite() && plannedPackages > 0) { uiText(R.string.purchase_error_invalid_planned) }
    requireUser(progress.boughtPackages.isFinite() && progress.boughtPackages in 0.0..plannedPackages) {
        uiText(R.string.purchase_error_bought_range)
    }
    requireUser(progress.note.length <= 1000) { uiText(R.string.purchase_error_note_length, 1000) }
    val price = progress.actualLineTotal?.trim()?.takeIf { it.isNotEmpty() }?.replace(',', '.')
    val decimal = price?.toBigDecimalOrNull()
    requireUser(price == null || (decimal != null && decimal.signum() >= 0 &&
        decimal.scale() <= 2 && decimal <= "99999999.99".toBigDecimal())) {
        uiText(R.string.purchase_error_price)
    }
    val bought = if (progress.status == PurchaseStatus.PURCHASED) plannedPackages else progress.boughtPackages
    return progress.copy(
        boughtPackages = bought,
        status = if (bought == plannedPackages) PurchaseStatus.PURCHASED else progress.status,
        note = progress.note.trim(),
        actualLineTotal = decimal?.toPlainString()
    )
}
