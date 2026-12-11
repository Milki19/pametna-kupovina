package rs.pametnakupovina.app.data.household

import android.content.Context
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import rs.pametnakupovina.app.alerts.HouseholdWatchScheduler
import rs.pametnakupovina.app.data.network.HouseholdDto
import rs.pametnakupovina.app.data.network.HouseholdEventKind
import rs.pametnakupovina.app.data.network.HouseholdLiveDto
import rs.pametnakupovina.app.data.network.HouseholdRenameRequestDto
import rs.pametnakupovina.app.data.network.ShoppingApiService
import rs.pametnakupovina.app.data.network.ShoppingTripDto
import rs.pametnakupovina.app.data.network.ShoppingTripRequestDto
import rs.pametnakupovina.app.data.purchase.PurchaseSession
import rs.pametnakupovina.app.data.purchase.PurchaseStatus

/*
 * Domaćinstvo uživo, bez Firebase-a: telefon sam pita server šta je novo.
 * Dok je ukućanin u kupovini pita često (servis u prvom planu), inače retko
 * (WorkManager, ~15 min). Server ne zna ništa o obaveštenjima; podešavanja
 * su samo na telefonu.
 */

private val Context.householdDataStore by preferencesDataStore(name = "household")
private val LAST_EVENT = longPreferencesKey("last_event_id")
private val NOTIFY_ADDS = booleanPreferencesKey("notify_adds")
private val NOTIFY_TRIPS = booleanPreferencesKey("notify_trips")
private val SHARED = booleanPreferencesKey("shared")
private val TRIP_SESSION = stringPreferencesKey("trip_session")

data class HouseholdSettings(
    /** Dok sam u kupovini: javi kad ukućanin doda ili skine nešto sa spiska. */
    val notifyAdds: Boolean = true,
    /** Javi kad ukućanin krene u kupovinu i kad završi. */
    val notifyTrips: Boolean = true,
    /** Ima li na nalogu još telefona; bez njih nema koga da se pita. */
    val shared: Boolean = false
)

/** Šta kupovina na ovom telefonu javlja ukućanima. */
data class TripProgress(
    val itemsTotal: Int,
    val boughtItemIds: List<Long>,
    val missingItemIds: List<Long>
)

fun PurchaseSession.tripProgress(): TripProgress {
    val planned = snapshot.scenario.items.map { it.itemId }.toSet()
    val bought = progress.filter { it.value.status == PurchaseStatus.PURCHASED }.keys
    val missing = progress.filter { it.value.status == PurchaseStatus.NOT_FOUND && it.key in planned }.keys
    // Dodato posle plana se broji čim je štiklirano.
    val extras = progress.keys.count { it !in planned }
    return TripProgress(shoppableCount + extras, bought.sorted(), missing.sorted())
}

/** „Maxi, Južni bulevar 12" za jednu radnju, „Lidl → Maxi" za više. */
fun PurchaseSession.storeLabel(): String? {
    val stores = snapshot.scenario.stores.sortedBy { it.stopOrder }
    return when {
        stores.isEmpty() -> null
        stores.size == 1 -> listOfNotNull(stores[0].retailerName, stores[0].address?.takeIf { it.isNotBlank() })
            .joinToString(", ")
        else -> stores.joinToString(" → ") { it.retailerName }
    }?.take(120)
}

@Singleton
class HouseholdRepository @Inject constructor(
    @param:ApplicationContext private val context: Context,
    private val api: ShoppingApiService,
    private val watchScheduler: HouseholdWatchScheduler
) {
    private val store get() = context.householdDataStore
    private val pollMutex = Mutex()

    private val _live = MutableStateFlow<HouseholdLiveDto?>(null)
    /** Poslednje što je server rekao: ko je u kupovini i šta je kupio. */
    val live: StateFlow<HouseholdLiveDto?> = _live.asStateFlow()

    private val _addedBy = MutableStateFlow<Map<Long, String?>>(emptyMap())
    /** Ko je dodao koju stavku (broj stavke → ime), dok aplikacija radi. */
    val addedBy: StateFlow<Map<Long, String?>> = _addedBy.asStateFlow()

    val settings: Flow<HouseholdSettings> = store.data.map { preferences ->
        HouseholdSettings(
            notifyAdds = preferences[NOTIFY_ADDS] ?: true,
            notifyTrips = preferences[NOTIFY_TRIPS] ?: true,
            shared = preferences[SHARED] ?: false
        )
    }

    /** Sesija kupovine koju ovaj telefon trenutno javlja ukućanima. */
    val tripSessionId: Flow<String?> = store.data.map { it[TRIP_SESSION] }

    suspend fun household(): HouseholdDto = api.getHousehold().also { remember(it) }

    suspend fun rename(name: String?): HouseholdDto =
        api.renameHouseholdMember(HouseholdRenameRequestDto(name?.trim()?.takeIf { it.isNotEmpty() }))
            .also { remember(it) }

    suspend fun setNotifyAdds(enabled: Boolean) = store.edit { it[NOTIFY_ADDS] = enabled }

    suspend fun setNotifyTrips(enabled: Boolean) {
        store.edit { it[NOTIFY_TRIPS] = enabled }
        watchScheduler.update(settings.first())
    }

    /** Ima li ukućana (i treba li retko pitanje van kupovine) zna se tek od servera. */
    private suspend fun remember(household: HouseholdDto) {
        store.edit { it[SHARED] = household.shared }
        watchScheduler.update(settings.first())
    }

    /**
     * Novo od poslednjeg pitanja. Prvi put (ili posle pridruživanja) samo
     * zapamti odakle se kreće, da se ne javi sve od pre tri dana.
     */
    suspend fun poll(): HouseholdLiveDto = pollMutex.withLock {
        val after = store.data.first()[LAST_EVENT]
        val live = api.getHouseholdLive(after)
        store.edit { it[LAST_EVENT] = live.latestEventId }
        _live.value = live
        val added = live.events.filter { it.kind == HouseholdEventKind.ITEM_ADDED && it.itemId != null }
        if (added.isNotEmpty()) {
            _addedBy.value = _addedBy.value + added.associate { it.itemId!! to it.who }
        }
        live
    }

    /** Posle pridruživanju drugom nalogu brojevi događaja kreću iznova. */
    suspend fun forgetSeenEvents() {
        store.edit {
            it.remove(LAST_EVENT)
            it[SHARED] = true
        }
        watchScheduler.update(settings.first())
    }

    /**
     * Kupovina počinje. Ista sesija se ne najavljuje dvaput (ekran se
     * otvara i zatvara), osim ako ju je server u međuvremenu zatvorio.
     */
    suspend fun startTrip(listId: Long, sessionId: String, storeId: Long?, storeLabel: String?, progress: TripProgress): ShoppingTripDto? {
        if (!settings.first().shared) return null
        val alreadyOpen = store.data.first()[TRIP_SESSION] == sessionId &&
            poll().trips.any { it.me }
        if (alreadyOpen) return updateTrip(progress, storeId, storeLabel)
        val trip = api.startShoppingTrip(
            listId,
            ShoppingTripRequestDto(
                storeId = storeId,
                storeLabel = storeLabel,
                itemsTotal = progress.itemsTotal,
                boughtItemIds = progress.boughtItemIds,
                missingItemIds = progress.missingItemIds
            )
        )
        store.edit { it[TRIP_SESSION] = sessionId }
        // Šta je već štiklirano pre najave ide odmah.
        if (progress.boughtItemIds.isNotEmpty() || progress.missingItemIds.isNotEmpty()) {
            return updateTrip(progress, storeId, storeLabel) ?: trip
        }
        return trip
    }

    /** Napredak; ujedno i znak da kupovina još traje. Null kad je server već zatvorio. */
    suspend fun updateTrip(progress: TripProgress, storeId: Long? = null, storeLabel: String? = null): ShoppingTripDto? =
        try {
            api.updateShoppingTrip(
                ShoppingTripRequestDto(
                    storeId = storeId,
                    storeLabel = storeLabel,
                    itemsTotal = progress.itemsTotal,
                    boughtItemIds = progress.boughtItemIds,
                    missingItemIds = progress.missingItemIds
                )
            )
        } catch (error: retrofit2.HttpException) {
            if (error.code() == 404) null else throw error
        }

    suspend fun endTrip() {
        if (store.data.first()[TRIP_SESSION] == null) return
        api.endShoppingTrip()
        store.edit { it.remove(TRIP_SESSION) }
    }
}

/**
 * Šta kupovina javlja domaćinstvu. Odvojeno od [HouseholdRepository] da
 * kupovina (i njeni testovi) radi i bez domaćinstva: [None] ne radi ništa.
 */
interface TripSharing {
    val addedBy: StateFlow<Map<Long, String?>>

    /** @return true kad je kupovina najavljena (telefon je u domaćinstvu) */
    suspend fun start(session: PurchaseSession): Boolean
    suspend fun update(session: PurchaseSession)
    suspend fun end()

    object None : TripSharing {
        override val addedBy: StateFlow<Map<Long, String?>> = MutableStateFlow(emptyMap())
        override suspend fun start(session: PurchaseSession) = false
        override suspend fun update(session: PurchaseSession) = Unit
        override suspend fun end() = Unit
    }
}
