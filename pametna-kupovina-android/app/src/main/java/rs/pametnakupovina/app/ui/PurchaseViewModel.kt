package rs.pametnakupovina.app.ui

import androidx.annotation.StringRes
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.launch
import rs.pametnakupovina.app.R
import rs.pametnakupovina.app.data.household.TripSharing
import rs.pametnakupovina.app.data.purchase.*
import rs.pametnakupovina.app.data.network.*
import rs.pametnakupovina.app.text.UiText
import rs.pametnakupovina.app.text.UserFacingException
import rs.pametnakupovina.app.text.uiText

@HiltViewModel
class PurchaseViewModel @Inject constructor(
    private val repository: PurchaseRepository,
    private val missingReporter: MissingProductReporter,
    private val listClearer: ShoppingListClearer,
    private val listItems: ShoppingListItems,
    private val tripSharing: TripSharing = TripSharing.None
) : ViewModel() {
    /** Glavni spisak kakav je sada; null dok se ne učita, da se dugme ne pojavi pa nestane. */
    val listEntries = listItems.observe()
        .catch { emit(emptyList()) }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)
    private val _sessions = MutableStateFlow<List<rs.pametnakupovina.app.data.local.PurchaseSessionSummary>>(emptyList())
    val sessions = _sessions.asStateFlow()
    private val _session = MutableStateFlow<PurchaseSession?>(null)
    val session = _session.asStateFlow()
    private var observeJob: kotlinx.coroutines.Job? = null
    private val _message = MutableStateFlow<UiText?>(null)
    val message = _message.asStateFlow()
    private val _createdId = MutableStateFlow<String?>(null)
    val createdId = _createdId.asStateFlow()
    private val _saving = MutableStateFlow(false)
    val saving = _saving.asStateFlow()
    private val _activePurchase = MutableStateFlow<PurchaseSession?>(null)
    val activePurchase = _activePurchase.asStateFlow()
    private val _activeLoaded = MutableStateFlow(false)
    val activeLoaded = _activeLoaded.asStateFlow()
    private var activeJob: kotlinx.coroutines.Job? = null

    fun watchActive(listId: Long) {
        activeJob?.cancel()
        _activePurchase.value = null
        _activeLoaded.value = false
        activeJob = viewModelScope.launch {
            repository.observeActive(listId)
                .catch { _message.value = it.userText(R.string.purchase_error_active_unavailable) }
                .collect { _activePurchase.value = it; _activeLoaded.value = true }
        }
    }

    init {
        viewModelScope.launch {
            repository.sessions.catch { _message.value = it.userText(R.string.purchase_error_sessions_unavailable) }
                .collect { _sessions.value = it }
        }
    }

    fun load(id: String) {
        observeJob?.cancel()
        _session.value = null
        observeJob = viewModelScope.launch {
            repository.observe(id).catch { _message.value = it.userText(R.string.purchase_error_session_unavailable) }
                .collect { _session.value = it }
        }
    }

    fun consumeNavigation() { _createdId.value = null }
    fun start(result: ShoppingRecommendationDto, scenario: OptimizationScenarioDto, createNew: Boolean = false) {
        if (_saving.value || _createdId.value != null) return
        _saving.value = true
        action {
            try { _createdId.value = repository.start(result, scenario, createNew) }
            finally { _saving.value = false }
        }
    }

    fun status(id: String, itemId: Long, status: PurchaseStatus) = action {
        repository.update(id, itemId) { it.copy(status = status, boughtPackages = if (status == PurchaseStatus.TO_BUY) 0.0 else it.boughtPackages) }
    }
    fun details(id: String, itemId: Long, progress: PurchaseItemProgress, onSaved: () -> Unit = {}) = action {
        repository.update(id, itemId) { progress }
        onSaved()
    }
    /** „Poništi": stavka se vraća tačno kakva je bila, sa delimičnom količinom i napomenom. */
    fun restore(id: String, itemId: Long, previous: PurchaseItemProgress) = action {
        repository.update(id, itemId) { previous }
    }

    /** „Ne treba više": stavka nestaje sa glavnog spiska, a u kupovini se sklanja kao preskočena. */
    fun removeFromList(id: String, itemId: Long) = action {
        listItems.remove(setOf(itemId))
        repository.update(id, itemId) { it.copy(status = PurchaseStatus.SKIPPED, removedFromList = true) }
    }

    /** Posle računa ili završetka: sa spiska odlazi samo kupljeno, ostalo čeka sledeću kupovinu. */
    fun removeBought(itemIds: Set<Long>, onDone: (Int) -> Unit = {}) = action {
        listItems.remove(itemIds)
        onDone(itemIds.size)
    }

    fun archive(id: String, archived: Boolean) = action {
        repository.archive(id, archived)
        if (archived) {
            // Ukućani čuju kako se završilo; bez mreže servis to javi sam kad stigne.
            tripJob?.cancel()
            runCatching { tripSharing.end() }
        }
    }

    /** Posle kupovine: spisak se prazni, a kupac ide na njega da počne nov. */
    fun startNewList(onDone: () -> Unit) = action {
        listClearer.clearList()
        onDone()
    }

    /** Jednim dodirom: „nema u prodavnici" ide serveru, a stavka pamti da je javljeno. */
    fun reportMissing(id: String, item: RecommendationItemDto) {
        val canonicalProductId = item.canonicalProductId ?: return
        val retailerProductId = item.retailerProductId ?: return
        val storeId = item.storeId ?: return
        viewModelScope.launch {
            _message.value = null
            try {
                missingReporter.report(canonicalProductId, retailerProductId, storeId)
                repository.update(id, item.itemId) { it.copy(reportedMissing = true) }
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                _message.value = error.userText(R.string.purchase_report_missing_failed)
            }
        }
    }

    /** Ko je u domaćinstvu dodao koju stavku, za oznaku „od Tate". */
    val addedBy = tripSharing.addedBy

    /** Štiklira stavku koju je ukućanin dodao posle plana. */
    fun extraBought(id: String, itemId: Long, bought: Boolean) = action {
        repository.setExtraBought(id, itemId, bought)
    }

    private var tripJob: kotlinx.coroutines.Job? = null
    private var tripStartedFor: String? = null
    private var tripStarting = false

    /**
     * Kupovina je otvorena: ukućani vide ko je u kojoj radnji i dokle je
     * stigao. Najava ide jednom po kupovini, napredak posle svake promene
     * (sa malim zastojem, da deset brzih štikliranja bude jedan poziv).
     */
    fun shareTrip(session: PurchaseSession) {
        if (session.archivedAt != null || tripStarting) return
        if (tripStartedFor != session.id) {
            tripStarting = true
            viewModelScope.launch {
                try {
                    if (tripSharing.start(session)) tripStartedFor = session.id
                } catch (error: CancellationException) {
                    throw error
                } catch (_: Exception) {
                    // Bez mreže: pokušava se pri sledećoj promeni.
                } finally {
                    tripStarting = false
                }
            }
            return
        }
        tripJob?.cancel()
        tripJob = viewModelScope.launch {
            kotlinx.coroutines.delay(1_500)
            try {
                tripSharing.update(session)
            } catch (error: CancellationException) {
                throw error
            } catch (_: Exception) {
                // Servis javlja napredak na dva minuta, i kad mreža dođe.
            }
        }
    }

    private fun action(block: suspend () -> Unit) {
        viewModelScope.launch {
            _message.value = null
            try { block() }
            catch (error: CancellationException) { throw error }
            catch (error: Exception) { _message.value = error.userText(R.string.purchase_error_save_failed) }
        }
    }

    /** The refusal the shopper can act on, or [fallback] for anything else. */
    private fun Throwable.userText(@StringRes fallback: Int): UiText =
        (this as? UserFacingException)?.text ?: uiText(fallback)
}
