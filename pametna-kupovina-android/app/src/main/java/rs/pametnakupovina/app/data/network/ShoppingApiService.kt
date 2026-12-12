package rs.pametnakupovina.app.data.network

import okhttp3.MultipartBody
import retrofit2.Response
import retrofit2.http.Body
import retrofit2.http.DELETE
import retrofit2.http.GET
import retrofit2.http.Multipart
import retrofit2.http.POST
import retrofit2.http.PUT
import retrofit2.http.Part
import retrofit2.http.Path
import retrofit2.http.Query

interface ShoppingApiService {

    @GET("api/v1/products/search")
    suspend fun searchProducts(
        @Query("query") query: String,
        @Query("page") page: Int = 0,
        @Query("limit") limit: Int = 10,
        @Query("includeWithoutPrice") includeWithoutPrice: Boolean = false,
        @Query("latitude") latitude: Double? = null,
        @Query("longitude") longitude: Double? = null,
        @Query("onSale") onSale: Boolean? = null
    ): CanonicalProductSearchPageDto

    @GET("api/v1/products/on-sale")
    suspend fun getSales(
        @Query("category") category: String? = null,
        @Query("retailer") retailer: String? = null,
        @Query("sort") sort: SaleSortDto = SaleSortDto.DISCOUNT,
        @Query("page") page: Int = 0,
        @Query("limit") limit: Int = 20,
        @Query("latitude") latitude: Double? = null,
        @Query("longitude") longitude: Double? = null,
        @Query("radiusMeters") radiusMeters: Int? = null
    ): SalePageDto

    @GET("api/v1/stores/nearby")
    suspend fun getNearbyStores(
        @Query("latitude") latitude: Double,
        @Query("longitude") longitude: Double,
        @Query("radiusMeters") radiusMeters: Int,
        @Query("limit") limit: Int
    ): List<NearbyStoreDto>

    @GET("api/v1/places")
    suspend fun searchPlaces(@Query("query") query: String): List<PlaceDto>

    /** 204 kad mapa na toj tački nema adresu. */
    @GET("api/v1/places/reverse")
    suspend fun placeAt(
        @Query("latitude") latitude: Double,
        @Query("longitude") longitude: Double
    ): Response<PlaceDto>

    @GET("api/v1/products/families/{productFamilyId}")
    suspend fun getProductFamily(
        @Path("productFamilyId") productFamilyId: Long
    ): ProductFamilyDetailsDto

    @GET("api/v1/products/{canonicalProductId}")
    suspend fun getProductDetails(
        @Path("canonicalProductId") canonicalProductId: Long,
        @Query("date") date: String? = null,
        @Query("historyLimit") historyLimit: Int = 30
    ): CanonicalProductDetailsDto

    @GET("api/v1/loyalty-cards")
    suspend fun getLoyaltyCards(): List<LoyaltyCardDto>

    @POST("api/v1/loyalty-cards")
    suspend fun addLoyaltyCard(
        @Body request: AddLoyaltyCardRequestDto
    ): LoyaltyCardDto

    @DELETE("api/v1/loyalty-cards/{cardId}")
    suspend fun deleteLoyaltyCard(@Path("cardId") cardId: Long)

    @Multipart
    @POST("api/v1/receipts/file")
    suspend fun scanReceiptFile(@Part file: MultipartBody.Part): ReceiptDto

    @GET("api/v1/receipts/habits")
    suspend fun getHabits(
        @Query("limit") limit: Int = 20
    ): List<HabitDto>

    @GET("api/v1/receipts/usual")
    suspend fun getUsualProducts(
        @Query("query") query: String,
        @Query("limit") limit: Int = 3,
        @Query("latitude") latitude: Double? = null,
        @Query("longitude") longitude: Double? = null
    ): List<UsualProductDto>

    @POST("api/v1/receipts")
    suspend fun scanReceipt(
        @Body request: ScanReceiptRequestDto
    ): ReceiptDto

    @GET("api/v1/receipts")
    suspend fun getReceipts(
        @Query("limit") limit: Int = 50
    ): List<ReceiptDto>

    @GET("api/v1/receipts/{receiptId}")
    suspend fun getReceipt(@Path("receiptId") receiptId: Long): ReceiptDto

    @GET("api/v1/receipts/spending")
    suspend fun getSpending(@Query("month") month: String): SpendingDto

    @GET("api/v1/accounts/me")
    suspend fun getAccount(): AccountStateDto

    @POST("api/v1/accounts/sign-in/google")
    suspend fun signInWithGoogle(
        @Body request: GoogleSignInRequestDto
    ): AccountStateDto

    @DELETE("api/v1/accounts/me")
    suspend fun deleteAccount()

    @GET("api/v1/accounts/me/trip-costs")
    suspend fun getTripCosts(): TripCostsDto

    @PUT("api/v1/accounts/me/trip-costs")
    suspend fun saveTripCosts(@Body request: TripCostRequestDto): TripCostsDto

    @GET("api/v1/accounts/devices")
    suspend fun getAccountDevices(): List<AccountDeviceDto>

    @DELETE("api/v1/accounts/devices/{deviceId}")
    suspend fun removeAccountDevice(@Path("deviceId") deviceId: Long)

    @DELETE("api/v1/sessions/current")
    suspend fun signOut()

    @POST("api/v1/crash-reports")
    suspend fun reportCrash(@Body report: CrashReportDto)

    @POST("api/v1/accounts/invite")
    suspend fun createInvite(): InviteDto

    @POST("api/v1/accounts/join")
    suspend fun joinHousehold(@Body request: JoinRequestDto): AccountStateDto

    @GET("api/v1/accounts/household")
    suspend fun getHousehold(): HouseholdDto

    @PUT("api/v1/accounts/household/me")
    suspend fun renameHouseholdMember(@Body request: HouseholdRenameRequestDto): HouseholdDto

    @GET("api/v1/accounts/household/live")
    suspend fun getHouseholdLive(@Query("after") after: Long?): HouseholdLiveDto

    @POST("api/v1/shopping-lists/{listId}/trip")
    suspend fun startShoppingTrip(
        @Path("listId") listId: Long,
        @Body request: ShoppingTripRequestDto
    ): ShoppingTripDto

    @PUT("api/v1/accounts/household/trip")
    suspend fun updateShoppingTrip(@Body request: ShoppingTripRequestDto): ShoppingTripDto

    @DELETE("api/v1/accounts/household/trip")
    suspend fun endShoppingTrip()

    @POST("api/v1/shopping-lists")
    suspend fun createShoppingList(
        @Body request: CreateShoppingListRequestDto
    ): ShoppingListSummaryDto

    @GET("api/v1/shopping-lists")
    suspend fun getShoppingLists(): List<ShoppingListSummaryDto>

    @GET("api/v1/shopping-lists/{listId}")
    suspend fun getShoppingList(
        @Path("listId") listId: Long
    ): ShoppingListDto

    /** Isti spisak po nasumičnom ID-ju (link domaćinstva iz novije web verzije). */
    @GET("api/v1/shopping-lists/{listRef}")
    suspend fun getShoppingListByRef(
        @Path("listRef") listRef: String
    ): ShoppingListDto

    @POST("api/v1/shopping-lists/{listId}/items")
    suspend fun addShoppingListItem(
        @Path("listId") listId: Long,
        @Body request: AddShoppingListItemRequestDto
    ): ShoppingListItemDto

    @POST("api/v1/shopping-lists/{listId}/items/paste")
    suspend fun pasteShoppingListItems(
        @Path("listId") listId: Long,
        @Body request: PasteShoppingListItemsRequestDto
    ): PasteShoppingListItemsResponseDto

    @PUT("api/v1/shopping-lists/{listId}/items/{itemId}")
    suspend fun updateShoppingListItem(
        @Path("listId") listId: Long,
        @Path("itemId") itemId: Long,
        @Body request: UpdateShoppingListItemRequestDto
    ): ShoppingListItemDto

    @DELETE("api/v1/shopping-lists/{listId}/items/{itemId}")
    suspend fun deleteShoppingListItem(
        @Path("listId") listId: Long,
        @Path("itemId") itemId: Long
    ): Response<Unit>

    @POST("api/v1/shopping-lists/{listId}/matching")
    suspend fun matchShoppingList(
        @Path("listId") listId: Long,
        @Query("includeProductsWithoutBarcode") includeProductsWithoutBarcode: Boolean = true
    ): ShoppingListMatchingDto

    @POST("api/v1/shopping-lists/{listId}/items/{itemId}/matching")
    suspend fun matchShoppingListItem(
        @Path("listId") listId: Long,
        @Path("itemId") itemId: Long,
        @Query("includeProductsWithoutBarcode") includeProductsWithoutBarcode: Boolean = true
    ): ShoppingItemMatchResultDto

    /** „Neka aplikacija izabere": vrsta i količina iz naziva, ostale reči ne smetaju. */
    @PUT("api/v1/shopping-lists/{listId}/items/{itemId}/any-of-kind")
    suspend fun useAnyOfTheKind(
        @Path("listId") listId: Long,
        @Path("itemId") itemId: Long
    ): ShoppingListItemDto

    @GET("api/v1/retailers")
    suspend fun getRetailers(): List<RetailerDto>

    @PUT("api/v1/shopping-lists/{listId}/items/{itemId}/match")
    suspend fun resolveShoppingItemMatch(
        @Path("listId") listId: Long,
        @Path("itemId") itemId: Long,
        @Body request: ResolveShoppingItemMatchRequestDto
    ): ShoppingListItemDto

    @GET("api/v1/shopping-lists/{listId}/recommendations")
    suspend fun getRecommendations(
        @Path("listId") listId: Long,
        @Query("latitude") latitude: Double,
        @Query("longitude") longitude: Double,
        @Query("date") date: String? = null,
        @Query("travelMode") travelMode: String? = null,
        @Query("unlocated") unlocated: Boolean? = null,
        @Query("radiusMeters") radiusMeters: Int? = null
    ): ShoppingRecommendationDto

    @GET("api/v1/shopping-lists/{listId}/recommendations/unlocated-price-options")
    suspend fun getUnlocatedPriceOptions(
        @Path("listId") listId: Long,
        @Query("date") date: String? = null,
        @Query("latitude") latitude: Double? = null,
        @Query("longitude") longitude: Double? = null
    ): List<UnlocatedPriceOptionDto>

    @POST("api/v1/products/{canonicalProductId}/reports")
    suspend fun reportProduct(
        @Path("canonicalProductId") canonicalProductId: Long,
        @Body request: ProductReportRequestDto
    ): ProductReportResponseDto
}
