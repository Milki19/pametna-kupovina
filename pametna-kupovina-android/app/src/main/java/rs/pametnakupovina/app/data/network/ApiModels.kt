package rs.pametnakupovina.app.data.network

import kotlinx.serialization.Serializable
import rs.pametnakupovina.app.data.market.MarketSettings

@Serializable
enum class ShoppingItemRuleDto {
    EXACT_PRODUCT,
    PRODUCT_FAMILY,
    FLEXIBLE_CATEGORY
}

@Serializable
enum class ShoppingItemMatchingStatusDto {
    PENDING,
    AUTO_MATCHED,
    NEEDS_CONFIRMATION,
    CONFIRMED,
    UNMATCHED
}

@Serializable
enum class ShoppingItemMatchActionDto {
    CONFIRM,
    REJECT
}

@Serializable
enum class RecommendationItemStatusDto {
    AVAILABLE,
    NEEDS_CONFIRMATION,
    UNMATCHED,
    NO_VALID_PRICE
}

@Serializable
enum class RecommendationScenarioTypeDto {
    SINGLE_STORE,
    RECOMMENDED_BALANCE,
    LOWEST_PRICE
}

@Serializable
data class FlexibleItemConstraintsDto(
    val category: String,
    val requiredBrand: String? = null,
    val minPackageQuantity: Double? = null,
    val maxPackageQuantity: Double? = null,
    val requiredBaseUnit: String? = null,
    val targetQuantity: Double? = null
)

@Serializable
data class ShoppingListSummaryDto(
    val id: Long,
    val name: String,
    val createdAt: String,
    val updatedAt: String,
    val itemCount: Int
)

@Serializable
data class ShoppingListItemDto(
    val id: Long,
    val name: String,
    val rawInput: String? = null,
    val barcode: String? = null,
    val quantity: Double,
    val matchingRule: ShoppingItemRuleDto,
    val matchingStatus: ShoppingItemMatchingStatusDto,
    val matchedCanonicalProductId: Long? = null,
    val matchedProductFamilyId: Long? = null,
    val matchingDecisionId: Long? = null,
    val matchingScore: Double? = null,
    val matchingAlgorithmVersion: String? = null,
    val flexibleConstraints: FlexibleItemConstraintsDto? = null,
    val createdAt: String,
    val updatedAt: String,
    /** What one counted piece weighs ("limun 3": 100 g); null unless pieces are counted. */
    val pieceGrams: Double? = null
)

@Serializable
data class ShoppingListDto(
    val id: Long,
    val name: String,
    val createdAt: String,
    val updatedAt: String,
    val items: List<ShoppingListItemDto>
)

@Serializable
data class CreateShoppingListRequestDto(val name: String)

@Serializable
data class AddShoppingListItemRequestDto(
    val name: String,
    val rawInput: String? = null,
    val barcode: String? = null,
    val canonicalProductId: Long? = null,
    val productFamilyId: Long? = null,
    val quantity: Double,
    val matchingRule: ShoppingItemRuleDto,
    val flexibleConstraints: FlexibleItemConstraintsDto? = null
)

@Serializable
data class UpdateShoppingListItemRequestDto(
    val name: String,
    val rawInput: String? = null,
    val barcode: String? = null,
    val canonicalProductId: Long? = null,
    val productFamilyId: Long? = null,
    val quantity: Double,
    val matchingRule: ShoppingItemRuleDto,
    val flexibleConstraints: FlexibleItemConstraintsDto? = null
)

@Serializable
data class PasteShoppingListItemsRequestDto(val text: String)

@Serializable
data class PasteShoppingListItemsResponseDto(
    val createdCount: Int,
    val ignoredBlankLineCount: Int,
    val items: List<ShoppingListItemDto>,
    val rejectedLines: List<RejectedLineDto> = emptyList()
)

/** Red nalepljenog spiska koji server nije dodao, sa brojem reda i razlogom. */
@Serializable
data class RejectedLineDto(
    val lineNumber: Int,
    val text: String = "",
    val field: String? = null,
    val message: String? = null
)

@Serializable
data class CanonicalProductSearchItemDto(
    val productFamilyId: Long? = null,
    val canonicalProductId: Long? = null,
    val name: String,
    val brand: String? = null,
    val barcode: String? = null,
    val quantityValue: Double? = null,
    val baseUnit: String? = null,
    val categoryCode: String? = null,
    val categoryName: String? = null,
    val variantCount: Int = 1,
    val availability: List<ProductRetailerAvailabilityDto> = emptyList(),
    val score: Double,
    val hasUsablePrice: Boolean = false,
    val knownRetailers: List<String> = emptyList(),
    val packageCount: Int = 1,
    // Do najbliže radnje lanca koji ga prodaje (do 20 km); null = nema ili bez lokacije.
    val nearestStoreMeters: Double? = null
)

@Serializable
data class ProductRetailerAvailabilityDto(
    val retailerCode: String,
    val retailerName: String,
    val latestPriceDate: String,
    val storeCount: Int = 0,
    val formatCount: Int = 0,
    val minimumEffectivePrice: Double? = null,
    val priceNeedsCheck: Boolean = false,
    // Najniža cena lanca je danas akcija: koliko je inače, koliko je popust
    // i do kada traje. Stariji server ovo ne šalje.
    val saleRegularPrice: Double? = null,
    val discountPercent: Int? = null,
    val saleEndDate: String? = null,
    // Lanac ima radnju u krugu od 20 km od mesta pretrage; null bez mesta.
    val nearestStoreMeters: Double? = null,
    val nearby: Boolean? = null
)

@Serializable
data class SalePageDto(
    val page: Int,
    val limit: Int,
    val totalElements: Long,
    val totalPages: Int,
    val hasNext: Boolean,
    val items: List<SaleItemDto> = emptyList(),
    val categories: List<SaleCategoryDto> = emptyList(),
    val nearbyChecked: Boolean = false,
    // Stariji server ih ne šalje: tada nema reda sa lancima.
    val retailers: List<SaleRetailerDto> = emptyList(),
    val radiusMeters: Int? = null
)

/** Samo ono što spisku treba: koji proizvodi pripadaju porodici. */
@Serializable
data class ProductFamilyVariantDto(
    val canonicalProductId: Long? = null
)

@Serializable
data class ProductFamilyDetailsDto(
    val productFamilyId: Long,
    val variants: List<ProductFamilyVariantDto> = emptyList()
)

@Serializable
data class SaleItemDto(
    val productFamilyId: Long,
    val canonicalProductId: Long? = null,
    val name: String,
    val brand: String? = null,
    val quantityValue: Double? = null,
    val baseUnit: String? = null,
    val packageCount: Int = 1,
    val categoryCode: String? = null,
    val categoryName: String? = null,
    val retailerCode: String,
    val retailerName: String,
    val salePrice: Double,
    val regularPrice: Double,
    val discountPercent: Int,
    val saleEndDate: String? = null,
    val otherChainCount: Int = 0,
    val nearestStoreMeters: Double? = null
)

@Serializable
data class SaleCategoryDto(
    val code: String,
    val name: String,
    val productCount: Int
)

@Serializable
data class SaleRetailerDto(
    val code: String,
    val name: String,
    val productCount: Int,
    val nearestStoreMeters: Double? = null
)

@Serializable
enum class SaleSortDto {
    DISCOUNT,
    SAVING,
    PRICE,
    NEAREST
}

@Serializable
data class LoyaltyCardDto(
    val id: Long,
    val name: String,
    val cardNumber: String,
    val barcodeFormat: String
)

@Serializable
data class AddLoyaltyCardRequestDto(
    val name: String,
    val cardNumber: String,
    val barcodeFormat: String
)

@Serializable
data class HabitDto(
    val productFamilyId: Long,
    val name: String,
    val times: Int,
    val lastBought: String
)

/** Red „Obično kupuješ": proizvod iz pretrage koji je kupac kupio bar dvaput. */
@Serializable
data class UsualProductDto(
    val product: CanonicalProductSearchItemDto,
    val times: Int,
    val lastBought: String
)

@Serializable
data class ReceiptDto(
    val id: Long,
    val invoiceNumber: String,
    val shopName: String,
    val issuedAt: String,
    val totalAmount: Double,
    val currency: String? = null,
    val itemsRead: Boolean = false,
    val items: List<ReceiptItemDto> = emptyList()
)

@Serializable
data class ReceiptItemDto(
    val lineNumber: Int,
    val name: String,
    val quantity: Double,
    val unitOfMeasure: String? = null,
    val unitPrice: Double? = null,
    val totalPrice: Double,
    // Proizvod iz kataloga kad se naziv sa kase sigurno poklopi; null je česta.
    val productFamilyId: Long? = null,
    // Naziv tog proizvoda u katalogu: spisak piše kao katalog, ne kao kasa.
    val productName: String? = null
)

@Serializable
data class ScanReceiptRequestDto(
    val verificationUrl: String
)

@Serializable
data class MonthlySpendingDto(
    val month: String,
    val spent: Double,
    val receipts: Int
)

@Serializable
data class ShopSpendingDto(
    val shopName: String,
    val spent: Double,
    val receipts: Int,
    val lastVisit: String
)

@Serializable
data class WeeklySpendingDto(
    val bucket: Int,
    val spent: Double
)

@Serializable
data class CategorySpendingDto(
    val category: String,
    val spent: Double
)

@Serializable
data class SpendingDto(
    val byMonth: List<MonthlySpendingDto> = emptyList(),
    val byShop: List<ShopSpendingDto> = emptyList(),
    val byWeek: List<WeeklySpendingDto> = emptyList(),
    val byCategory: List<CategorySpendingDto> = emptyList()
)

@Serializable
data class AccountStateDto(
    val signedIn: Boolean = false,
    val household: Boolean = false,
    /** Servers before markets do not send it. */
    val market: MarketSettings? = null
)

/** Koliko plan računa sat u putu i jedno stajanje, u valuti tržišta naloga. */
@Serializable
data class TripCostsDto(
    val valuePerHour: Double,
    val costPerStop: Double,
    val defaultValuePerHour: Double,
    val defaultCostPerStop: Double,
    val maxValuePerHour: Double,
    val maxCostPerStop: Double,
    val customized: Boolean = false,
    val currency: String,
    /** Kilometar kolima; server pre V141 ga ne šalje, pa polja nema. */
    val costPerKm: Double? = null,
    val defaultCostPerKm: Double? = null,
    val maxCostPerKm: Double? = null
)

/** Iznos koji nedostaje vraća cenu tržišta. */
@Serializable
data class TripCostRequestDto(
    val valuePerHour: Double? = null,
    val costPerStop: Double? = null,
    val costPerKm: Double? = null
)

@Serializable
data class CreateSessionRequestDto(
    val deviceToken: String,
    val deviceName: String? = null
)

@Serializable
data class RefreshSessionRequestDto(
    val refreshToken: String
)

@Serializable
data class SessionDto(
    val accessToken: String,
    val accessExpiresInSeconds: Long,
    val refreshToken: String,
    val deviceId: Long
)

@Serializable
data class AccountDeviceDto(
    val id: Long,
    val name: String? = null,
    val firstSeenAt: String,
    val lastSeenAt: String,
    val current: Boolean = false
)

@Serializable
data class CrashReportDto(
    val appVersion: String,
    val androidVersion: String,
    val device: String,
    val stackTrace: String
)

@Serializable
data class GoogleSignInRequestDto(
    val idToken: String
)

@Serializable
data class InviteDto(
    val code: String
)

@Serializable
data class JoinRequestDto(
    val code: String
)

/** Telefoni jednog naloga; [shared] kad ih ima više od jednog. */
@Serializable
data class HouseholdDto(
    val shared: Boolean = false,
    val members: List<HouseholdMemberDto> = emptyList()
)

/**
 * Ukućanin: [name] mu je dalo domaćinstvo („Tata"), [deviceName] je telefon
 * sam o sebi („Pixel 8"); [trip] je prodavnica u kojoj je sada.
 */
@Serializable
data class HouseholdMemberDto(
    val deviceId: Long,
    val name: String? = null,
    val deviceName: String? = null,
    val me: Boolean = false,
    val lastSeenAt: String? = null,
    val trip: ShoppingTripDto? = null
)

@Serializable
data class ShoppingTripDto(
    val deviceId: Long,
    val who: String? = null,
    val me: Boolean = false,
    val listId: String? = null,
    val storeId: Long? = null,
    val storeLabel: String? = null,
    val itemsTotal: Int = 0,
    val boughtItemIds: List<Long> = emptyList(),
    val missingItemIds: List<Long> = emptyList(),
    val startedAt: String? = null,
    val heartbeatAt: String? = null
)

@Serializable
enum class HouseholdEventKind { ITEM_ADDED, ITEM_REMOVED, TRIP_STARTED, TRIP_ENDED }

@Serializable
data class HouseholdEventDto(
    val id: Long,
    val kind: HouseholdEventKind,
    val deviceId: Long? = null,
    val who: String? = null,
    val listId: String? = null,
    val itemId: Long? = null,
    val itemName: String? = null,
    val storeLabel: String? = null,
    val boughtCount: Int? = null,
    val itemsTotal: Int? = null,
    val at: String? = null
)

/** Šta se desilo posle [latestEventId] koji je telefon poslao, i ko je sada u kupovini. */
@Serializable
data class HouseholdLiveDto(
    val latestEventId: Long = 0,
    val events: List<HouseholdEventDto> = emptyList(),
    val trips: List<ShoppingTripDto> = emptyList()
)

@Serializable
data class ShoppingTripRequestDto(
    val storeId: Long? = null,
    val storeLabel: String? = null,
    val itemsTotal: Int? = null,
    val boughtItemIds: List<Long>? = null,
    val missingItemIds: List<Long>? = null
)

@Serializable
data class HouseholdRenameRequestDto(
    val name: String?
)

@Serializable
data class CanonicalProductSearchPageDto(
    val query: String,
    val page: Int,
    val limit: Int,
    val totalElements: Long,
    val totalPages: Int,
    val hasNext: Boolean,
    val items: List<CanonicalProductSearchItemDto> = emptyList(),
    // Šta je zapravo traženo kad je reč bila pogrešno ukucana; null inače.
    val correctedQuery: String? = null,
    // Server je znao gde je kupac; stariji server ovo ne šalje.
    val nearbyChecked: Boolean = false
)

/** Prodavnica u krugu oko korisnika; za alarm je dovoljno koja je i čija. */
/** Polazna tačka iz adrese: ono što server nađe u OpenStreetMap-u. */
@Serializable
data class PlaceDto(
    val name: String,
    val latitude: Double,
    val longitude: Double
)

@Serializable
data class NearbyStoreDto(
    val storeId: Long,
    val retailerCode: String
)

@Serializable
data class CanonicalProductOfferDto(
    val retailerProductId: Long,
    val retailerCode: String,
    val retailerName: String,
    val storeId: Long? = null,
    val storeName: String? = null,
    val storeFormatCode: String? = null,
    val storeFormatName: String? = null,
    val priceDate: String,
    val regularPrice: Double? = null,
    val discountedPrice: Double? = null,
    val effectivePrice: Double,
    val unitPrice: Double? = null,
    val priceScope: String,
    val priceNeedsCheck: Boolean = false,
    val packageCount: Int = 1,
    // Poslednji dan akcije kad je cena akcijska i lanac ga navodi.
    val saleEndDate: String? = null,
    // Cenovnik stariji nego što lanac inače kasni (V124): nikad najbolja cena.
    val priceStale: Boolean = false
)

@Serializable
data class CanonicalProductPricePointDto(
    val retailerProductId: Long,
    val retailerCode: String,
    val retailerName: String,
    val storeId: Long? = null,
    val storeName: String? = null,
    val storeFormatName: String? = null,
    val priceDate: String,
    val regularPrice: Double? = null,
    val discountedPrice: Double? = null,
    val effectivePrice: Double,
    /** Cena pre ove promene; nema je kad je ovo prva poznata cena. */
    val previousEffectivePrice: Double? = null,
    val priceScope: String
)

@Serializable
data class CanonicalProductDetailsDto(
    val canonicalProductId: Long,
    val name: String,
    val brand: String? = null,
    val barcode: String? = null,
    val quantityValue: Double? = null,
    val baseUnit: String? = null,
    val requestedDate: String,
    val latestPriceDate: String? = null,
    val offers: List<CanonicalProductOfferDto> = emptyList(),
    val priceHistory: List<CanonicalProductPricePointDto> = emptyList(),
    val packageCount: Int = 1
)

@Serializable
data class ProductMatchScoreDto(
    val totalScore: Double,
    val nameContribution: Double,
    val brandContribution: Double,
    val packageContribution: Double,
    val reasons: List<String> = emptyList()
)

@Serializable
data class ProductCandidateDto(
    val canonicalProductId: Long? = null,
    val productFamilyId: Long? = null,
    val name: String,
    val brand: String? = null,
    val barcode: String? = null,
    val quantityValue: Double? = null,
    val baseUnit: String? = null,
    val nameSimilarity: Double,
    val score: ProductMatchScoreDto,
    val packageCount: Int = 1
)

@Serializable
data class ShoppingItemMatchResultDto(
    val itemId: Long,
    val requestedName: String,
    val matchingRule: ShoppingItemRuleDto,
    val matchingStatus: ShoppingItemMatchingStatusDto,
    val matchedCanonicalProductId: Long? = null,
    val decisionId: Long? = null,
    val score: Double? = null,
    val blocksOptimization: Boolean,
    val explanation: String,
    val candidates: List<ProductCandidateDto> = emptyList()
)

@Serializable
data class ShoppingListMatchingDto(
    val listId: Long,
    val totalItems: Int,
    val automaticallyMatchedItems: Int,
    val confirmedItems: Int = 0,
    val itemsNeedingConfirmation: Int,
    val unmatchedItems: Int,
    val flexibleItems: Int,
    val readyForOptimization: Boolean,
    val blockingItemIds: List<Long> = emptyList(),
    val items: List<ShoppingItemMatchResultDto> = emptyList()
)

@Serializable
data class ResolveShoppingItemMatchRequestDto(
    val action: ShoppingItemMatchActionDto,
    val canonicalProductId: Long? = null,
    val productFamilyId: Long? = null,
    val note: String? = null
)

@Serializable
data class OptimizationAssumptionsDto(
    val candidateRadiusMeters: Int,
    val maxCandidateStores: Int,
    val maxPriceAgeDays: Int = 30,
    val costPerKm: Double,
    val valuePerHour: Double,
    val costPerStop: Double,
    val straightLineAverageSpeedKmh: Double,
    val currency: String,
    val travelMode: String = "DRIVING"
) {
    val walking get() = travelMode == "WALKING"
}

@Serializable
data class RecommendationStoreDto(
    val stopOrder: Int,
    val storeId: Long,
    val retailerCode: String,
    val retailerName: String,
    val storeFormatCode: String? = null,
    val storeFormatName: String? = null,
    val storeName: String,
    val address: String? = null,
    val city: String? = null,
    val latitude: Double,
    val longitude: Double,
    val distanceFromPreviousKm: Double,
    val durationFromPreviousSeconds: Long
)

@Serializable
data class PurchaseQuantityDto(
    val packages: Double? = null,
    val packageSize: Double? = null,
    val baseUnit: String? = null,
    val targetAmount: Double? = null,
    val suppliedAmount: Double? = null,
    val extraAmount: Double? = null,
    val unitPrice: Double? = null
)

@Serializable
data class RecommendationItemDto(
    val itemId: Long,
    val requestedName: String,
    val requestedQuantity: Double,
    val matchingRule: ShoppingItemRuleDto,
    val matchingStatus: ShoppingItemMatchingStatusDto,
    val resultStatus: RecommendationItemStatusDto,
    val storeId: Long? = null,
    val retailerCode: String? = null,
    val retailerName: String? = null,
    val canonicalProductId: Long? = null,
    val retailerProductId: Long? = null,
    val productName: String? = null,
    val productBrand: String? = null,
    val productBarcode: String? = null,
    val priceDate: String? = null,
    val effectivePrice: Double? = null,
    val lineTotal: Double? = null,
    val priceScope: String? = null,
    val explanation: String,
    val purchaseQuantity: PurchaseQuantityDto? = null,
    // Proizvod je najsličniji koji radnja ima, ne ono što red traži
    // („feta sir" plaćen mladim sirom).
    val substituteNote: String? = null
)

@Serializable
data class OptimizationScenarioDto(
    val type: RecommendationScenarioTypeDto,
    val available: Boolean,
    val complete: Boolean,
    val explanation: String,
    val coveredItems: Int,
    val unmatchedItems: Int,
    val unavailableItems: Int,
    val stopCount: Int,
    val basketCost: Double,
    val routeDistanceKm: Double,
    val routeDurationSeconds: Long,
    val travelCost: Double,
    val timeCost: Double,
    val stopCost: Double,
    val totalCost: Double? = null,
    val savingsComparedWithSingleStore: Double? = null,
    val routeProvider: String,
    val distanceMethod: String,
    val approximateRoute: Boolean,
    val priceSources: List<String> = emptyList(),
    val dataAsOf: String? = null,
    val stores: List<RecommendationStoreDto> = emptyList(),
    val items: List<RecommendationItemDto> = emptyList(),
    val disclaimer: String,
    val onTheWay: OnTheWayDto? = null
) {
    fun onTheWay(item: RecommendationItemDto) = onTheWay?.itemIds?.contains(item.itemId) == true
}

/**
 * Sitne stavke zbog kojih ne vredi ići u još jednu prodavnicu: kupuju se
 * usput, a plan ostaje sa manje prodavnica (izveštaj 20.10.).
 */
@Serializable
data class OnTheWayDto(
    val itemIds: List<Long> = emptyList(),
    val itemNames: List<String> = emptyList(),
    val itemsCost: Double,
    val extraCost: Double,
    val extraSeconds: Long,
    val currency: String
)

/**
 * A chain that publishes prices but not where its shops are. It never enters
 * a plan; it only answers whether somewhere else would have been cheaper.
 */
/** Lanac; bez poznatih adresa prodavnica nikad ne ulazi u plan. */
@Serializable
data class RetailerDto(
    val code: String,
    val name: String,
    val storeLocationsKnown: Boolean = true
)

@Serializable
data class UnlocatedPriceOptionDto(
    val retailerCode: String,
    val retailerName: String,
    val coveredItems: Int,
    val totalItems: Int,
    val lowestBasketCost: Double,
    val highestBasketCost: Double,
    val priceListCount: Int,
    val caveat: String,
    // Mesto za koje je cenovnik, kad ga znamo, i koliko je daleko (km).
    val place: String? = null,
    val distanceKm: Double? = null
)

@Serializable
data class ShoppingRecommendationDto(
    val listId: Long,
    val listName: String,
    val requestedDate: String,
    val candidateStoreCount: Int,
    val evaluatedSingleStoreScenarios: Int,
    val evaluatedTwoStoreCombinations: Int,
    val assumptions: OptimizationAssumptionsDto,
    val singleStore: OptimizationScenarioDto,
    val recommendedBalance: OptimizationScenarioDto,
    val lowestPrice: OptimizationScenarioDto,
    val disclaimer: String,
    val unlocatedPriceOptions: List<UnlocatedPriceOptionDto> = emptyList()
)

@Serializable
enum class ProductReportReasonDto { WRONG_PRICE, NOT_SAME_PRODUCT, OTHER, NOT_IN_STORE }

@Serializable
data class ProductReportRequestDto(
    val reason: ProductReportReasonDto,
    val note: String? = null,
    val retailerProductId: Long? = null,
    val storeId: Long? = null
)

@Serializable
data class ProductReportResponseDto(val id: Long, val status: String)
