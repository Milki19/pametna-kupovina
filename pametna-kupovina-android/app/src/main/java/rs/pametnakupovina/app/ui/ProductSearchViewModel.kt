package rs.pametnakupovina.app.ui

import android.content.Context
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import rs.pametnakupovina.app.R
import rs.pametnakupovina.app.data.BarcodeScanner
import rs.pametnakupovina.app.data.ShoppingRepository
import rs.pametnakupovina.app.location.Coordinates
import rs.pametnakupovina.app.location.FusedLocationProvider
import rs.pametnakupovina.app.data.network.CanonicalProductSearchItemDto
import rs.pametnakupovina.app.data.network.UsualProductDto
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async
import rs.pametnakupovina.app.text.UiText

data class ProductSearchUiState(
    val query: String = "",
    val correctedQuery: String? = null,
    val page: Int = 0,
    val isSearching: Boolean = false,
    val isLoadingMore: Boolean = false,
    val results: List<CanonicalProductSearchItemDto> = emptyList(),
    val totalElements: Long = 0,
    val hasNext: Boolean = false,
    val errorMessage: UiText? = null,
    val includeWithoutPrice: Boolean = false,
    // Samo proizvodi koje neki lanac danas prodaje na akciji.
    val onlyOnSale: Boolean = false,
    // Pretraga je znala gde je kupac, pa „nema u blizini" nešto znači.
    val locationKnown: Boolean = false,
    // „Obično kupuješ": sa kupčevih računa, poseban red iznad rezultata.
    // Rezultati i cene ispod ostaju isti za sve.
    val usual: List<UsualProductDto> = emptyList()
)

@HiltViewModel
class ProductSearchViewModel @Inject constructor(
    private val repository: ShoppingRepository,
    private val scanner: BarcodeScanner,
    private val locationProvider: FusedLocationProvider
) : ViewModel() {

    // Jednom po otvaranju pretrage: proizvodi iz prodavnica u blizini idu prvi.
    private var near: Coordinates? = null
    private var nearAsked = false

    private suspend fun near(): Coordinates? {
        if (!nearAsked) {
            nearAsked = true
            near = locationProvider.roughLocation()
        }
        return near
    }

    private val _uiState = MutableStateFlow(ProductSearchUiState())
    val uiState: StateFlow<ProductSearchUiState> = _uiState.asStateFlow()

    private var searchJob: Job? = null

    /**
     * Barkod sa police, za pretragu koja ga već prepoznaje. Null kad kupac
     * odustane ili kamera ne pročita kod — tada se ništa ne menja.
     */
    suspend fun scanBarcode(activityContext: Context): String? = try {
        scanner.anyBarcode(activityContext).value
    } catch (error: CancellationException) {
        throw error
    } catch (_: Exception) {
        null
    }

    fun includeWithoutPrice(include: Boolean) {
        _uiState.value = _uiState.value.copy(includeWithoutPrice=include)
        updateQuery(_uiState.value.query)
    }

    fun onlyOnSale(only: Boolean) {
        _uiState.value = _uiState.value.copy(onlyOnSale = only)
        updateQuery(_uiState.value.query)
    }

    fun updateQuery(query: String) {
        searchJob?.cancel()

        // Keep the editable text verbatim, including the space before the next
        // word. ShoppingRepository trims only the outgoing API query.
        val include = _uiState.value.includeWithoutPrice
        val onSale = _uiState.value.onlyOnSale
        if (!isSearchable(query)) {
            _uiState.value = ProductSearchUiState(query = query, includeWithoutPrice = include, onlyOnSale = onSale)
            return
        }

        _uiState.value = ProductSearchUiState(
            query = query,
            includeWithoutPrice = include,
            onlyOnSale = onSale,
            isSearching = true
        )
        searchJob = launchSearch(
            query = query,
            page = 0,
            append = false,
            debounce = true
        )
    }

    fun retry() {
        val query = _uiState.value.query
        if (!isSearchable(query)) return

        searchJob?.cancel()
        _uiState.value = _uiState.value.copy(
            isSearching = true,
            isLoadingMore = false,
            errorMessage = null
        )
        searchJob = launchSearch(query, page = 0, append = false)
    }

    fun loadNextPage() {
        val current = _uiState.value
        if (
            !current.hasNext ||
            current.isSearching ||
            current.isLoadingMore
        ) {
            return
        }

        searchJob?.cancel()
        _uiState.value = current.copy(
            isLoadingMore = true,
            errorMessage = null
        )
        searchJob = launchSearch(
            query = current.query,
            page = current.page + 1,
            append = true
        )
    }

    fun clear() {
        searchJob?.cancel()
        searchJob = null
        _uiState.value = ProductSearchUiState()
    }

    private fun launchSearch(
        query: String,
        page: Int,
        append: Boolean,
        debounce: Boolean = false
    ): Job = viewModelScope.launch {
        val include = _uiState.value.includeWithoutPrice
        val onSale = _uiState.value.onlyOnSale
        if (debounce) delay(DEBOUNCE_MILLIS)

        try {
            val where = near()
            // Samo uz prvu stranu obične pretrage; bez računa ili mreže red
            // jednostavno ne postoji, a pretraga radi kao i pre.
            val usual: Deferred<List<UsualProductDto>>? = if (page == 0 && !append && !onSale) {
                async {
                    try {
                        repository.usualProducts(query, where)
                    } catch (error: CancellationException) {
                        throw error
                    } catch (_: Exception) {
                        emptyList()
                    }
                }
            } else {
                null
            }
            val response = repository.searchProducts(
                query = query,
                page = page,
                limit = PAGE_SIZE,
                includeWithoutPrice = include,
                near = where,
                onSale = onSale
            )
            val usualNow = when {
                usual != null -> usual.await()
                append -> _uiState.value.usual
                else -> emptyList()
            }
            if (!stillAsked(query, include, onSale)) return@launch

            _uiState.value = ProductSearchUiState(
                query = query,
                correctedQuery = response.correctedQuery,
                includeWithoutPrice = include,
                onlyOnSale = onSale,
                page = response.page,
                results = if (append) {
                    (_uiState.value.results + response.items)
                        .distinctBy {
                            it.productFamilyId ?: it.canonicalProductId
                        }
                } else {
                    response.items
                },
                totalElements = response.totalElements,
                hasNext = response.hasNext,
                locationKnown = response.nearbyChecked,
                usual = usualNow
            )
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            if (stillAsked(query, include, onSale)) {
                _uiState.value = _uiState.value.copy(
                    isSearching = false,
                    isLoadingMore = false,
                    errorMessage = error.toUserMessage(
                        R.string.picker_search_unavailable
                    )
                )
            }
        }
    }

    private fun stillAsked(query: String, include: Boolean, onSale: Boolean): Boolean =
        _uiState.value.let { it.query == query && it.includeWithoutPrice == include && it.onlyOnSale == onSale }

    // Two letters or digits, as the server asks: "m." alone matched nearly
    // the whole catalogue.
    private fun isSearchable(query: String): Boolean =
        query.count(Char::isLetterOrDigit) >= MIN_QUERY_LENGTH

    private companion object {
        const val MIN_QUERY_LENGTH = 2
        const val DEBOUNCE_MILLIS = 300L
        const val PAGE_SIZE = 10
    }
}
