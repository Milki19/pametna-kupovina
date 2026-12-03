package rs.pametnakupovina.app.ui

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import rs.pametnakupovina.app.data.DraftItemInput
import rs.pametnakupovina.app.data.ShoppingRepository
import rs.pametnakupovina.app.data.network.HabitDto
import rs.pametnakupovina.app.data.network.ReceiptDto
import rs.pametnakupovina.app.data.network.ReceiptItemDto
import rs.pametnakupovina.app.data.network.ShoppingItemRuleDto
import rs.pametnakupovina.app.sync.SyncScheduler

/**
 * Nazivi stavki na spisku, bez sinhronizacije — to već radi
 * ShoppingListViewModel kad se otvori Moj spisak — i dodavanje navike na spisak.
 */
@HiltViewModel
class DashboardViewModel @Inject constructor(
    private val repository: ShoppingRepository,
    private val syncScheduler: SyncScheduler
) : ViewModel() {

    val listItemNames: StateFlow<List<String>> = repository.draftItems
        .map { items -> items.map { it.name } }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    /** Porodice proizvoda koje su već na spisku, za „Na spisku" uz naviku. */
    val familiesOnList: StateFlow<Set<Long>> = repository.draftItems
        .map { items -> items.mapNotNullTo(mutableSetOf()) { it.productFamilyId } }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptySet())

    /** Kao „Na spisak" u Akcijama: proizvod, a plan bira najjeftiniju radnju. */
    fun addHabitToList(habit: HabitDto) {
        viewModelScope.launch {
            try {
                repository.addItem(
                    DraftItemInput(
                        name = habit.name,
                        rawInput = habit.name,
                        productFamilyId = habit.productFamilyId,
                        quantity = 1.0,
                        matchingRule = ShoppingItemRuleDto.PRODUCT_FAMILY
                    )
                )
                syncScheduler.enqueue()
            } catch (error: CancellationException) {
                throw error
            } catch (_: Exception) {
                // Stavka se čuva na telefonu; ako ni to ne uspe, dugme ostaje „Na spisak".
            }
        }
    }

    private val _openReceipt = MutableStateFlow<OpenReceipt?>(null)

    /** Račun otvoren iz Potrošnje, sa stavkama za „Na spisak". */
    val openReceipt: StateFlow<OpenReceipt?> = _openReceipt.asStateFlow()

    fun openReceipt(receipt: ReceiptDto) {
        _openReceipt.value = OpenReceipt(receipt, loading = true)
        viewModelScope.launch {
            val loaded = try {
                repository.receipt(receipt.id)
            } catch (error: CancellationException) {
                throw error
            } catch (_: Exception) {
                null
            }
            _openReceipt.value = _openReceipt.value
                ?.takeIf { it.receipt.id == receipt.id }
                ?.copy(receipt = loaded ?: receipt, loading = false, failed = loaded == null)
        }
    }

    fun closeReceipt() {
        _openReceipt.value = null
    }

    /**
     * Stavka sa računa na spisak. Prepoznata ide kao proizvod, pa plan i dalje
     * bira najjeftiniju radnju; neprepoznata kao nalepljen red, koji server
     * pročita kao i svaki drugi.
     */
    fun addReceiptLine(item: ReceiptItemDto) {
        val open = _openReceipt.value ?: return
        _openReceipt.value = open.copy(added = open.added + item.lineNumber)
        viewModelScope.launch {
            try {
                if (item.productFamilyId != null) {
                    repository.addItem(receiptLineInput(item))
                } else {
                    repository.pasteItems(item.name)
                }
                syncScheduler.enqueue()
            } catch (error: CancellationException) {
                throw error
            } catch (_: Exception) {
                _openReceipt.value = _openReceipt.value?.let { it.copy(added = it.added - item.lineNumber) }
            }
        }
    }

    /** Ceo račun ponovo: sve stavke koje još nisu na spisku. */
    fun addWholeReceipt(familiesOnList: Set<Long>) {
        val open = _openReceipt.value ?: return
        val left = open.receipt.items.filter { item ->
            item.lineNumber !in open.added &&
                (item.productFamilyId == null || item.productFamilyId !in familiesOnList)
        }
        if (left.isEmpty()) return
        _openReceipt.value = open.copy(added = open.added + left.map { it.lineNumber })
        viewModelScope.launch {
            try {
                // Isti proizvod dvaput na računu je jedna stavka na spisku.
                left.filter { it.productFamilyId != null }
                    .distinctBy { it.productFamilyId }
                    .forEach { repository.addItem(receiptLineInput(it)) }
                left.filter { it.productFamilyId == null }
                    .joinToString("\n") { it.name }
                    .takeIf(String::isNotBlank)
                    ?.let { repository.pasteItems(it) }
                syncScheduler.enqueue()
            } catch (error: CancellationException) {
                throw error
            } catch (_: Exception) {
                // Ono što je sačuvano na telefonu ostaje; ostalo kupac doda ponovo.
            }
        }
    }

    data class OpenReceipt(
        val receipt: ReceiptDto,
        val loading: Boolean = false,
        val failed: Boolean = false,
        /** Redovi računa dodati sa ovog ekrana. */
        val added: Set<Int> = emptySet()
    )
}

/**
 * Celi komadi sa računa kao količina (2 jogurta su 2), a meren artikal
 * (0,532 kg) kao jedan, kao i navika. Kasa jedinicu često piše u nazivu
 * („/KG"), pa se gleda i on.
 */
internal fun receiptLineInput(item: ReceiptItemDto): DraftItemInput {
    val unit = (item.unitOfMeasure ?: item.name.substringAfterLast('/', "")).trim().lowercase()
    val pieces = item.quantity
        .takeIf { unit !in WEIGHED_UNITS }
        ?.takeIf { it >= 1.0 && it == Math.floor(it) }
        ?.coerceAtMost(MOST_PIECES)
    return DraftItemInput(
        name = item.productName ?: item.name,
        rawInput = item.name,
        productFamilyId = item.productFamilyId,
        quantity = pieces ?: 1.0,
        matchingRule = ShoppingItemRuleDto.PRODUCT_FAMILY
    )
}

private val WEIGHED_UNITS = setOf("kg", "g", "l", "lit", "кг", "л")
private const val MOST_PIECES = 20.0
