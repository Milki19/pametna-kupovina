package rs.pametnakupovina.app.ui

import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.flow.first
import rs.pametnakupovina.app.data.household.HouseholdRepository
import rs.pametnakupovina.app.data.network.HouseholdEventKind
import rs.pametnakupovina.app.data.network.ShoppingTripDto

import android.os.SystemClock
import androidx.annotation.StringRes
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject
import java.io.IOException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import rs.pametnakupovina.app.location.Coordinates
import rs.pametnakupovina.app.location.FusedLocationProvider
import retrofit2.HttpException
import rs.pametnakupovina.app.data.DraftItemInput
import rs.pametnakupovina.app.data.ShoppingRepository
import rs.pametnakupovina.app.data.preferences.TravelModeStore
import rs.pametnakupovina.app.data.ItemSyncValidationException
import kotlinx.coroutines.CancellationException
import rs.pametnakupovina.app.data.local.DraftItemEntity
import rs.pametnakupovina.app.ui.screens.DuplicateGroup
import rs.pametnakupovina.app.data.network.ProductCandidateDto
import rs.pametnakupovina.app.data.network.RecommendationItemDto
import rs.pametnakupovina.app.data.network.ShoppingItemMatchResultDto
import rs.pametnakupovina.app.data.network.ShoppingItemRuleDto
import rs.pametnakupovina.app.data.network.ShoppingListMatchingDto
import rs.pametnakupovina.app.data.network.ShoppingRecommendationDto
import rs.pametnakupovina.app.data.network.serverMessage
import rs.pametnakupovina.app.sync.SyncScheduler
import rs.pametnakupovina.app.R
import rs.pametnakupovina.app.text.UiText
import rs.pametnakupovina.app.text.UserFacingException
import rs.pametnakupovina.app.text.asUiText
import rs.pametnakupovina.app.text.uiPlural
import rs.pametnakupovina.app.text.uiText

/** Rows the server refused when the shopper asked for a calculation. */
data class SkippedItems(val listId: Long, val names: List<String>)

data class ShoppingListUiState(
    val items: List<DraftItemEntity> = emptyList(),
    val isInitialLoading: Boolean = true,
    val isSyncing: Boolean = false,
    val isOffline: Boolean = false,
    val errorMessage: UiText? = null,
    val notice: UiText? = null,
    val skippedItems: SkippedItems? = null,
    /** Upravo nalepljene stavke za koje ni provera servera nije našla ništa (po ID-u na serveru). */
    val pastedUnknownIds: Set<Long> = emptySet()
)

@HiltViewModel
class ShoppingListViewModel @Inject constructor(
    private val repository: ShoppingRepository,
    private val syncScheduler: SyncScheduler,
    private val household: HouseholdRepository,
    private val network: rs.pametnakupovina.app.sync.NetworkMonitor
) : ViewModel() {

    /** Ukućani koji su sada u kupovini (bez ovog telefona). */
    private val _trips = MutableStateFlow<List<ShoppingTripDto>>(emptyList())
    val trips: StateFlow<List<ShoppingTripDto>> = _trips.asStateFlow()

    /**
     * Dok je spisak na ekranu, a telefon u domaćinstvu: na 15 sekundi pita ko
     * je u kupovini i šta je kupio, a kad ukućanin nešto doda ili skine,
     * spisak se osveži sam. Van domaćinstva ne radi ništa.
     */
    fun watchHousehold(): Job = viewModelScope.launch {
        // Ukućanin se možda pridružio ovom telefonu; to se zna tek od servera.
        if (!household.settings.first().shared) runCatching { household.household() }
        while (isActive) {
            if (household.settings.first().shared) {
                try {
                    val live = household.poll()
                    _trips.value = live.trips.filterNot { it.me }
                    if (live.events.any { it.kind == HouseholdEventKind.ITEM_ADDED || it.kind == HouseholdEventKind.ITEM_REMOVED }) {
                        repository.synchronizeAndRefresh()
                    }
                } catch (error: CancellationException) {
                    throw error
                } catch (_: Exception) {
                    // Bez mreže: sledeći krug.
                }
            }
            delay(HOUSEHOLD_POLL_MS)
        }
    }

    private val _uiState = MutableStateFlow(ShoppingListUiState())
    val uiState: StateFlow<ShoppingListUiState> = _uiState.asStateFlow()

    /** Nalepljeni redovi koje server još nije pročitao (lokalni ID-jevi). */
    private var pendingPaste: List<Long> = emptyList()

    init {
        viewModelScope.launch {
            repository.draftItems.collect { items ->
                _uiState.update { it.copy(items = items) }
                // Ko god da pošalje nalepljeno (ovaj ekran, ponovni pokušaj ili
                // worker), poruka i oznaka „Nije prepoznato" stižu kad server odgovori.
                showPastedReading()
            }
        }
        // Mreža se vratila: izmene odmah idu na server i natpis „Bez mreže“ nestaje.
        viewModelScope.launch {
            network.online.collect { online ->
                if (online && _uiState.value.isOffline) {
                    try {
                        repository.synchronizeAndRefresh()
                        _uiState.update { it.copy(isOffline = false) }
                    } catch (error: CancellationException) {
                        throw error
                    } catch (_: Exception) {
                        syncScheduler.enqueue()
                    }
                }
            }
        }
        refresh()
    }

    private var lastRefreshAt = 0L

    fun refresh() {
        lastRefreshAt = SystemClock.elapsedRealtime()
        viewModelScope.launch {
            _uiState.update {
                it.copy(
                    isInitialLoading = it.items.isEmpty(),
                    isSyncing = true,
                    errorMessage = null,
                    notice = null
                )
            }
            try {
                repository.synchronizeAndRefresh()
                _uiState.update {
                    it.copy(
                        isInitialLoading = false,
                        isSyncing = false,
                        isOffline = false
                    )
                }
            } catch (error: Exception) {
                if (error is CancellationException) throw error
                syncScheduler.enqueue()
                _uiState.update {
                    it.copy(
                        isInitialLoading = false,
                        isSyncing = false,
                        isOffline = error is IOException,
                        errorMessage = if (it.items.isEmpty() || error is ItemSyncValidationException) {
                            error.toUserMessage(R.string.list_error_server_unavailable)
                        } else {
                            null
                        }
                    )
                }
            }
        }
    }

    /**
     * Ukućanin je možda nešto dodao dok je spisak bio u pozadini. Tiho, bez
     * poruka preko onoga što korisnik upravo čita, i ne češće od pola minuta.
     */
    fun refreshOnReturn() {
        val now = SystemClock.elapsedRealtime()
        if (now - lastRefreshAt < RETURN_REFRESH_INTERVAL_MS) return
        lastRefreshAt = now
        viewModelScope.launch {
            try {
                repository.synchronizeAndRefresh()
                _uiState.update { it.copy(isOffline = false) }
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                // Sledeća izmena ili sledeći povratak pokušaće ponovo.
                syncScheduler.enqueue()
                _uiState.update { it.copy(isOffline = error is IOException) }
            }
        }
    }

    fun addItem(input: DraftItemInput, onSaved: () -> Unit) {
        mutate(onSaved) { repository.addItem(input) }
    }

    fun updateItem(
        item: DraftItemEntity,
        input: DraftItemInput,
        onSaved: () -> Unit
    ) {
        // Izmenjena stavka više nije „neprepoznata iz nalepljenog spiska".
        item.remoteId?.let { id -> _uiState.update { it.copy(pastedUnknownIds = it.pastedUnknownIds - id) } }
        mutate(onSaved) { repository.updateItem(item, input) }
    }

    fun deleteItem(item: DraftItemEntity) {
        mutate { repository.deleteItem(item) }
    }

    fun clearList() {
        mutate { repository.deleteAllItems() }
    }

    /**
     * [replace]: spisak se prvo isprazni („Zameni spisak"). Posle slanja
     * poruka kaže koliko je prepoznato, a neprepoznate stavke idu na vrh.
     */
    fun pasteItems(text: String, replace: Boolean = false, onSaved: () -> Unit) {
        viewModelScope.launch {
            try {
                if (replace) repository.deleteAllItems()
                val localIds = repository.pasteItems(text)
                pendingPaste = localIds
                onSaved()
                _uiState.update { it.copy(errorMessage = null, pastedUnknownIds = emptySet()) }
                synchronizeSilently()
                showPastedReading()
                if (pendingPaste.isNotEmpty()) {
                    val added = uiPlural(R.plurals.count_items, localIds.size)
                    _uiState.update { it.copy(notice = uiText(R.string.list_notice_added, added)) }
                }
            } catch (error: Exception) {
                if (error is CancellationException) throw error
                _uiState.update {
                    it.copy(errorMessage = error.toUserMessage(R.string.list_error_paste_failed))
                }
            }
        }
    }

    private suspend fun showPastedReading() {
        val localIds = pendingPaste.takeIf { it.isNotEmpty() } ?: return
        val reading = repository.pastedReading(localIds) ?: return
        pendingPaste = emptyList()
        val added = uiPlural(R.plurals.count_items, localIds.size)
        _uiState.update {
            it.copy(
                notice = if (reading.unknownRemoteIds.isEmpty()) {
                    uiText(R.string.list_paste_notice_all, added)
                } else {
                    uiPlural(
                        R.plurals.list_paste_notice_unknown,
                        reading.unknownRemoteIds.size,
                        added,
                        reading.recognized,
                        reading.unknownRemoteIds.size
                    )
                },
                pastedUnknownIds = reading.unknownRemoteIds
            )
        }
    }

    fun prepareMatching(onReady: (Long) -> Unit) {
        viewModelScope.launch {
            _uiState.update {
                it.copy(
                    isSyncing = true,
                    errorMessage = null,
                    notice = null
                )
            }
            try {
                val listId = repository.synchronizePending()
                _uiState.update {
                    it.copy(
                        isSyncing = false,
                        isOffline = false
                    )
                }
                onReady(listId)
            } catch (error: ItemSyncValidationException) {
                _uiState.update {
                    it.copy(
                        isSyncing = false,
                        isOffline = false,
                        skippedItems = SkippedItems(error.listId, error.itemNames)
                    )
                }
            } catch (error: Exception) {
                if (error is CancellationException) throw error
                syncScheduler.enqueue()
                _uiState.update {
                    it.copy(
                        isSyncing = false,
                        isOffline = error is IOException,
                        errorMessage = error.toUserMessage(
                            R.string.list_error_matching_needs_server
                        )
                    )
                }
            }
        }
    }

    /** The shopper chose to calculate with the rows the server accepted. */
    fun calculateWithoutSkipped(onReady: (Long) -> Unit) {
        val skipped = _uiState.value.skippedItems ?: return
        _uiState.update { it.copy(skippedItems = null) }
        onReady(skipped.listId)
    }

    fun dismissSkipped() {
        _uiState.update { it.copy(skippedItems = null) }
    }

    fun clearMessage() {
        _uiState.update { it.copy(errorMessage = null, notice = null) }
    }

    fun clearNotice() {
        _uiState.update { it.copy(notice = null) }
    }

    /** Stavka iz Akcija pamti porodicu, a cene se gledaju po proizvodu iz nje. */
    fun openFamilyPrices(productFamilyId: Long, onOpen: (Long) -> Unit) {
        viewModelScope.launch {
            val productId = try {
                repository.productInFamily(productFamilyId)
            } catch (error: CancellationException) {
                throw error
            } catch (_: Exception) {
                null
            }
            if (productId != null) {
                onOpen(productId)
            } else {
                _uiState.update { it.copy(errorMessage = uiText(R.string.list_error_prices_unavailable)) }
            }
        }
    }

    /**
     * Undoes a delete by creating the item again through the normal path, so
     * it syncs like any new item even if the delete already reached the server.
     */
    fun restoreItem(item: DraftItemEntity) {
        mutate { repository.addItem(item.asInput()) }
    }

    /** Stepper na spisku: isto što i izmena količine u uređivaču stavke. */
    fun changeQuantity(item: DraftItemEntity, quantity: Double) {
        mutate { repository.updateItem(item, item.asInput(quantity)) }
    }

    /** Prva stavka dobija zbir, ostale se brišu; sve ide serveru kao obična izmena i brisanje. */
    fun mergeDuplicates(items: List<DraftItemEntity>, merged: DraftItemEntity) {
        mutate {
            repository.updateItem(items.first(), merged.asInput())
            items.drop(1).forEach { repository.deleteItem(it) }
            _uiState.update { it.copy(notice = uiText(R.string.list_notice_merged, merged.name)) }
        }
    }

    /** „Spoji sve“: svaka grupa kao jedno „Spoji“, u jednoj izmeni spiska. */
    internal fun mergeAllDuplicates(groups: List<DuplicateGroup>) {
        val mergeable = groups.filter { it.merged != null }
        if (mergeable.isEmpty()) return
        mutate {
            mergeable.forEach { group ->
                repository.updateItem(group.items.first(), group.merged!!.asInput())
                group.items.drop(1).forEach { repository.deleteItem(it) }
            }
            _uiState.update {
                it.copy(notice = uiPlural(R.plurals.list_notice_merged_all, mergeable.size, mergeable.size))
            }
        }
    }

    private fun DraftItemEntity.asInput(newQuantity: Double = quantity): DraftItemInput {
        val rule = ShoppingItemRuleDto.valueOf(matchingRule)
        return DraftItemInput(
            name = name,
            rawInput = rawInput,
            // The server writes its match into these same columns, so
            // keep only what the rule allows, as the editor would.
            barcode = barcode.takeIf { rule == ShoppingItemRuleDto.EXACT_PRODUCT },
            canonicalProductId = canonicalProductId.takeIf { rule == ShoppingItemRuleDto.EXACT_PRODUCT },
            productFamilyId = productFamilyId.takeIf { rule == ShoppingItemRuleDto.PRODUCT_FAMILY },
            quantity = newQuantity,
            matchingRule = rule,
            category = category,
            requiredBrand = requiredBrand,
            minPackageQuantity = minPackageQuantity,
            maxPackageQuantity = maxPackageQuantity,
            requiredBaseUnit = requiredBaseUnit,
            targetQuantity = targetQuantity
        )
    }

    private fun mutate(
        onSaved: () -> Unit = {},
        action: suspend () -> Unit
    ) {
        viewModelScope.launch {
            try {
                action()
                onSaved()
                _uiState.update { it.copy(errorMessage = null) }
                synchronizeSilently()
            } catch (error: Exception) {
                _uiState.update {
                    it.copy(errorMessage = error.toUserMessage(R.string.list_error_change_not_saved))
                }
            }
        }
    }

    private suspend fun synchronizeSilently() {
        syncScheduler.enqueue()
        try {
            repository.synchronizePending()
            _uiState.update { it.copy(isOffline = false, errorMessage = null) }
        } catch (error: Exception) {
            if (error is CancellationException) throw error
            _uiState.update { it.copy(
                isOffline = error is IOException,
                errorMessage = if (error is IOException) null
                    else error.toUserMessage(R.string.list_error_sync_failed)
            ) }
        }
    }

}

data class MatchingUiState(
    val isLoading: Boolean = true,
    val isResolving: Boolean = false,
    val result: ShoppingListMatchingDto? = null,
    val errorMessage: UiText? = null
)

@HiltViewModel
class MatchingViewModel @Inject constructor(
    savedStateHandle: SavedStateHandle,
    private val repository: ShoppingRepository
) : ViewModel() {
    val listId: Long = requireNotNull(
        savedStateHandle.get<Long>("listId")
    )

    private val _uiState = MutableStateFlow(MatchingUiState())
    val uiState: StateFlow<MatchingUiState> = _uiState.asStateFlow()

    init {
        load()
    }

    fun load() {
        viewModelScope.launch {
            _uiState.value = MatchingUiState(isLoading = true)
            _uiState.value = try {
                MatchingUiState(
                    isLoading = false,
                    result = repository.matchItems()
                )
            } catch (error: Exception) {
                MatchingUiState(
                    isLoading = false,
                    errorMessage = error.toUserMessage(
                        R.string.match_error_load_failed
                    )
                )
            }
        }
    }

    fun confirm(
        item: ShoppingItemMatchResultDto,
        candidate: ProductCandidateDto?
    ) {
        viewModelScope.launch {
            _uiState.update { it.copy(isResolving = true, errorMessage = null) }
            try {
                val current = _uiState.value.result
                repository.resolveMatch(
                    listId = current?.listId ?: listId,
                    itemId = item.itemId,
                    candidate = candidate
                )
                val refreshed = repository.rematchItem(current, item.itemId)
                _uiState.value = MatchingUiState(
                    isLoading = false,
                    result = refreshed
                )
            } catch (error: Exception) {
                _uiState.update {
                    it.copy(
                        isResolving = false,
                        errorMessage = error.toUserMessage(
                            R.string.match_error_confirm_not_saved
                        )
                    )
                }
            }
        }
    }

    suspend fun requestedPackages(itemId: Long) = repository.requestedPackages(itemId)

    /** „Izaberi iz pretrage": [onDone] dobija grešku ili null kad je sačuvano. */
    fun pickFromSearch(
        item: ShoppingItemMatchResultDto,
        product: rs.pametnakupovina.app.data.network.CanonicalProductSearchItemDto,
        packages: Double,
        onDone: (UiText?) -> Unit
    ) {
        viewModelScope.launch {
            _uiState.update { it.copy(isResolving = true, errorMessage = null) }
            try {
                val refreshed = repository.pickFromSearch(_uiState.value.result, item.itemId, product, packages)
                _uiState.value = MatchingUiState(isLoading = false, result = refreshed)
                onDone(null)
            } catch (error: kotlinx.coroutines.CancellationException) {
                throw error
            } catch (error: Exception) {
                _uiState.update { it.copy(isResolving = false) }
                onDone(error.toUserMessage(R.string.match_error_confirm_not_saved))
            }
        }
    }

    fun useAsFlexible(item: ShoppingItemMatchResultDto) {
        viewModelScope.launch {
            _uiState.update { it.copy(isResolving = true, errorMessage = null) }
            try {
                val refreshed = repository.convertToFlexible(
                    current = _uiState.value.result,
                    itemId = item.itemId
                )
                _uiState.value = MatchingUiState(
                    isLoading = false,
                    result = refreshed
                )
            } catch (error: Exception) {
                _uiState.update {
                    it.copy(
                        isResolving = false,
                        errorMessage = error.toUserMessage(
                            R.string.match_error_flexible_failed
                        )
                    )
                }
            }
        }
    }
}

data class RecommendationUiState(
    val isLoading: Boolean = false,
    val result: ShoppingRecommendationDto? = null,
    val errorMessage: UiText? = null,
    // „Samo radnje do 1 km" posle plana peške dužeg od pola sata.
    val nearOnly: Boolean = false
)

@HiltViewModel
class CalculationSessionViewModel @Inject constructor(
    private val locationProvider: FusedLocationProvider
) : ViewModel() {
    private val _location = MutableStateFlow<Pair<Double, Double>?>(null)
    val location: StateFlow<Pair<Double, Double>?> = _location.asStateFlow()

    /** Adresa polazne tačke; za ručno upisane koordinate traži se naknadno. */
    private val _originLabel = MutableStateFlow<String?>(null)
    val originLabel: StateFlow<String?> = _originLabel.asStateFlow()
    private var labelLookup: Job? = null

    fun useLocation(latitude: Double, longitude: Double, label: String? = null) {
        _location.value = latitude to longitude
        _originLabel.value = label
        labelLookup?.cancel()
        if (label == null) {
            labelLookup = viewModelScope.launch {
                _originLabel.value = locationProvider.addressOf(Coordinates(latitude, longitude))
            }
        }
    }
}

@HiltViewModel
class RecommendationViewModel @Inject constructor(
    private val repository: ShoppingRepository,
    private val travelModes: TravelModeStore
) : ViewModel() {
    private val _uiState = MutableStateFlow(RecommendationUiState())
    val uiState: StateFlow<RecommendationUiState> = _uiState.asStateFlow()

    suspend fun alternativeQuery(itemId: Long) = repository.alternativeQuery(itemId)

    suspend fun requestedPackages(itemId: Long) = repository.requestedPackages(itemId)

    /** „Pogrešan proizvod": odbijanje se pamti, a [onRejected] otvara izbor zamene. */
    fun rejectPlannedProduct(listId: Long, item: RecommendationItemDto, onRejected: (UiText?) -> Unit) {
        viewModelScope.launch {
            try {
                repository.rejectPlannedProduct(listId, item.itemId, item.productName)
                onRejected(null)
            } catch (error: kotlinx.coroutines.CancellationException) {
                throw error
            } catch (error: Exception) {
                onRejected(error.toUserMessage(R.string.list_error_replacement_not_saved))
            }
        }
    }

    /** „Uzmi slično": stavka postaje „bilo koji brend" i plan se računa ponovo. */
    fun useSimilar(listId: Long, itemId: Long, kind: String, latitude: Double, longitude: Double) {
        viewModelScope.launch {
            try {
                repository.replaceWithSimilar(itemId, kind)
                _uiState.value = RecommendationUiState(isLoading = true)
                _uiState.value = RecommendationUiState(
                    result = repository.getRecommendations(listId, latitude, longitude,
                        walking = travelModes.isWalking(), radiusMeters = nearOnlyRadius()),
                    nearOnly = nearOnlyRadius() != null
                )
                loadUnlocated(latitude, longitude)
            } catch (error: kotlinx.coroutines.CancellationException) { throw error }
            catch (error: Exception) {
                _uiState.value = RecommendationUiState(
                    errorMessage = error.toUserMessage(R.string.list_error_replacement_not_saved)
                )
            }
        }
    }

    fun replaceAlternative(listId: Long,itemId: Long,
        product: rs.pametnakupovina.app.data.network.CanonicalProductSearchItemDto,
        packages: Double,latitude: Double,longitude: Double,onDone: (UiText?) -> Unit) {
        viewModelScope.launch {
            var savedLocally = false
            try {
                repository.replaceWithAlternative(itemId,product,packages)
                savedLocally = true
                // The displayed allocation no longer describes the edited list.
                _uiState.value = RecommendationUiState(isLoading = true)
                val result = repository.getRecommendations(listId, latitude, longitude,
                    walking = travelModes.isWalking(), radiusMeters = nearOnlyRadius())
                _uiState.value=RecommendationUiState(result=result, nearOnly = nearOnlyRadius() != null)
                loadUnlocated(latitude, longitude)
                onDone(null)
            } catch(error: kotlinx.coroutines.CancellationException) { throw error }
            catch(error: Exception) {
                val message = if (savedLocally) {
                    uiText(R.string.list_error_replacement_saved_no_plan)
                } else {
                    error.toUserMessage(R.string.list_error_replacement_not_saved)
                }
                if (savedLocally) _uiState.value = RecommendationUiState(errorMessage = message)
                onDone(message)
            }
        }
    }

    // The screen asks again each time it comes back into view; plans already
    // worked out for the same list, place and way of travel are shown as they are.
    private var loadedFor: Pair<List<Any>, Long>? = null

    /** Isto mesto i spisak, ali plan računat po drugoj ceni vremena i stajanja. */
    fun recalculate(listId: Long, latitude: Double, longitude: Double) {
        loadedFor = null
        load(listId, latitude, longitude)
    }

    private var nearOnly = false

    private suspend fun nearOnlyRadius(): Int? = if (nearOnly && travelModes.isWalking()) NEAR_ONLY_METERS else null

    /** „Samo radnje do 1 km" ili nazad na sve u blizini; plan se računa ponovo. */
    fun setNearOnly(listId: Long, latitude: Double, longitude: Double, on: Boolean) {
        nearOnly = on
        load(listId, latitude, longitude)
    }

    fun load(listId: Long, latitude: Double, longitude: Double) {
        viewModelScope.launch {
            val walking = travelModes.isWalking()
            val radius = nearOnlyRadius()
            // Cena vremena i stajanja može da se promeni i iz menija dok je plan u pozadini.
            val key: List<Any> = listOf(listId, latitude, longitude, walking, radius ?: 0, repository.tripCostsVersion.value)
            val loaded = loadedFor
            if (_uiState.value.result != null && loaded != null && loaded.first == key &&
                System.currentTimeMillis() - loaded.second < REMEMBERED_FOR_MILLIS
            ) return@launch
            loadedFor = null
            _uiState.value = RecommendationUiState(isLoading = true)
            _uiState.value = try {
                RecommendationUiState(
                    isLoading = false,
                    result = repository.getRecommendations(
                        listId = listId,
                        latitude = latitude,
                        longitude = longitude,
                        walking = walking,
                        radiusMeters = radius
                    ),
                    nearOnly = radius != null
                ).also { loadedFor = key to System.currentTimeMillis() }
            } catch (error: Exception) {
                RecommendationUiState(
                    isLoading = false,
                    errorMessage = error.toUserMessage(
                        R.string.list_error_recommendations_unavailable
                    )
                )
            }
            loadUnlocated(latitude, longitude)
        }
    }

    /**
     * Lanci bez adresa stižu posle plana: najveći su deo računanja, a samo
     * se porede. Ako ne stignu, plan ostaje bez tog odeljka.
     */
    private fun loadUnlocated(latitude: Double? = null, longitude: Double? = null) {
        val result = _uiState.value.result ?: return
        viewModelScope.launch {
            val options = try {
                repository.getUnlocatedPriceOptions(result.listId, result.requestedDate, latitude, longitude)
            } catch (error: kotlinx.coroutines.CancellationException) {
                throw error
            } catch (error: Exception) {
                return@launch
            }
            _uiState.update { state ->
                if (state.result === result) state.copy(result = result.copy(unlocatedPriceOptions = options)) else state
            }
        }
    }
}

/**
 * What went wrong, for the shopper. The server's own reason is shown as it is
 * written; everything else comes from string resources, with [fallback] when
 * nothing more specific is known.
 */
internal fun Throwable.toUserMessage(@StringRes fallback: Int): UiText = when (this) {
    // Bez mreže kažemo to, ne „nije dostupno“ (test 11.12.2026); spor server ostaje opšta poruka.
    is java.net.UnknownHostException, is java.net.ConnectException, is java.net.NoRouteToHostException ->
        uiText(R.string.error_offline)
    is IOException -> uiText(fallback)
    is UserFacingException -> text
    is HttpException -> serverMessage()?.takeIf { code() == 400 || code() == 422 }?.asUiText() ?: when (code()) {
        400 -> uiText(R.string.error_check_input)
        401, 403 -> uiText(R.string.error_list_not_available)
        404 -> uiText(R.string.error_list_or_item_gone)
        // Preopterećen server (503) ili previše zahteva (429): nije kvar,
        // prolazi za nekoliko sekundi.
        429, 503 -> uiText(R.string.error_server_busy)
        in 500..599 -> uiText(R.string.error_server_problem)
        else -> uiText(fallback)
    }
    is IllegalArgumentException -> message?.asUiText() ?: uiText(fallback)
    else -> uiText(fallback)
}

private const val RETURN_REFRESH_INTERVAL_MS = 30_000L
private const val REMEMBERED_FOR_MILLIS = 10 * 60 * 1000L

/** „Samo radnje do 1 km": nudi se kad je plan peške duži od pola sata. */
internal const val NEAR_ONLY_METERS = 1_000
internal const val LONG_WALK_SECONDS = 30 * 60L

private const val HOUSEHOLD_POLL_MS = 15_000L
