package rs.pametnakupovina.app.data

import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
import okhttp3.RequestBody.Companion.toRequestBody
import retrofit2.HttpException
import rs.pametnakupovina.app.BuildConfig
import rs.pametnakupovina.app.data.local.DraftItemDao
import rs.pametnakupovina.app.data.local.DraftItemEntity
import rs.pametnakupovina.app.data.local.SyncState
import rs.pametnakupovina.app.data.market.MarketStore
import rs.pametnakupovina.app.data.network.AccountDeviceDto
import rs.pametnakupovina.app.data.network.AccountStateDto
import rs.pametnakupovina.app.data.network.AddLoyaltyCardRequestDto
import rs.pametnakupovina.app.data.network.HabitDto
import rs.pametnakupovina.app.data.network.UsualProductDto
import rs.pametnakupovina.app.location.Coordinates
import rs.pametnakupovina.app.data.network.JoinRequestDto
import rs.pametnakupovina.app.data.network.TripCostRequestDto
import rs.pametnakupovina.app.data.network.TripCostsDto
import rs.pametnakupovina.app.data.network.LoyaltyCardDto
import rs.pametnakupovina.app.data.network.NearbyStoreDto
import rs.pametnakupovina.app.data.network.ReceiptDto
import rs.pametnakupovina.app.data.network.ScanReceiptRequestDto
import rs.pametnakupovina.app.data.network.SpendingDto
import rs.pametnakupovina.app.data.network.GoogleSignInRequestDto
import rs.pametnakupovina.app.data.network.ProductCandidateDto
import rs.pametnakupovina.app.data.network.AddShoppingListItemRequestDto
import rs.pametnakupovina.app.data.network.CanonicalProductSearchPageDto
import rs.pametnakupovina.app.data.network.CanonicalProductDetailsDto
import rs.pametnakupovina.app.data.network.CreateShoppingListRequestDto
import rs.pametnakupovina.app.data.network.FlexibleItemConstraintsDto
import rs.pametnakupovina.app.data.network.PasteShoppingListItemsRequestDto
import rs.pametnakupovina.app.data.network.PasteShoppingListItemsResponseDto
import rs.pametnakupovina.app.data.network.serverMessage
import rs.pametnakupovina.app.data.network.ResolveShoppingItemMatchRequestDto
import rs.pametnakupovina.app.data.network.ShoppingApiService
import rs.pametnakupovina.app.data.network.ShoppingItemMatchActionDto
import rs.pametnakupovina.app.data.network.ShoppingItemRuleDto
import rs.pametnakupovina.app.data.network.ShoppingListItemDto
import rs.pametnakupovina.app.data.network.ShoppingListSummaryDto
import rs.pametnakupovina.app.data.network.ShoppingListMatchingDto
import rs.pametnakupovina.app.data.network.ShoppingRecommendationDto
import rs.pametnakupovina.app.data.network.UnlocatedPriceOptionDto
import rs.pametnakupovina.app.data.network.UpdateShoppingListItemRequestDto
import rs.pametnakupovina.app.data.preferences.ClientIdentityStore
import rs.pametnakupovina.app.R
import rs.pametnakupovina.app.text.UserFacingException
import rs.pametnakupovina.app.text.requireUser
import rs.pametnakupovina.app.text.requireUserNotNull
import rs.pametnakupovina.app.text.uiText

/** Same bounds as the server: "999999x hleb" priced a list at 39 million. */
internal const val MIN_ITEM_QUANTITY = 0.01
internal const val MAX_ITEM_QUANTITY = 999.0
internal const val MAX_TYPED_NAME_LENGTH = 80

internal fun hasLetter(name: String): Boolean = name.any(Char::isLetter)

internal fun isAllowedQuantity(quantity: Double): Boolean =
    quantity.isFinite() && quantity >= MIN_ITEM_QUANTITY && quantity <= MAX_ITEM_QUANTITY

data class DraftItemInput(
    val name: String,
    val rawInput: String? = null,
    val barcode: String? = null,
    val canonicalProductId: Long? = null,
    val productFamilyId: Long? = null,
    val quantity: Double,
    val matchingRule: ShoppingItemRuleDto,
    val category: String? = null,
    val requiredBrand: String? = null,
    val minPackageQuantity: Double? = null,
    val maxPackageQuantity: Double? = null,
    val requiredBaseUnit: String? = null,
    val targetQuantity: Double? = null
) {
    fun validated(): DraftItemInput {
        val typed = withoutEmoji(name)
        if (typed != name) return copy(name = typed).validated()
        requireUser(name.isNotBlank()) { uiText(R.string.list_error_name_required) }
        // A product picked from the catalogue keeps its own, sometimes longer, name.
        requireUser(
            canonicalProductId != null || productFamilyId != null || barcode != null ||
                name.trim().length <= MAX_TYPED_NAME_LENGTH
        ) {
            uiText(R.string.list_error_name_too_long)
        }
        // "%%%###" nije nešto što se kupuje; i server traži bar jedno slovo.
        requireUser(
            canonicalProductId != null || productFamilyId != null || barcode != null ||
                hasLetter(name)
        ) {
            uiText(R.string.list_error_name_no_letter)
        }
        requireUser(isAllowedQuantity(quantity)) {
            uiText(R.string.list_error_quantity_range)
        }
        requireUser(targetQuantity == null || (targetQuantity.isFinite() && targetQuantity > 0
            && matchingRule == ShoppingItemRuleDto.FLEXIBLE_CATEGORY
            && requiredBaseUnit in setOf("g", "ml", "piece", "kom", "komad"))) {
            uiText(R.string.list_error_target_quantity)
        }
        when (matchingRule) {
            ShoppingItemRuleDto.EXACT_PRODUCT -> {
                requireUser(productFamilyId == null) {
                    uiText(R.string.list_error_exact_no_family)
                }
            }

            ShoppingItemRuleDto.PRODUCT_FAMILY -> {
                requireUser(productFamilyId != null && productFamilyId > 0) {
                    uiText(R.string.list_error_family_required)
                }
                requireUser(canonicalProductId == null && barcode == null) {
                    uiText(R.string.list_error_family_no_barcode)
                }
            }

            ShoppingItemRuleDto.FLEXIBLE_CATEGORY -> {
                requireUser(canonicalProductId == null && productFamilyId == null) {
                    uiText(R.string.list_error_flexible_no_product)
                }
                requireUser(!category.isNullOrBlank()) {
                    uiText(R.string.list_error_flexible_category_required)
                }
                if (
                    minPackageQuantity != null &&
                    maxPackageQuantity != null
                ) {
                    requireUser(minPackageQuantity <= maxPackageQuantity) {
                        uiText(R.string.list_error_package_min_over_max)
                    }
                }
                requireUser(minPackageQuantity == null || minPackageQuantity > 0) {
                    uiText(R.string.list_error_package_min_positive)
                }
                requireUser(maxPackageQuantity == null || maxPackageQuantity > 0) {
                    uiText(R.string.list_error_package_max_positive)
                }
                // "Pakovanje od 6" alone was read as 6 ml or 6 g.
                requireUser(
                    (minPackageQuantity == null && maxPackageQuantity == null) ||
                        !requiredBaseUnit.isNullOrBlank()
                ) {
                    uiText(R.string.list_error_package_unit_required)
                }
            }
        }
        return copy(
            name = name.trim(),
            rawInput = rawInput?.trim()?.takeIf(String::isNotBlank),
            barcode = barcode?.trim()?.takeIf(String::isNotBlank),
            category = category?.trim()?.takeIf(String::isNotBlank),
            requiredBrand = requiredBrand?.trim()?.takeIf(String::isNotBlank),
            requiredBaseUnit = requiredBaseUnit
                ?.trim()
                ?.lowercase()
                ?.let { unit ->
                    when (unit) {
                        "kom", "komad" -> "piece"
                        else -> unit
                    }
                }
                ?.takeIf(String::isNotBlank)
                ?.also { unit ->
                    requireUser(unit in setOf("g", "ml", "piece")) {
                        uiText(R.string.list_error_unit_invalid)
                    }
                }
        )
    }
}

/** [recognized] stavki ima poznatu vrstu; ostale se traže po nazivu. */
data class PasteReading(val recognized: Int, val unknownRemoteIds: Set<Long>)

// Jedan za celu aplikaciju: ekran i ShoppingSyncWorker dele syncMutex, inače
// isti red šalju dva puta i server ga upiše dvaput.
@Singleton
class ShoppingRepository @Inject constructor(
    private val api: ShoppingApiService,
    private val dao: DraftItemDao,
    private val clientIdentityStore: ClientIdentityStore,
    private val marketStore: MarketStore
) {
    private val syncMutex = Mutex()

    val draftItems: Flow<List<DraftItemEntity>> = dao.observeVisibleItems()

    suspend fun loyaltyCards(): List<LoyaltyCardDto> = api.getLoyaltyCards()

    suspend fun addLoyaltyCard(
        name: String,
        cardNumber: String,
        barcodeFormat: String
    ): LoyaltyCardDto = api.addLoyaltyCard(
        AddLoyaltyCardRequestDto(name, cardNumber, barcodeFormat)
    )

    suspend fun deleteLoyaltyCard(cardId: Long) = api.deleteLoyaltyCard(cardId)

    suspend fun habits(limit: Int = 20): List<HabitDto> = api.getHabits(limit)

    suspend fun usualProducts(query: String, near: Coordinates? = null): List<UsualProductDto> =
        api.getUsualProducts(
            query = query.trim(),
            latitude = near?.latitude,
            longitude = near?.longitude
        )

    suspend fun scanReceipt(verificationUrl: String): ReceiptDto =
        api.scanReceipt(ScanReceiptRequestDto(verificationUrl))

    suspend fun scanReceiptFile(file: ReceiptFile): ReceiptDto =
        api.scanReceiptFile(
            MultipartBody.Part.createFormData(
                "file",
                if (file.mimeType == "application/pdf") "racun.pdf" else "racun.jpg",
                file.bytes.toRequestBody(file.mimeType.toMediaType())
            )
        )

    suspend fun receipts(limit: Int = 50): List<ReceiptDto> =
        api.getReceipts(limit)

    suspend fun receipt(receiptId: Long): ReceiptDto = api.getReceipt(receiptId)

    suspend fun spending(month: String): SpendingDto = api.getSpending(month)

    suspend fun accountState(): AccountStateDto = api.getAccount().rememberingMarket()

    /** Every answer about the account says which market it shops in. */
    private suspend fun AccountStateDto.rememberingMarket(): AccountStateDto {
        market?.let { marketStore.remember(it) }
        return this
    }

    suspend fun deleteAccount() = api.deleteAccount()

    suspend fun tripCosts(): TripCostsDto = api.getTripCosts()

    private val _tripCostsVersion = MutableStateFlow(0)

    /** Raste sa svakom sačuvanom cenom vremena, kilometra i stajanja; zapamćen plan stariji od nje ne važi. */
    val tripCostsVersion: StateFlow<Int> = _tripCostsVersion.asStateFlow()

    /** Null vraća cenu tržišta; plan posle ovoga treba izračunati ponovo. */
    suspend fun saveTripCosts(valuePerHour: Double?, costPerStop: Double?, costPerKm: Double?): TripCostsDto =
        api.saveTripCosts(TripCostRequestDto(valuePerHour, costPerStop, costPerKm))
            .also { _tripCostsVersion.update { version -> version + 1 } }

    /** Proizvod čije cene se otvaraju za stavku „isti proizvod, sve varijante". */
    suspend fun productInFamily(productFamilyId: Long): Long? =
        api.getProductFamily(productFamilyId).variants.firstNotNullOfOrNull { it.canonicalProductId }

    /** Telefoni na ovom nalogu; ovaj je označen sa `current`. */
    suspend fun accountDevices(): List<AccountDeviceDto> = api.getAccountDevices()

    /** Drugi telefon gubi pristup odmah; sledeći put počinje kao nov. */
    suspend fun removeAccountDevice(deviceId: Long) = api.removeAccountDevice(deviceId)

    /** Server gasi sesiju ovog telefona i odvaja ga od naloga. */
    suspend fun signOut() = api.signOut()

    /** Sadržaj QR koda za drugi telefon: jednokratni kod i spisak koji se deli. */
    suspend fun householdInvite(): String {
        val listId = synchronizePending(allowRejected = true)
        return householdCode(api.createInvite().code, listId)
    }

    /**
     * Ovaj telefon ulazi u nalog koji je pokazao kod i prelazi na njegov
     * spisak. Ono što je već bilo na ovom spisku dodaje se zajedničkom, pa
     * ništa što je kupac upisao ne nestaje sa ekrana.
     */
    suspend fun joinHousehold(scanned: String) {
        val (code, listRef) = parseHouseholdCode(scanned) ?: throw NotAHouseholdCode()
        api.joinHousehold(JoinRequestDto(code)).rememberingMarket()
        // Nasumičan ID tek posle ulaska vodi do spiska, jer je on tada i naš.
        val listId = listRef.toLongOrNull() ?: api.getShoppingListByRef(listRef).id
        syncMutex.withLock {
            clientIdentityStore.setActiveListId(listId)
            dao.resetRemoteState()
        }
        synchronizeAndRefresh()
    }

    suspend fun signInWithGoogle(idToken: String): AccountStateDto =
        api.signInWithGoogle(GoogleSignInRequestDto(idToken)).rememberingMarket()

    suspend fun searchProducts(
        query: String,
        page: Int = 0,
        limit: Int = 10,
        includeWithoutPrice: Boolean = false,
        near: Coordinates? = null,
        onSale: Boolean = false
    ): CanonicalProductSearchPageDto = api.searchProducts(
        query = query.trim(),
        page = page,
        limit = limit,
        includeWithoutPrice = includeWithoutPrice,
        latitude = near?.latitude,
        longitude = near?.longitude,
        // Bez parametra kad nije uključen, kao i ranije.
        onSale = onSale.takeIf { it }
    )

    suspend fun sales(
        category: String?,
        sort: rs.pametnakupovina.app.data.network.SaleSortDto,
        page: Int,
        limit: Int,
        near: Coordinates?,
        retailer: String? = null,
        radiusMeters: Int? = null
    ): rs.pametnakupovina.app.data.network.SalePageDto = api.getSales(
        category = category,
        retailer = retailer,
        sort = sort,
        page = page,
        limit = limit,
        latitude = near?.latitude,
        longitude = near?.longitude,
        // Krug ima smisla samo uz mesto.
        radiusMeters = radiusMeters.takeIf { near != null }
    )

    suspend fun getProductDetails(
        canonicalProductId: Long,
        date: String? = null,
        historyLimit: Int = 30
    ): CanonicalProductDetailsDto = api.getProductDetails(
        canonicalProductId = canonicalProductId,
        date = date,
        historyLimit = historyLimit
    )

    suspend fun nearbyStores(near: Coordinates, radiusMeters: Int): List<NearbyStoreDto> =
        api.getNearbyStores(near.latitude, near.longitude, radiusMeters, NEARBY_STORE_LIMIT)

    /** „Nema u prodavnici": server tu ponudu preskače kad to javi više kupaca. */
    suspend fun reportNotInStore(canonicalProductId: Long, retailerProductId: Long, storeId: Long) {
        api.reportProduct(
            canonicalProductId,
            rs.pametnakupovina.app.data.network.ProductReportRequestDto(
                reason = rs.pametnakupovina.app.data.network.ProductReportReasonDto.NOT_IN_STORE,
                retailerProductId = retailerProductId,
                storeId = storeId
            )
        )
    }

    suspend fun reportProduct(
        canonicalProductId: Long,
        reason: rs.pametnakupovina.app.data.network.ProductReportReasonDto,
        note: String?
    ) {
        api.reportProduct(
            canonicalProductId,
            rs.pametnakupovina.app.data.network.ProductReportRequestDto(
                reason = reason,
                note = note?.trim()?.takeIf(String::isNotEmpty)
            )
        )
    }

    suspend fun addItem(input: DraftItemInput) {
        val value = input.validated()
        dao.insert(value.toEntity())
    }

    suspend fun alternativeQuery(itemId: Long): String {
        val item = requireUserNotNull(dao.findByRemoteId(itemId)) { uiText(R.string.list_error_item_not_in_list) }
        // Reči sa spiska bez „(3)" i „za malog", koje pretraga ne razume.
        return item.rawInput?.let { PastedListParser.parse(it).singleOrNull()?.name } ?: item.name
    }

    /** Koliko je stavka tražila, da izbor iz pretrage zadrži količinu. */
    suspend fun requestedPackages(itemId: Long): RequestedPackages? =
        dao.findByRemoteId(itemId)?.let { RequestedPackages(it.quantity, it.targetQuantity, it.requiredBaseUnit) }

    /** Stavka koje nema u planu postaje „slično, bilo koji brend" (vidi [similarItem]). */
    suspend fun replaceWithSimilar(itemId: Long, kind: String) {
        val item = requireUserNotNull(dao.findByRemoteId(itemId)) { uiText(R.string.list_error_item_not_in_list) }
        requireUser(item.syncState != SyncState.PENDING_DELETE.name) { uiText(R.string.list_error_item_deleted) }
        updateItem(item, similarItem(item.name, item.quantity, item.rawInput, kind))
    }

    suspend fun replaceWithAlternative(itemId: Long, product: rs.pametnakupovina.app.data.network.CanonicalProductSearchItemDto, packages: Double) {
        val item = requireUserNotNull(dao.findByRemoteId(itemId)) { uiText(R.string.list_error_item_not_in_list) }
        requireUser(item.syncState != SyncState.PENDING_DELETE.name) { uiText(R.string.list_error_item_deleted) }
        requireUser(product.hasUsablePrice) { uiText(R.string.list_error_product_no_price) }
        updateItem(item, DraftItemInput(name=product.name,rawInput=item.rawInput,
            productFamilyId=requireNotNull(product.productFamilyId),quantity=packages,
            matchingRule=ShoppingItemRuleDto.PRODUCT_FAMILY))
    }

    /**
     * A pasted line waits on this device as written, and the server reads it
     * when it is sent, so "Pivo Zaječarsko 0.5" means the same here as
     * anywhere. Until then the row shows the phone's rough reading.
     */
    suspend fun pasteItems(text: String): List<Long> {
        val parsed = PastedListParser.parse(text)
        requireUser(parsed.isNotEmpty()) { uiText(R.string.list_error_paste_empty) }

        return parsed.map { line ->
            dao.insert(line.toFlexibleDraftInput().toEntity(syncState = SyncState.PENDING_PASTE))
        }
    }

    /**
     * Kako je server pročitao upravo nalepljene redove: koliko je prepoznato
     * (vrsta je poznata ili ju je provera našla po nazivu) i za koje stavke
     * provera nije našla ništa.
     * Null dok neki red još nije poslat (nema mreže).
     */
    suspend fun pastedReading(localIds: List<Long>): PasteReading? {
        val wanted = localIds.toSet()
        val rows = dao.getAllItems().filter { it.localId in wanted }
        if (rows.any { it.syncState == SyncState.PENDING_PASTE.name && it.syncError == null }) return null
        // Red koji server nije primio ima svoju oznaku („Nije poslato") i ne broji se ovde.
        val pasted = rows.filter { it.syncState == SyncState.SYNCED.name }
        if (pasted.isEmpty()) return null
        // Server proverava nalepljeno pre odgovora: neprepoznato je samo ono što ni provera ne nađe.
        val unknown = pasted.filter { it.matchingStatus == "UNMATCHED" }
        return PasteReading(
            recognized = pasted.size - unknown.size,
            unknownRemoteIds = unknown.mapNotNull(DraftItemEntity::remoteId).toSet()
        )
    }

    /**
     * „Neka aplikacija izabere najpovoljnije": the server keeps the kind and
     * the amount the words give, and words it cannot read ("T-400") no longer
     * refuse the change.
     */
    suspend fun convertToFlexible(
        current: ShoppingListMatchingDto?,
        itemId: Long
    ): ShoppingListMatchingDto {
        val listId = synchronizePending(allowRejected = true)
        val response = api.useAnyOfTheKind(listId, itemId)
        val local = dao.findByRemoteId(itemId)
        dao.insert(response.toEntity(localId = local?.localId ?: 0))
        return rematchItem(current, itemId)
    }

    /**
     * „Izaberi iz pretrage" u koraku 1: stavka postaje izabrani proizvod i
     * samo ona se proverava ponovo.
     */
    suspend fun pickFromSearch(
        current: ShoppingListMatchingDto?,
        itemId: Long,
        product: rs.pametnakupovina.app.data.network.CanonicalProductSearchItemDto,
        packages: Double
    ): ShoppingListMatchingDto {
        if (dao.findByRemoteId(itemId) == null) synchronizeAndRefresh()
        replaceWithAlternative(itemId, product, packages)
        return rematchItem(current, itemId)
    }

    /**
     * „Pogrešan proizvod" u planu: odluka o proizvodu se pamti kao odbijena,
     * pa se zamena bira iz pretrage. Vrsta proizvoda nema takvu odluku.
     */
    suspend fun rejectPlannedProduct(listId: Long, itemId: Long, productName: String?) {
        val item = api.getShoppingList(listId).items.firstOrNull { it.id == itemId } ?: return
        if (item.matchingDecisionId == null || item.matchingRule == ShoppingItemRuleDto.FLEXIBLE_CATEGORY) return
        val response = api.resolveShoppingItemMatch(
            listId = listId,
            itemId = itemId,
            request = ResolveShoppingItemMatchRequestDto(
                action = ShoppingItemMatchActionDto.REJECT,
                note = ("Pogrešan proizvod u planu (Android)" + (productName?.let { ": $it" } ?: "") + ".").take(500)
            )
        )
        val local = dao.findByRemoteId(itemId)
        dao.insert(response.toEntity(localId = local?.localId ?: 0))
    }

    /** Chains that publish prices but no shop addresses, by code. */
    suspend fun chainsWithoutAddresses(): Set<String> =
        api.getRetailers().filterNot { it.storeLocationsKnown }.map { it.code }.toSet()

    suspend fun updateItem(
        item: DraftItemEntity,
        input: DraftItemInput
    ) {
        val value = input.validated()
        dao.update(
            value.toEntity(
                localId = item.localId,
                remoteId = item.remoteId,
                matchingStatus = if (item.remoteId == null) {
                    item.matchingStatus
                } else {
                    "PENDING"
                },
                syncState = if (item.remoteId == null) {
                    SyncState.PENDING_CREATE
                } else {
                    SyncState.PENDING_UPDATE
                },
                // Ista reč i komadi: masa komada važi i dok server ne odgovori.
                pieceGrams = item.pieceGrams.takeIf {
                    value.category == item.category && value.requiredBaseUnit == "piece" && item.requiredBaseUnit == "piece"
                }
            )
        )
    }

    suspend fun deleteItem(item: DraftItemEntity) {
        if (item.remoteId == null) {
            dao.deleteByLocalId(item.localId)
        } else {
            dao.update(
                item.copy(
                    syncState = SyncState.PENDING_DELETE.name,
                    updatedAtEpochMillis = System.currentTimeMillis()
                )
            )
        }
    }

    /** Stavke po id-u sa servera (iz kupovine); one kojih više nema se preskaču. */
    suspend fun deleteItemsOnServer(remoteIds: Set<Long>) {
        dao.getAllItems()
            .filter { it.remoteId != null && it.remoteId in remoteIds && it.syncState != SyncState.PENDING_DELETE.name }
            .forEach { deleteItem(it) }
    }

    /** Ceo spisak odjednom; svaka stavka odlazi serveru kao da je obrisana posebno. */
    suspend fun deleteAllItems() {
        dao.getAllItems()
            .filter { it.syncState != SyncState.PENDING_DELETE.name }
            .forEach { deleteItem(it) }
    }

    suspend fun synchronizeAndRefresh(): Long = syncMutex.withLock {
        val listId = ensureActiveList()
        try {
            pushPending(listId)
            val remote = api.getShoppingList(listId)
            // Izmena napravljena dok je stizao spisak ostaje i šalje se sledeći put.
            dao.replaceSyncedWithRemote(remote.items.map { it.toEntity() })
            listId
        } catch (error: ItemSyncValidationException) {
            // Show what the server made of the rest; keep the refused rows.
            val remote = api.getShoppingList(error.listId)
            dao.replaceSyncedWithRemote(remote.items.map { it.toEntity() })
            throw error
        } catch (error: HttpException) {
            if (error.code() != 404) throw error
            recreateListAndPush()
        }
    }

    /**
     * With [allowRejected] the rows the server refused stay on this device,
     * marked with the reason, and the rest of the list is used: the shopper
     * has already chosen to go on without them.
     */
    suspend fun synchronizePending(allowRejected: Boolean = false): Long = syncMutex.withLock {
        val listId = ensureActiveList()
        try {
            pushPending(listId)
            listId
        } catch (error: ItemSyncValidationException) {
            if (!allowRejected) throw error
            error.listId
        } catch (error: HttpException) {
            if (error.code() != 404) throw error
            recreateListAndPush()
        }
    }

    suspend fun matchItems(): ShoppingListMatchingDto {
        val listId = synchronizePending(allowRejected = true)
        return api.matchShoppingList(listId)
    }

    /**
     * After a decision on one item only that item is matched again. A list
     * the server had to make anew, or a server without the single-item
     * call, gets the whole list matched as before.
     */
    suspend fun rematchItem(
        current: ShoppingListMatchingDto?,
        itemId: Long
    ): ShoppingListMatchingDto {
        val listId = synchronizePending(allowRejected = true)
        if (current == null || listId != current.listId || current.items.none { it.itemId == itemId }) {
            return api.matchShoppingList(listId)
        }
        val result = try {
            api.matchShoppingListItem(listId, itemId)
        } catch (error: HttpException) {
            if (error.code() != 404 && error.code() != 405) throw error
            return api.matchShoppingList(listId)
        }
        return current.withItem(result)
    }

    suspend fun resolveMatch(
        listId: Long,
        itemId: Long,
        candidate: ProductCandidateDto?
    ): ShoppingListItemDto {
        val action = if (candidate == null) {
            ShoppingItemMatchActionDto.REJECT
        } else {
            ShoppingItemMatchActionDto.CONFIRM
        }
        val response = api.resolveShoppingItemMatch(
            listId = listId,
            itemId = itemId,
            request = ResolveShoppingItemMatchRequestDto(
                action = action,
                canonicalProductId = candidate?.canonicalProductId,
                // Sold without a barcode: confirmed as the merged product.
                productFamilyId = candidate
                    ?.takeIf { it.canonicalProductId == null }
                    ?.productFamilyId,
                note = if (candidate == null) {
                    "Korisnik je izabrao opciju neupareno u Android aplikaciji."
                } else {
                    "Korisnik je potvrdio kandidata u Android aplikaciji."
                }
            )
        )
        val local = dao.findByRemoteId(itemId)
        dao.insert(response.toEntity(localId = local?.localId ?: 0))
        return response
    }

    suspend fun getRecommendations(
        listId: Long,
        latitude: Double,
        longitude: Double,
        date: String? = null,
        walking: Boolean = false,
        radiusMeters: Int? = null
    ): ShoppingRecommendationDto {
        // Pre računanja guramo sve lokalne izmene. Ako je server u međuvremenu
        // obrisao spisak, synchronizePending kreira novi i vraća njegov ID.
        val synchronizedListId = synchronizePending(allowRejected = true)
        val recommendationListId = if (synchronizedListId == listId) {
            listId
        } else {
            synchronizedListId
        }
        return api.getRecommendations(
            listId = recommendationListId,
            latitude = latitude,
            longitude = longitude,
            date = date,
            travelMode = if (walking) "WALKING" else null,
            // Lanci bez adresa su najveći deo računanja, a nisu u planu:
            // stižu posebno, posle plana (getUnlocatedPriceOptions).
            unlocated = false,
            radiusMeters = radiusMeters
        )
    }

    suspend fun getUnlocatedPriceOptions(
        listId: Long,
        date: String,
        latitude: Double? = null,
        longitude: Double? = null
    ): List<UnlocatedPriceOptionDto> =
        api.getUnlocatedPriceOptions(listId = listId, date = date, latitude = latitude, longitude = longitude)

    private suspend fun ensureActiveList(): Long {
        val existing = clientIdentityStore.getActiveListId()
        if (existing != null) return existing

        // The device may already have a list on the server (the app forgot
        // its id): that one is used, so it is not left hidden next to a new,
        // empty one.
        val listId = existingList(api.getShoppingLists())?.id
            ?: api.createShoppingList(
                CreateShoppingListRequestDto(name = "Moja kupovina")
            ).id
        clientIdentityStore.setActiveListId(listId)
        return listId
    }

    private suspend fun recreateListAndPush(): Long {
        clientIdentityStore.clearActiveListId()
        dao.resetRemoteState()
        val listId = ensureActiveList()
        pushPending(listId)
        return listId
    }

    private suspend fun pushPending(listId: Long) = pushPendingItems(api, dao, listId)
}

/**
 * The list a device already has: one with items, the latest changed among
 * them (the server sends them newest first); with only empty ones, the latest.
 */
internal fun existingList(lists: List<ShoppingListSummaryDto>): ShoppingListSummaryDto? =
    lists.firstOrNull { it.itemCount > 0 } ?: lists.firstOrNull()

data class RejectedItem(val name: String, val reason: String?)

class NotAHouseholdCode : Exception()

// Server daje najviše 100 najbližih; dovoljno da se vidi koji su lanci u kraju.
private const val NEARBY_STORE_LIMIT = 100
private const val HOUSEHOLD_PREFIX = "pametnakupovina:domacinstvo:"

// Link do web verzije: iPhone ga otvori kamerom, a aplikacija ga čita kao kod.
// Spisak je broj (kako ga i dalje pravi i Android 2.0.6) ili nasumičan ID.
private val HOUSEHOLD_LINK = Regex(
    "^https?://[^/\\s]+/app/(?:index\\.html)?#/domacinstvo/([A-Za-z0-9_-]+)/" +
        "([0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}|\\d+)$"
)

internal fun householdCode(
    code: String,
    listId: Long,
    baseUrl: String = BuildConfig.BACKEND_BASE_URL
) = "${baseUrl.trimEnd('/')}/app/#/domacinstvo/$code/$listId"

/**
 * Kod i spisak iz skeniranog QR-a (link ili kod iz aplikacije 1.x), ili null
 * za bilo koji drugi kod. Spisak ostaje kako je u linku: broj ili nasumičan ID.
 */
internal fun parseHouseholdCode(scanned: String): Pair<String, String>? {
    val text = scanned.trim()
    HOUSEHOLD_LINK.matchEntire(text)?.let { link ->
        val listRef = link.groupValues[2]
        if (listRef.all(Char::isDigit) && listRef.toLongOrNull() == null) return null
        return link.groupValues[1] to listRef
    }
    val rest = text.takeIf { it.startsWith(HOUSEHOLD_PREFIX) }
        ?.removePrefix(HOUSEHOLD_PREFIX) ?: return null
    val listId = rest.substringAfter(':', "").toLongOrNull() ?: return null
    return rest.substringBefore(':').takeIf(String::isNotBlank)?.let { it to listId.toString() }
}

class ItemSyncValidationException(
    val rejected: List<RejectedItem>,
    val listId: Long
) : UserFacingException(
    uiText(
        R.string.list_error_server_rejected,
        rejected.joinToString("; ") { item ->
            item.reason?.let { "${item.name} (${it.trimEnd('.')})" } ?: item.name
        }
    )
) {
    val itemNames: List<String> get() = rejected.map { it.name }
}

// A refused row stays on this device with the server's reason, and does not
// stop the rows after it from being sent.
internal suspend fun pushPendingItems(api: ShoppingApiService, dao: DraftItemDao, listId: Long) {
    val rejected = mutableListOf<RejectedItem>()
    pushPastedTogether(api, dao, listId, rejected)
    dao.getAllItems().forEach { item ->
        try {
            when (SyncState.valueOf(item.syncState)) {
                SyncState.PENDING_PASTE -> {
                    val response = api.pasteShoppingListItems(
                        listId,
                        PasteShoppingListItemsRequestDto(
                            text = item.rawInput?.takeIf(String::isNotBlank) ?: item.name
                        )
                    )
                    if (response.items.isEmpty()) {
                        dao.deleteByLocalId(item.localId)
                    }
                    response.items.forEachIndexed { index, saved ->
                        dao.insert(saved.toEntity(localId = if (index == 0) item.localId else 0))
                    }
                }

                SyncState.PENDING_CREATE -> {
                    val saved = api.addShoppingListItem(
                        listId,
                        item.toAddRequest()
                    )
                    dao.insert(saved.toEntity(localId = item.localId))
                }

                SyncState.PENDING_UPDATE -> {
                    val remoteId = item.remoteId
                        ?: error("Nedostaje remote ID za izmenu.")
                    val saved = api.updateShoppingListItem(
                        listId,
                        remoteId,
                        item.toUpdateRequest()
                    )
                    dao.insert(saved.toEntity(localId = item.localId))
                }

                SyncState.PENDING_DELETE -> {
                    val remoteId = item.remoteId
                    if (remoteId == null) {
                        dao.deleteByLocalId(item.localId)
                    } else {
                        val response = api.deleteShoppingListItem(
                            listId,
                            remoteId
                        )
                        if (response.isSuccessful || response.code() == 404) {
                            dao.deleteByLocalId(item.localId)
                        } else {
                            throw IllegalStateException(
                                "Brisanje nije uspelo (${response.code()})."
                            )
                        }
                    }
                }

                SyncState.SYNCED -> Unit
            }
        } catch (error: HttpException) {
            if (error.code() !in setOf(400, 422)) throw error
            val reason = error.serverMessage()
            // Blank when the server gave no reason; the row then shows a
            // general one in the reader's language.
            dao.update(item.copy(syncError = reason ?: ""))
            rejected += RejectedItem(item.name, reason)
        }
    }
    // Calculation waits for the shopper to choose to go on without these rows.
    if (rejected.isNotEmpty()) throw ItemSyncValidationException(rejected, listId)
}

/**
 * Nalepljeni redovi idu serveru zajedno, po 100 u jednom pozivu: red po red,
 * spisak od 98 redova se slao 21,5 s (temeljni test 11.12.2026). Server čita
 * isto kao kad dobije jedan red, pa se svaka stavka iz odgovora vraća redu sa
 * istim tekstom, po redu. Red koji server odbije dobija razlog, kao ranije.
 * Kad ceo poziv bude odbijen (npr. nijedan red nije dobar), redovi ostaju za
 * slanje jedan po jedan, koje svakom kaže njegov razlog.
 */
private suspend fun pushPastedTogether(
    api: ShoppingApiService,
    dao: DraftItemDao,
    listId: Long,
    rejected: MutableList<RejectedItem>
) {
    val pasted = dao.getAllItems().filter {
        it.syncState == SyncState.PENDING_PASTE.name && it.syncError == null
    }
    if (pasted.size < 2) return
    for (chunk in pasted.chunked(PASTE_CHUNK)) {
        val lines = chunk.map { (it.rawInput?.takeIf(String::isNotBlank) ?: it.name).replace('\n', ' ').trim() }
        val response = try {
            api.pasteShoppingListItems(listId, PasteShoppingListItemsRequestDto(text = lines.joinToString("\n")))
        } catch (error: HttpException) {
            if (error.code() !in setOf(400, 422)) throw error
            return
        }
        val outcome = pastedOutcome(lines, response)
        chunk.forEachIndexed { index, row ->
            when (val result = outcome.rows[index]) {
                is PastedRow.Refused -> {
                    dao.update(row.copy(syncError = result.reason ?: ""))
                    rejected += RejectedItem(row.name, result.reason)
                }
                // Server ga je pročitao drugačije (npr. podelio red): njegove
                // stavke se dodaju ispod, a ovaj red više ne čeka.
                PastedRow.ReadOtherwise -> dao.deleteByLocalId(row.localId)
                is PastedRow.Saved -> result.items.forEachIndexed { at, saved ->
                    dao.insert(saved.toEntity(localId = if (at == 0) row.localId else 0))
                }
            }
        }
        outcome.extra.forEach { dao.insert(it.toEntity(localId = 0)) }
    }
}

internal sealed interface PastedRow {
    data class Saved(val items: List<ShoppingListItemDto>) : PastedRow
    data class Refused(val reason: String?) : PastedRow
    data object ReadOtherwise : PastedRow
}

internal data class PastedOutcome(val rows: List<PastedRow>, val extra: List<ShoppingListItemDto>)

/**
 * Šta je server uradio sa svakim poslatim redom: stavke sa istim tekstom (po
 * redu), razlog odbijanja po broju reda, a stavke koje nijedan red ne prepozna
 * idu na kraj spiska.
 */
internal fun pastedOutcome(lines: List<String>, response: PasteShoppingListItemsResponseDto): PastedOutcome {
    val left = response.items.toMutableList()
    val refused = response.rejectedLines.associateBy { it.lineNumber }
    val rows = lines.mapIndexed { index, line ->
        refused[index + 1]?.let { return@mapIndexed PastedRow.Refused(it.message?.takeIf(String::isNotBlank)) }
        // Jedan red daje jednu stavku sa svojim tekstom; red koji server
        // podeli („mleko, hleb") daje stavke sa tekstom delova, pa ide ispod.
        // Isti red dva puta („mleko 2") dobija svaki svoju stavku.
        val mine = left.firstOrNull { it.rawInput?.trim() == line.trim() }
            ?: return@mapIndexed PastedRow.ReadOtherwise
        left.remove(mine)
        PastedRow.Saved(listOf(mine))
    }
    return PastedOutcome(rows, left)
}

private const val PASTE_CHUNK = 100

internal fun ParsedDraftLine.toFlexibleDraftInput(): DraftItemInput {
    val requested = parseShoppingAmount(name)
    val categoryName = requested?.name ?: name
    val amount = requested?.amount
    return DraftItemInput(
        name = categoryName, rawInput = rawInput, quantity = quantity,
        matchingRule = ShoppingItemRuleDto.FLEXIBLE_CATEGORY, category = categoryName,
        targetQuantity = amount?.value, requiredBaseUnit = amount?.unit
    )
}

private fun DraftItemInput.toEntity(
    localId: Long = 0,
    remoteId: Long? = null,
    matchingStatus: String = "PENDING",
    syncState: SyncState = SyncState.PENDING_CREATE,
    pieceGrams: Double? = null
): DraftItemEntity = DraftItemEntity(
    localId = localId,
    remoteId = remoteId,
    name = name,
    rawInput = rawInput,
    barcode = barcode,
    canonicalProductId = canonicalProductId,
    productFamilyId = productFamilyId,
    quantity = quantity,
    matchingRule = matchingRule.name,
    matchingStatus = matchingStatus,
    category = category,
    requiredBrand = requiredBrand,
    minPackageQuantity = minPackageQuantity,
    maxPackageQuantity = maxPackageQuantity,
    requiredBaseUnit = requiredBaseUnit,
    targetQuantity = targetQuantity,
    pieceGrams = pieceGrams,
    syncState = syncState.name
)

private fun DraftItemEntity.constraints(): FlexibleItemConstraintsDto? {
    if (matchingRule != ShoppingItemRuleDto.FLEXIBLE_CATEGORY.name) return null
    return FlexibleItemConstraintsDto(
        category = requireNotNull(category),
        requiredBrand = requiredBrand,
        minPackageQuantity = minPackageQuantity,
        maxPackageQuantity = maxPackageQuantity,
        requiredBaseUnit = requiredBaseUnit,
        targetQuantity = targetQuantity
    )
}

private fun DraftItemEntity.toAddRequest() = AddShoppingListItemRequestDto(
    name = name,
    rawInput = rawInput,
    barcode = barcode,
    canonicalProductId = canonicalProductId,
    productFamilyId = productFamilyId,
    quantity = quantity,
    matchingRule = ShoppingItemRuleDto.valueOf(matchingRule),
    flexibleConstraints = constraints()
)

private fun DraftItemEntity.toUpdateRequest() =
    UpdateShoppingListItemRequestDto(
        name = name,
        rawInput = rawInput,
        barcode = barcode,
        canonicalProductId = canonicalProductId,
        productFamilyId = productFamilyId,
        quantity = quantity,
        matchingRule = ShoppingItemRuleDto.valueOf(matchingRule),
        flexibleConstraints = constraints()
    )

private fun ShoppingListItemDto.toEntity(
    localId: Long = 0
): DraftItemEntity = DraftItemEntity(
    localId = localId,
    remoteId = id,
    name = name,
    rawInput = rawInput,
    barcode = barcode,
    canonicalProductId = matchedCanonicalProductId,
    productFamilyId = matchedProductFamilyId,
    quantity = quantity,
    matchingRule = matchingRule.name,
    matchingStatus = matchingStatus.name,
    category = flexibleConstraints?.category,
    requiredBrand = flexibleConstraints?.requiredBrand,
    minPackageQuantity = flexibleConstraints?.minPackageQuantity,
    maxPackageQuantity = flexibleConstraints?.maxPackageQuantity,
    requiredBaseUnit = flexibleConstraints?.requiredBaseUnit,
    targetQuantity = flexibleConstraints?.targetQuantity,
    pieceGrams = pieceGrams,
    syncState = SyncState.SYNCED.name
)
