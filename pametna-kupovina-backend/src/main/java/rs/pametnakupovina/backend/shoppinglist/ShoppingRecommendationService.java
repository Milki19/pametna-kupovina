package rs.pametnakupovina.backend.shoppinglist;

import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;
import rs.pametnakupovina.backend.market.Market;
import rs.pametnakupovina.backend.market.MarketRepository;
import rs.pametnakupovina.backend.routing.RouteMatrix;
import rs.pametnakupovina.backend.routing.RouteMatrixEntry;
import rs.pametnakupovina.backend.routing.RouteMatrixProvider;
import rs.pametnakupovina.backend.routing.RouteWaypoint;
import rs.pametnakupovina.backend.store.NearbyStore;
import rs.pametnakupovina.backend.store.NearbyStoreRepository;

import java.math.BigDecimal;
import java.math.RoundingMode;
import rs.pametnakupovina.backend.SingleFlight;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.stream.Collectors;

@Service
public class ShoppingRecommendationService {

    /** A chain's price list for a town farther than this comes last. */
    static final double FAR_PRICE_LIST_KM = 50;

    /** ponytail: krug i broj dodatnih radnji su procena; podesiti po povratnim informacijama. */
    private static final int FARTHER_RADIUS_METERS = 40_000;
    private static final int FARTHER_STORES = 3;


    private static final String USER_WAYPOINT_ID = "USER";
    private static final String DISCLAIMER =
            "Prikazane cene su iz cenovnika za navedeni datum; "
                    + "zalihe i cena na kasi nisu garantovane.";

    /** Beyond four, the database rather than the query becomes the queue. */
    private static final int MAX_PARALLEL_OFFER_QUERIES = 4;

    /** "Samo radnje do 1 km" and nothing tighter: below this nothing is left. */
    private static final int MIN_RADIUS_METERS = 300;

    private final ShoppingListRepository shoppingListRepository;
    private final NearbyStoreRepository nearbyStoreRepository;
    private final StoreShoppingOfferRepository offerRepository;
    private final RouteMatrixProvider routeMatrixProvider;
    private final ShoppingOptimizationProperties properties;
    private final MarketRepository marketRepository;
    private final BaseKindPrices baseKindPrices;
    // The same plan asked for by several people at once (or by one, twice) is
    // worked out once: five at once were answered after 1, 2, 3, 4 and 5 s on
    // the server's two cores (peti test, 1.11.2026).
    private final SingleFlight<List<Object>> plansInFlight = new SingleFlight<>();

    public ShoppingRecommendationService(
            ShoppingListRepository shoppingListRepository,
            NearbyStoreRepository nearbyStoreRepository,
            StoreShoppingOfferRepository offerRepository,
            RouteMatrixProvider routeMatrixProvider,
            ShoppingOptimizationProperties properties,
            MarketRepository marketRepository
    ) {
        this(shoppingListRepository, nearbyStoreRepository, offerRepository, routeMatrixProvider,
                properties, marketRepository, BaseKindPrices.NONE);
    }

    @org.springframework.beans.factory.annotation.Autowired
    public ShoppingRecommendationService(
            ShoppingListRepository shoppingListRepository,
            NearbyStoreRepository nearbyStoreRepository,
            StoreShoppingOfferRepository offerRepository,
            RouteMatrixProvider routeMatrixProvider,
            ShoppingOptimizationProperties properties,
            MarketRepository marketRepository,
            BaseKindPrices baseKindPrices
    ) {
        this.baseKindPrices = baseKindPrices;
        this.shoppingListRepository = shoppingListRepository;
        this.nearbyStoreRepository = nearbyStoreRepository;
        this.offerRepository = offerRepository;
        this.routeMatrixProvider = routeMatrixProvider;
        this.properties = properties;
        this.marketRepository = marketRepository;
    }

    /**
     * @param requestedDate the day the prices are for; without one, today
     *                      where the list's market is
     */
    public ShoppingRecommendationResponse recommend(
            Long listId,
            double latitude,
            double longitude,
            LocalDate requestedDate
    ) {
        return recommend(listId, latitude, longitude, requestedDate, TravelMode.DRIVING);
    }

    public ShoppingRecommendationResponse recommend(
            Long listId,
            double latitude,
            double longitude,
            LocalDate requestedDate,
            TravelMode travelMode
    ) {
        return recommend(listId, latitude, longitude, requestedDate, travelMode, true);
    }

    /**
     * @param includeUnlocated also prices the chains without shop addresses.
     *                         They are most of the work and none of the plan:
     *                         a client that asks for them on their own
     *                         ({@link #unlocatedPriceOptions}) gets the plan
     *                         without waiting for them.
     */
    public ShoppingRecommendationResponse recommend(
            Long listId,
            double latitude,
            double longitude,
            LocalDate requestedDate,
            TravelMode travelMode,
            boolean includeUnlocated
    ) {
        return recommend(listId, latitude, longitude, requestedDate, travelMode, includeUnlocated, null);
    }

    /**
     * @param radiusMeters only shops this close, for "Samo radnje do 1 km"
     *                     after a plan on foot came out too long; nothing
     *                     farther is looked for either. Without one, the
     *                     usual circle for the way of travel.
     */
    public ShoppingRecommendationResponse recommend(
            Long listId,
            double latitude,
            double longitude,
            LocalDate requestedDate,
            TravelMode travelMode,
            boolean includeUnlocated,
            Integer radiusMeters
    ) {
        validate(latitude, longitude);
        boolean walking = travelMode == TravelMode.WALKING;
        int usualRadius = walking
                ? properties.getWalkingCandidateRadiusMeters()
                : properties.getCandidateRadiusMeters();
        if (radiusMeters != null
                && (radiusMeters < MIN_RADIUS_METERS || radiusMeters > usualRadius)) {
            throw badRequest("Krug mora biti između " + MIN_RADIUS_METERS
                    + " i " + usualRadius + " m");
        }
        int candidateRadius = radiusMeters != null ? radiusMeters : usualRadius;

        ShoppingListResponse shoppingList = shoppingListRepository
                .findById(listId)
                .orElseThrow(() -> new ResponseStatusException(
                        HttpStatus.NOT_FOUND,
                        "Spisak nije pronađen: " + listId
                ));

        // Prices, travel costs and "today" are the market's; a shop across
        // the border quotes another currency and never enters the plan. The
        // value of an hour and of a stop is the account's, where it set one.
        Market market = marketRepository.forPlanningShoppingList(listId);
        LocalDate asOfDate = requestedDate != null
                ? requestedDate
                : market.today();

        if (asOfDate.isAfter(market.today())) {
            throw badRequest(
                    "Datum obračuna ne može biti u budućnosti"
            );
        }

        List<String> blockingNames = shoppingList.items().stream()
                .filter(item -> item.matchingRule()
                        == ShoppingItemRule.EXACT_PRODUCT)
                .filter(item -> item.matchingStatus()
                        == ShoppingItemMatchingStatus.PENDING
                        || item.matchingStatus()
                        == ShoppingItemMatchingStatus.NEEDS_CONFIRMATION)
                .map(ShoppingListItemResponse::name)
                .toList();

        // Names, not ids: the shopper reads this (temeljni test 11.12.2026).
        if (!blockingNames.isEmpty()) {
            throw new ResponseStatusException(
                    HttpStatus.CONFLICT,
                    "Potvrdite važne stavke pre optimizacije: "
                            + String.join(", ", blockingNames.stream().limit(5).toList())
                            + (blockingNames.size() > 5 ? " i još " + (blockingNames.size() - 5) : "")
                            + "."
            );
        }

        // Everything the plan depends on: the list as it is now (items,
        // quantities, chosen products), the market with the account's costs,
        // the day, the place and how the shopper travels. The place is held
        // only while the plan is being worked out.
        List<Object> sameRequest = java.util.Arrays.asList(
                listId, shoppingList, market, asOfDate, latitude, longitude,
                travelMode, includeUnlocated, radiusMeters);
        return plansInFlight.run(sameRequest, () -> plan(
                listId, latitude, longitude, walking, includeUnlocated,
                radiusMeters, candidateRadius, shoppingList, market, asOfDate));
    }

    private ShoppingRecommendationResponse plan(
            Long listId,
            double latitude,
            double longitude,
            boolean walking,
            boolean includeUnlocated,
            Integer radiusMeters,
            int candidateRadius,
            ShoppingListResponse shoppingList,
            Market market,
            LocalDate asOfDate
    ) {
        List<NearbyStore> nearbyStores =
                nearbyStoreRepository.findPricingEligibleNearby(
                        market.id(),
                        latitude,
                        longitude,
                        candidateRadius,
                        properties.getMaxCandidateStores()
                );

        List<Long> storeIds = nearbyStores.stream()
                .map(NearbyStore::storeId)
                .toList();

        // The same query answered the nearby shops and the chains without an
        // address, one after the other, and matching every item against every
        // chain is what it spends its time on. Asking once for both costs a
        // little more than the larger half and saves the whole smaller one.
        List<StoreShoppingOfferRepository.PriceListEntry> priceListEntries =
                includeUnlocated
                        ? offerRepository.findPriceListEntriesWithoutLocation(market.id(), latitude, longitude)
                        : List.of();

        Map<String, List<Long>> storesByChain = new LinkedHashMap<>();
        nearbyStores.forEach(store -> storesByChain
                .computeIfAbsent(store.retailerCode(), code -> new ArrayList<>())
                .add(store.storeId()));
        priceListEntries.forEach(entry -> storesByChain
                .computeIfAbsent(entry.retailerCode(), code -> new ArrayList<>())
                .add(entry.storeId()));

        List<StoreItemOffer> pricedOfferRows =
                findOffersForChains(listId, storesByChain, asOfDate);
        // What the item usually costs here, from every shop asked; an offer
        // far above it, or nine boxes for one pack, never enters a plan.
        Map<Long, BigDecimal> usualUnitPrices = PlanRules.usualUnitPrices(pricedOfferRows);
        Map<Long, BigDecimal> usualLinePrices = PlanRules.usualLinePrices(pricedOfferRows);
        // How much a line usually brings, so a much bigger pack says so.
        Map<String, BigDecimal> usualAmounts = PlanRules.usualAmounts(pricedOfferRows);
        // A line that names only a base kind ("riba") is judged against what
        // the whole kind costs in the market, not only the few offers around.
        Map<Long, PlanRules.KindLimit> kindLimits = kindLimits(listId, market);
        Map<Long, Map<Long, DearOfKind>> dearOfKind = new java.util.HashMap<>();
        List<StoreItemOffer> allOfferRows = withinBaseKinds(
                PlanRules.keep(pricedOfferRows, usualUnitPrices, usualLinePrices),
                kindLimits, dearOfKind);

        Set<Long> nearbyStoreIds = Set.copyOf(storeIds);
        List<StoreItemOffer> offerRows = allOfferRows.stream()
                .filter(offer -> nearbyStoreIds.contains(offer.storeId()))
                .toList();
        List<StoreItemOffer> priceListOffers = allOfferRows.stream()
                .filter(offer -> !nearbyStoreIds.contains(offer.storeId()))
                .toList();

        offerRows = preferFreshOffers(
                offerRows,
                asOfDate,
                properties.getMaxPriceAgeDays()
        );

        Map<Long, Map<Long, StoreItemOffer>> offersByStore =
                groupOffersByStore(offerRows);

        Set<Long> itemsWithAnyNearbyOffer = offerRows.stream()
                .filter(StoreItemOffer::available)
                .map(StoreItemOffer::itemId)
                .collect(java.util.stream.Collectors.toCollection(java.util.HashSet::new));

        // Izabran proizvod koji nema nijedna prodavnica u krugu traži se
        // dalje: najbliža radnja lanca koji ga prodaje ulazi u plan, pa plan
        // (prvo pokrivenost, pa cena) sam odluči da li vredi skoknuti tamo.
        List<ShoppingListItemResponse> missing = shoppingList.items().stream()
                .filter(item -> item.matchingRule() != ShoppingItemRule.FLEXIBLE_CATEGORY)
                .filter(item -> !itemsWithAnyNearbyOffer.contains(item.id()))
                .toList();
        List<Long> missingFamilies = missing.stream()
                .map(ShoppingListItemResponse::matchedProductFamilyId)
                .filter(java.util.Objects::nonNull).distinct().toList();
        List<Long> missingProducts = missing.stream()
                .map(ShoppingListItemResponse::matchedCanonicalProductId)
                .filter(java.util.Objects::nonNull).distinct().toList();
        // On foot only shops within walking reach: eggs from a shop 15 km
        // away are no plan for someone walking (utisak 31.10.).
        int fartherRadius = walking
                ? properties.getWalkingCandidateRadiusMeters()
                : FARTHER_RADIUS_METERS;
        if (radiusMeters == null
                && (!missingFamilies.isEmpty() || !missingProducts.isEmpty())) {
            List<NearbyStore> fartherStores = nearbyStoreRepository
                    .findNearestCarrying(market.id(), latitude, longitude,
                            missingFamilies, missingProducts,
                            fartherRadius, FARTHER_STORES)
                    .stream()
                    .filter(store -> !nearbyStoreIds.contains(store.storeId()))
                    .toList();
            if (!fartherStores.isEmpty()) {
                Map<String, List<Long>> fartherByChain = new LinkedHashMap<>();
                fartherStores.forEach(store -> fartherByChain
                        .computeIfAbsent(store.retailerCode(), code -> new ArrayList<>())
                        .add(store.storeId()));
                Set<Long> fartherIds = fartherStores.stream()
                        .map(NearbyStore::storeId)
                        .collect(java.util.stream.Collectors.toSet());
                List<StoreItemOffer> fartherPriced =
                        findOffersForChains(listId, fartherByChain, asOfDate).stream()
                                .filter(offer -> fartherIds.contains(offer.storeId()))
                                .toList();
                Map<Long, BigDecimal> fartherUsual = new java.util.HashMap<>(
                        PlanRules.usualUnitPrices(fartherPriced));
                fartherUsual.putAll(usualUnitPrices);
                Map<Long, BigDecimal> fartherUsualLines = new java.util.HashMap<>(
                        PlanRules.usualLinePrices(fartherPriced));
                fartherUsualLines.putAll(usualLinePrices);
                List<StoreItemOffer> fartherOffers = preferFreshOffers(
                        withinBaseKinds(
                                PlanRules.keep(fartherPriced, fartherUsual, fartherUsualLines),
                                kindLimits, dearOfKind),
                        asOfDate,
                        properties.getMaxPriceAgeDays()
                );
                nearbyStores = java.util.stream.Stream
                        .concat(nearbyStores.stream(), fartherStores.stream())
                        .toList();
                offerRows = java.util.stream.Stream
                        .concat(offerRows.stream(), fartherOffers.stream())
                        .toList();
                offersByStore = groupOffersByStore(offerRows);
                fartherOffers.stream()
                        .filter(StoreItemOffer::available)
                        .map(StoreItemOffer::itemId)
                        .forEach(itemsWithAnyNearbyOffer::add);
            }
        }

        List<CandidatePlan> singleStorePlans = new ArrayList<>();

        for (NearbyStore store : nearbyStores) {
            singleStorePlans.add(
                    createPlan(
                            List.of(store),
                            shoppingList.items(),
                            offersByStore
                    )
            );
        }

        List<CandidatePlan> twoStorePlans = new ArrayList<>();

        for (int first = 0;
             first < nearbyStores.size();
             first++) {
            for (int second = first + 1;
                 second < nearbyStores.size();
                 second++) {
                twoStorePlans.add(
                        createPlan(
                                List.of(
                                        nearbyStores.get(first),
                                        nearbyStores.get(second)
                                ),
                                shoppingList.items(),
                                offersByStore
                        )
                );
            }
        }

        RouteMatrix drivingMatrix = createRouteMatrix(
                latitude,
                longitude,
                nearbyStores
        );
        RouteMatrix routeMatrix = walking ? onFoot(drivingMatrix) : drivingMatrix;
        // One cost for every way of going (TripCost): on foot the kilometre
        // is free and the hour counts at the shopper's price.
        TripPrices prices = tripPrices(market, walking);

        List<EvaluatedPlan> evaluatedSingles =
                singleStorePlans.stream()
                        .map(plan -> evaluate(plan, routeMatrix, prices))
                        .toList();

        List<EvaluatedPlan> evaluatedAll = new ArrayList<>(
                evaluatedSingles
        );

        evaluatedAll.addAll(
                twoStorePlans.stream()
                        .map(plan -> evaluate(plan, routeMatrix, prices))
                        .toList()
        );

        // Jedna stanica je najbolja radnja za jedan odlazak: put i vreme se
        // računaju kao i u planu Najbolje ukupno. Po samoj korpi bi pobedila
        // radnja 13 km dalje koja je jeftinija za par dinara, pa bi taj plan
        // bio i skuplji i dalji od plana sa radnjom iza ćoška.
        EvaluatedPlan bestSingle = chooseByTotalCost(
                missingOnlyWhatFewShopsHave(evaluatedSingles, nearbyStores, offersByStore));
        EvaluatedPlan lowestPrice = chooseByBasket(evaluatedAll);
        EvaluatedPlan recommended = chooseByTotalCost(evaluatedAll);

        // Test 20.10.: Najbolje ukupno was +238 RSD and half an hour longer
        // than one shop, only to cover wet wipes at 25 RSD. An item worth
        // less than a stop is bought on the way instead.
        OnTheWay onTheWay = null;
        if (recommended != null && bestSingle != null
                && recommended.plan().coveredItems() > bestSingle.plan().coveredItems()) {
            EvaluatedPlan withoutSmallOnes = chooseByTotalCost(evaluatedAll.stream()
                    .filter(plan -> plan.plan().coveredItems() == bestSingle.plan().coveredItems())
                    .toList());
            onTheWay = smallItemsOnTheWay(recommended, withoutSmallOnes, market, walking);
            if (onTheWay != null) {
                recommended = withoutSmallOnes;
            }
        }

        // Every rule the shown plans keep lives in PlanGuard (V155), and it
        // is the last step for every filter: 1 km, the walking circle, the
        // farther shops, by car. Each of them is a request of its own and
        // ends here, so no filter can leave Najbolje ukupno dearer in total
        // than another plan that buys the same (šesti test 6.11.).
        PlanSet<EvaluatedPlan> guarded = PlanGuard.guard(
                new PlanSet<>(bestSingle, recommended, lowestPrice));
        EvaluatedPlan shownSingle = guarded.singleStore();
        if (guarded.bestTotal() != recommended) {
            // "Kupi usput" was worked out for the plan the guard replaced.
            onTheWay = null;
        }
        recommended = guarded.bestTotal();
        lowestPrice = guarded.lowestBasket();

        OptimizationScenarioResponse singleScenario = buildScenario(
                RecommendationScenarioType.SINGLE_STORE,
                shownSingle,
                shownSingle,
                shoppingList.items(),
                itemsWithAnyNearbyOffer,
                routeMatrix,
                null,
                walking,
                candidateRadius,
                usualAmounts,
                dearOfKind
        );

        OptimizationScenarioResponse recommendedScenario = buildScenario(
                RecommendationScenarioType.RECOMMENDED_BALANCE,
                recommended,
                shownSingle,
                shoppingList.items(),
                itemsWithAnyNearbyOffer,
                routeMatrix,
                onTheWay,
                walking,
                candidateRadius,
                usualAmounts,
                dearOfKind
        );

        OptimizationScenarioResponse lowestPriceScenario = buildScenario(
                RecommendationScenarioType.LOWEST_PRICE,
                lowestPrice,
                shownSingle,
                shoppingList.items(),
                itemsWithAnyNearbyOffer,
                routeMatrix,
                null,
                walking,
                candidateRadius,
                usualAmounts,
                dearOfKind
        );

        return new ShoppingRecommendationResponse(
                shoppingList.id(),
                shoppingList.name(),
                asOfDate,
                nearbyStores.size(),
                singleStorePlans.size(),
                twoStorePlans.size(),
                assumptions(market, walking, candidateRadius),
                singleScenario,
                recommendedScenario,
                lowestPriceScenario,
                findUnlocatedPriceOptions(
                        priceListEntries,
                        priceListOffers,
                        shoppingList.items().size()
                ),
                DISCLAIMER
        );
    }

    /**
     * The chains without shop addresses on their own, for a client that asked
     * for the plan without them. Their offers do not depend on the shops
     * nearby, so they are the same as in the plan's answer.
     */
    public List<UnlocatedPriceOption> unlocatedPriceOptions(
            Long listId,
            LocalDate requestedDate
    ) {
        return unlocatedPriceOptions(listId, requestedDate, null, null);
    }

    /**
     * {@link #unlocatedPriceOptions(Long, LocalDate)}, with the shopper's
     * position when the client sends it: a chain whose list is for a far
     * town then comes last (temeljni test 11.12.2026).
     */
    public List<UnlocatedPriceOption> unlocatedPriceOptions(
            Long listId,
            LocalDate requestedDate,
            Double latitude,
            Double longitude
    ) {
        ShoppingListResponse shoppingList = shoppingListRepository
                .findById(listId)
                .orElseThrow(() -> new ResponseStatusException(
                        HttpStatus.NOT_FOUND,
                        "Spisak nije pronađen: " + listId
                ));
        Market market = marketRepository.forPlanningShoppingList(listId);
        LocalDate asOfDate = requestedDate != null
                ? requestedDate
                : market.today();

        if (asOfDate.isAfter(market.today())) {
            throw badRequest(
                    "Datum obračuna ne može biti u budućnosti"
            );
        }

        List<StoreShoppingOfferRepository.PriceListEntry> priceListEntries =
                offerRepository.findPriceListEntriesWithoutLocation(market.id(), latitude, longitude);
        Map<String, List<Long>> storesByChain = new LinkedHashMap<>();
        priceListEntries.forEach(entry -> storesByChain
                .computeIfAbsent(entry.retailerCode(), code -> new ArrayList<>())
                .add(entry.storeId()));

        return findUnlocatedPriceOptions(
                priceListEntries,
                findOffersForChains(listId, storesByChain, asOfDate),
                shoppingList.items().size()
        );
    }

    /**
     * The offer query works out each chain's candidate products on its own,
     * so chains split into groups never repeat each other's work. The groups
     * run side by side; with one core they run as one query, as before.
     */
    private List<StoreItemOffer> findOffersForChains(
            Long listId,
            Map<String, List<Long>> storesByChain,
            LocalDate asOfDate
    ) {
        if (storesByChain.isEmpty()) {
            return List.of();
        }

        // Four groups even on the server's two cores: two groups by shop
        // count took 2.5 s and 4.6 s, one core idle for the last two seconds.
        // Smaller groups keep both cores busy until the plan is done.
        int groupCount = Math.min(
                storesByChain.size(),
                Runtime.getRuntime().availableProcessors() > 1 ? MAX_PARALLEL_OFFER_QUERIES : 1
        );
        List<List<Long>> groups = new ArrayList<>();
        for (int index = 0; index < groupCount; index++) {
            groups.add(new ArrayList<>());
        }

        // Largest chains first, each into the lightest group so far.
        storesByChain.values().stream()
                .sorted(Comparator.comparingInt(List<Long>::size).reversed())
                .forEach(chainStores -> groups.stream()
                        .min(Comparator.comparingInt(List::size))
                        .orElseThrow()
                        .addAll(chainStores));

        if (groupCount == 1) {
            return offerRepository.findOffers(listId, groups.getFirst(), asOfDate, true);
        }

        try (ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor()) {
            List<Future<List<StoreItemOffer>>> queries = groups.stream()
                    .map(group -> executor.submit(
                            () -> offerRepository.findOffers(listId, group, asOfDate, true)
                    ))
                    .toList();

            List<StoreItemOffer> offers = new ArrayList<>();
            for (Future<List<StoreItemOffer>> query : queries) {
                offers.addAll(query.get());
            }

            // Each shop sits in one group, so a stable sort by shop keeps every
            // shop's items in the order the query returned them.
            offers.sort(Comparator.comparing(StoreItemOffer::storeId));
            return offers;
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Računanje ponuda je prekinuto.", exception);
        } catch (ExecutionException exception) {
            throw exception.getCause() instanceof RuntimeException runtime
                    ? runtime
                    : new IllegalStateException(exception.getCause());
        }
    }

    /**
     * Prices the basket against chains that publish prices but no shop
     * locations. These never enter a route or a scenario; they only answer
     * whether the shopper is leaving money on the table somewhere we cannot
     * send them.
     */
    private List<UnlocatedPriceOption> findUnlocatedPriceOptions(
            List<StoreShoppingOfferRepository.PriceListEntry> entries,
            List<StoreItemOffer> offers,
            int totalItems
    ) {
        if (entries.isEmpty() || offers.isEmpty()) {
            return List.of();
        }

        Map<Long, StoreShoppingOfferRepository.PriceListEntry> entryById =
                entries.stream().collect(Collectors.toMap(
                        StoreShoppingOfferRepository.PriceListEntry::storeId,
                        entry -> entry
                ));

        // One basket per published price list, then the range per chain.
        Map<Long, List<StoreItemOffer>> byEntry = offers.stream()
                .collect(Collectors.groupingBy(StoreItemOffer::storeId));

        Map<String, List<PricedList>> byRetailer = new LinkedHashMap<>();

        for (Map.Entry<Long, List<StoreItemOffer>> entry
                : byEntry.entrySet()) {
            StoreShoppingOfferRepository.PriceListEntry priceList =
                    entryById.get(entry.getKey());

            if (priceList == null) {
                continue;
            }

            int covered = 0;
            BigDecimal basket = BigDecimal.ZERO;

            for (StoreItemOffer offer : entry.getValue()) {
                if (offer.available() && offer.lineTotal() != null) {
                    covered++;
                    basket = basket.add(offer.lineTotal());
                }
            }

            if (covered == 0) {
                continue;
            }

            byRetailer.computeIfAbsent(
                    priceList.retailerCode(),
                    code -> new ArrayList<>()
            ).add(new PricedList(priceList, covered, basket));
        }

        List<UnlocatedPriceOption> options = new ArrayList<>();

        for (List<PricedList> pricedLists : byRetailer.values()) {
            int bestCoverage = pricedLists.stream()
                    .mapToInt(PricedList::coveredItems)
                    .max()
                    .orElse(0);

            // Comparing a full basket with a partial one would be misleading,
            // so only the lists that cover the most items form the range.
            List<PricedList> comparable = pricedLists.stream()
                    .filter(priced -> priced.coveredItems() == bestCoverage)
                    .toList();

            BigDecimal lowest = comparable.stream()
                    .map(PricedList::basketCost)
                    .min(BigDecimal::compareTo)
                    .orElse(BigDecimal.ZERO);
            BigDecimal highest = comparable.stream()
                    .map(PricedList::basketCost)
                    .max(BigDecimal::compareTo)
                    .orElse(BigDecimal.ZERO);

            StoreShoppingOfferRepository.PriceListEntry first =
                    comparable.getFirst().entry();
            // The nearest of its lists, where we know the town: the shopper
            // could go there.
            StoreShoppingOfferRepository.PriceListEntry nearest = comparable.stream()
                    .map(PricedList::entry)
                    .filter(entry -> entry.distanceMeters() != null)
                    .min(Comparator.comparingDouble(StoreShoppingOfferRepository.PriceListEntry::distanceMeters))
                    .orElse(null);
            String place = nearest != null ? nearest.place()
                    : comparable.stream().map(priced -> priced.entry().place())
                            .filter(java.util.Objects::nonNull).findFirst().orElse(null);
            Double distance = nearest == null ? null : nearest.distanceMeters();

            options.add(new UnlocatedPriceOption(
                    first.retailerCode(),
                    first.retailerName(),
                    bestCoverage,
                    totalItems,
                    lowest.setScale(2, RoundingMode.HALF_UP),
                    highest.setScale(2, RoundingMode.HALF_UP),
                    comparable.size(),
                    comparable.size() > 1
                            ? "Ovaj lanac ne objavljuje adrese objekata, a ima "
                                    + counted(comparable.size(),
                                            "različit cenovnik",
                                            "različita cenovnika",
                                            "različitih cenovnika")
                                    + ". Ne znamo koji"
                                    + " važi za prodavnicu kod tebe."
                            : place != null
                            ? "Ovaj lanac ne objavljuje adrese objekata. Cenovnik je za mesto "
                                    + place
                                    + (distance == null ? "." : ", oko " + Math.round(distance / 1000) + " km od tebe.")
                            : "Ovaj lanac ne objavljuje adrese objekata, pa ne"
                                    + " možemo da ti kažemo u koju prodavnicu"
                                    + " da odeš niti koliko je daleko.",
                    place,
                    distance == null ? null : Math.round(distance / 100) / 10.0
            ));
        }

        // A cheap basket of three items is no answer for a list of twenty:
        // the chains that cover the most come first, then the cheaper one.
        // A chain whose list is for a town far away is no answer either: it
        // comes after every one the shopper could reach.
        options.sort(Comparator
                .comparing((UnlocatedPriceOption option) -> option.distanceKm() != null
                        && option.distanceKm() > FAR_PRICE_LIST_KM)
                .thenComparing(Comparator.comparingInt(UnlocatedPriceOption::coveredItems).reversed())
                .thenComparing(UnlocatedPriceOption::lowestBasketCost));

        return List.copyOf(options);
    }

    private record PricedList(
            StoreShoppingOfferRepository.PriceListEntry entry,
            int coveredItems,
            BigDecimal basketCost
    ) {
    }

    private Map<Long, Map<Long, StoreItemOffer>> groupOffersByStore(
            List<StoreItemOffer> offerRows
    ) {
        Map<Long, Map<Long, StoreItemOffer>> grouped =
                new LinkedHashMap<>();

        for (StoreItemOffer row : offerRows) {
            grouped.computeIfAbsent(
                    row.storeId(),
                    ignored -> new LinkedHashMap<>()
            ).put(row.itemId(), row);
        }

        return grouped;
    }

    static List<StoreItemOffer> preferFreshOffers(
            List<StoreItemOffer> offers,
            LocalDate asOfDate,
            int maxPriceAgeDays
    ) {
        LocalDate oldestFreshDate = asOfDate.minusDays(
                Math.max(0, maxPriceAgeDays)
        );

        Set<Long> itemsWithFreshOffer = offers.stream()
                .filter(StoreItemOffer::available)
                .filter(offer -> offer.priceDate() != null)
                .filter(offer -> !offer.priceDate().isBefore(
                        oldestFreshDate
                ))
                .map(StoreItemOffer::itemId)
                .collect(java.util.stream.Collectors.toSet());

        return offers.stream()
                .filter(offer -> !offer.available()
                        || !itemsWithFreshOffer.contains(offer.itemId())
                        || (
                        offer.priceDate() != null
                                && !offer.priceDate().isBefore(
                                oldestFreshDate
                        )
                ))
                .toList();
    }

    private CandidatePlan createPlan(
            List<NearbyStore> stores,
            List<ShoppingListItemResponse> items,
            Map<Long, Map<Long, StoreItemOffer>> offersByStore
    ) {
        Map<Long, StoreItemOffer> assignments =
                new LinkedHashMap<>();

        BigDecimal basketCost = BigDecimal.ZERO;

        for (ShoppingListItemResponse item : items) {
            StoreItemOffer cheapest = null;

            for (NearbyStore store : stores) {
                StoreItemOffer candidate = offersByStore
                        .getOrDefault(store.storeId(), Map.of())
                        .get(item.id());

                if (candidate == null || !candidate.available()) {
                    continue;
                }

                // What was asked anywhere before a substitute, then the
                // usual kind and size before a cheaper odd one: a shop that
                // has only the 35 g sachet still offers it. Lidl's young
                // cheese is no "krem sir" while IDEA has one (provera uživo
                // 23.10.).
                if (cheapest == null
                        || (!candidate.wantedMissing() && cheapest.wantedMissing())
                        || (candidate.wantedMissing() == cheapest.wantedMissing()
                        && candidate.usualChoice() && !cheapest.usualChoice())
                        || (candidate.wantedMissing() == cheapest.wantedMissing()
                        && candidate.usualChoice() == cheapest.usualChoice()
                        && (candidate.lineTotal().compareTo(
                        cheapest.lineTotal()
                ) < 0
                        || (
                        candidate.lineTotal().compareTo(
                                cheapest.lineTotal()
                        ) == 0
                                && candidate.storeId()
                                < cheapest.storeId()
                )))) {
                    cheapest = candidate;
                }
            }

            if (cheapest != null) {
                assignments.put(item.id(), cheapest);
                basketCost = basketCost.add(cheapest.lineTotal());
            }
        }

        return new CandidatePlan(
                List.copyOf(stores),
                Map.copyOf(assignments),
                assignments.size(),
                money(basketCost)
        );
    }

    private EvaluatedPlan evaluate(
            CandidatePlan plan,
            RouteMatrix routeMatrix,
            TripPrices prices
    ) {
        RouteEvaluation route = evaluateRoute(
                plan.stores(),
                routeMatrix
        );

        TripCost cost = TripCost.of(
                plan.basketCost(),
                route.distanceKm(),
                route.durationSeconds(),
                plan.stores().size(),
                prices
        );

        return new EvaluatedPlan(
                plan,
                route.orderedStores(),
                route.stops(),
                route.distanceKm(),
                route.durationSeconds(),
                cost.travel(),
                cost.time(),
                cost.stops(),
                cost.total()
        );
    }

    private RouteEvaluation evaluateRoute(
            List<NearbyStore> stores,
            RouteMatrix routeMatrix
    ) {
        if (stores.size() == 1) {
            return routeForOrder(stores, routeMatrix);
        }

        RouteEvaluation firstOrder = routeForOrder(
                stores,
                routeMatrix
        );

        RouteEvaluation secondOrder = routeForOrder(
                List.of(stores.get(1), stores.get(0)),
                routeMatrix
        );

        if (secondOrder.durationSeconds()
                < firstOrder.durationSeconds()) {
            return secondOrder;
        }

        if (secondOrder.durationSeconds()
                == firstOrder.durationSeconds()
                && secondOrder.distanceKm()
                < firstOrder.distanceKm()) {
            return secondOrder;
        }

        return firstOrder;
    }

    private RouteEvaluation routeForOrder(
            List<NearbyStore> stores,
            RouteMatrix routeMatrix
    ) {
        String currentWaypointId = USER_WAYPOINT_ID;
        double totalDistanceKm = 0;
        long totalDurationSeconds = 0;
        List<RecommendationStoreResponse> stops = new ArrayList<>();

        for (int index = 0; index < stores.size(); index++) {
            NearbyStore store = stores.get(index);
            String storeWaypointId = waypointId(store);
            RouteMatrixEntry leg = routeMatrix.entry(
                    currentWaypointId,
                    storeWaypointId
            );

            double legDistanceKm =
                    leg.distanceMeters() / 1000.0;
            long legDurationSeconds = durationSeconds(
                    leg,
                    legDistanceKm
            );

            totalDistanceKm += legDistanceKm;
            totalDurationSeconds += legDurationSeconds;

            stops.add(
                    new RecommendationStoreResponse(
                            index + 1,
                            store.storeId(),
                            store.retailerCode(),
                            store.retailerName(),
                            store.storeFormatCode(),
                            store.storeFormatName(),
                            store.storeName(),
                            store.address(),
                            store.city(),
                            store.latitude(),
                            store.longitude(),
                            roundDistance(legDistanceKm),
                            legDurationSeconds
                    )
            );

            currentWaypointId = storeWaypointId;
        }

        RouteMatrixEntry returnLeg = routeMatrix.entry(
                currentWaypointId,
                USER_WAYPOINT_ID
        );

        double returnDistanceKm =
                returnLeg.distanceMeters() / 1000.0;

        totalDistanceKm += returnDistanceKm;
        totalDurationSeconds += durationSeconds(
                returnLeg,
                returnDistanceKm
        );

        return new RouteEvaluation(
                List.copyOf(stores),
                List.copyOf(stops),
                roundDistance(totalDistanceKm),
                totalDurationSeconds
        );
    }

    private long durationSeconds(
            RouteMatrixEntry entry,
            double distanceKm
    ) {
        if (entry.durationSeconds() != null) {
            return entry.durationSeconds();
        }

        return Math.round(
                distanceKm
                        / properties
                        .getStraightLineAverageSpeedKmh()
                        .doubleValue()
                        * 3600.0
        );
    }

    private EvaluatedPlan chooseByBasket(
            Collection<EvaluatedPlan> plans
    ) {
        EvaluatedPlan best = null;

        for (EvaluatedPlan candidate : plans) {
            if (candidate.plan().coveredItems() == 0) {
                continue;
            }

            if (best == null
                    || candidate.plan().coveredItems()
                    > best.plan().coveredItems()
                    // What was asked counts before a substitute, and the
                    // usual kind and size before the price: the lowest
                    // basket is not METRO's 35 g ketchup (V139), nor young
                    // cheese for "krem sir" (provera uživo 23.10.).
                    || (
                    candidate.plan().coveredItems()
                            == best.plan().coveredItems()
                            && wantedItems(candidate) > wantedItems(best)
            )
                    || (
                    candidate.plan().coveredItems()
                            == best.plan().coveredItems()
                            && wantedItems(candidate) == wantedItems(best)
                            && usualItems(candidate) > usualItems(best)
            )
                    || (
                    candidate.plan().coveredItems()
                            == best.plan().coveredItems()
                            && wantedItems(candidate) == wantedItems(best)
                            && usualItems(candidate) == usualItems(best)
                            && candidate.plan().basketCost().compareTo(
                            best.plan().basketCost()
                    ) < 0
            )
                    || (
                    candidate.plan().coveredItems()
                            == best.plan().coveredItems()
                            && wantedItems(candidate) == wantedItems(best)
                            && usualItems(candidate) == usualItems(best)
                            && candidate.plan().basketCost().compareTo(
                            best.plan().basketCost()
                    ) == 0
                            && candidate.totalCost().compareTo(
                            best.totalCost()
                    ) < 0
            )) {
                best = candidate;
            }
        }

        return best;
    }

    /**
     * Of the shops that cover the most items, those whose missing items are
     * the ones few shops nearby sell. One shop without onions and cat food
     * is a worse single stop than one without "parmezan salama" and tortilla
     * chips, though both miss two (proba na kopiji 1.11.2026): an item every
     * shop has is one the shopper expects to find there.
     */
    private static List<EvaluatedPlan> missingOnlyWhatFewShopsHave(
            List<EvaluatedPlan> singles,
            List<NearbyStore> stores,
            Map<Long, Map<Long, StoreItemOffer>> offersByStore
    ) {
        int mostCovered = singles.stream()
                .mapToInt(plan -> plan.plan().coveredItems())
                .max()
                .orElse(0);
        if (mostCovered == 0) {
            return singles;
        }
        Map<Long, Integer> shopsSelling = new java.util.HashMap<>();
        for (NearbyStore store : stores) {
            offersByStore.getOrDefault(store.storeId(), Map.of()).values().stream()
                    .filter(StoreItemOffer::available)
                    .map(StoreItemOffer::itemId)
                    .distinct()
                    .forEach(item -> shopsSelling.merge(item, 1, Integer::sum));
        }
        java.util.function.ToIntFunction<EvaluatedPlan> missedCommonness = plan ->
                shopsSelling.entrySet().stream()
                        .filter(item -> !plan.plan().assignments().containsKey(item.getKey()))
                        .mapToInt(Map.Entry::getValue)
                        .sum();
        List<EvaluatedPlan> best = singles.stream()
                .filter(plan -> plan.plan().coveredItems() == mostCovered)
                .toList();
        int least = best.stream().mapToInt(missedCommonness).min().orElse(0);
        return best.stream()
                .filter(plan -> missedCommonness.applyAsInt(plan) == least)
                .toList();
    }

    private static long wantedItems(EvaluatedPlan evaluated) {
        return evaluated.plan().assignments().values().stream()
                .filter(offer -> !offer.wantedMissing())
                .count();
    }

    private static long usualItems(EvaluatedPlan evaluated) {
        return evaluated.plan().assignments().values().stream()
                .filter(StoreItemOffer::usualChoice)
                .count();
    }

    /** Plans compared by price must cover the same: as many items, as asked, as usual. */
    private static boolean sameCoverage(EvaluatedPlan one, EvaluatedPlan other) {
        return one.plan().coveredItems() == other.plan().coveredItems()
                && wantedItems(one) == wantedItems(other)
                && usualItems(one) == usualItems(other);
    }

    private EvaluatedPlan chooseByTotalCost(
            Collection<EvaluatedPlan> plans
    ) {
        EvaluatedPlan best = null;

        for (EvaluatedPlan candidate : plans) {
            if (candidate.plan().coveredItems() == 0) {
                continue;
            }

            if (best == null
                    || candidate.plan().coveredItems()
                    > best.plan().coveredItems()
                    || (
                    candidate.plan().coveredItems()
                            == best.plan().coveredItems()
                            && wantedItems(candidate) > wantedItems(best)
            )
                    // The usual kind and size before the cost, as
                    // Najjeftinija korpa does: otherwise Najbolje ukupno
                    // takes an odd cheaper pack and its basket comes out
                    // below the "cheapest" one (test 1.11.).
                    || (
                    candidate.plan().coveredItems()
                            == best.plan().coveredItems()
                            && wantedItems(candidate) == wantedItems(best)
                            && usualItems(candidate) > usualItems(best)
            )
                    || (
                    candidate.plan().coveredItems()
                            == best.plan().coveredItems()
                            && wantedItems(candidate) == wantedItems(best)
                            && usualItems(candidate) == usualItems(best)
                            && candidate.totalCost().compareTo(
                            best.totalCost()
                    ) < 0
            )
                    || (
                    candidate.plan().coveredItems()
                            == best.plan().coveredItems()
                            && wantedItems(candidate) == wantedItems(best)
                            && usualItems(candidate) == usualItems(best)
                            && candidate.totalCost().compareTo(
                            best.totalCost()
                    ) == 0
                            && candidate.plan().stores().size()
                            < best.plan().stores().size()
            )) {
                best = candidate;
            }
        }

        return best;
    }

    private OptimizationScenarioResponse buildScenario(
            RecommendationScenarioType type,
            EvaluatedPlan evaluated,
            EvaluatedPlan bestSingle,
            List<ShoppingListItemResponse> shoppingItems,
            Set<Long> itemsWithAnyNearbyOffer,
            RouteMatrix routeMatrix,
            OnTheWay onTheWay,
            boolean walking,
            int candidateRadius,
            Map<String, BigDecimal> usualAmounts,
            Map<Long, Map<Long, DearOfKind>> dearOfKind
    ) {
        Map<Long, StoreItemOffer> assignments = evaluated == null
                ? Map.of()
                : evaluated.plan().assignments();

        List<RecommendationItemResponse> itemResponses =
                new ArrayList<>();

        int unmatchedItems = 0;
        int unavailableItems = 0;

        for (ShoppingListItemResponse item : shoppingItems) {
            StoreItemOffer offer = assignments.get(item.id());

            if (offer != null && offer.available()) {
                itemResponses.add(availableItem(item, offer, usualAmounts));
                continue;
            }

            RecommendationItemStatus status;
            String explanation;

            boolean flexible = item.matchingRule()
                    == ShoppingItemRule.FLEXIBLE_CATEGORY;
            // A kind of product the words name is stored as confirmed. One
            // nobody taught us is found when products start with its name;
            // the product check said "not found" when none do.
            boolean unknownKind = flexible
                    && item.matchingStatus()
                    == ShoppingItemMatchingStatus.UNMATCHED
                    && !itemsWithAnyNearbyOffer.contains(item.id());
            String unknownKindText = "Ne prepoznajemo „" + item.name()
                    + "“ kao vrstu proizvoda. Izmeni stavku i izaberi"
                    + " proizvod iz pretrage.";

            if (onTheWay != null && onTheWay.itemIds().contains(item.id())) {
                // Not missing: left out on purpose, and not counted as such.
                status = RecommendationItemStatus.NO_VALID_PRICE;
                explanation = walking
                        ? "Kupi usput. Zbog ove stavke ne vredi ići u još jednu"
                                + " prodavnicu: to je oko " + minutes(onTheWay.extraSeconds())
                                + " hoda više."
                        : "Kupi usput. Zbog ove stavke ne vredi ići u još jednu"
                                + " prodavnicu: to bi bilo +" + wholeAmount(onTheWay.extraCost())
                                + " " + onTheWay.currency() + " i oko " + minutes(onTheWay.extraSeconds()) + " više.";
            } else if (item.matchingStatus()
                    == ShoppingItemMatchingStatus.NEEDS_CONFIRMATION
                    || item.matchingStatus()
                    == ShoppingItemMatchingStatus.PENDING) {
                status = RecommendationItemStatus.NEEDS_CONFIRMATION;
                explanation = flexible
                        ? unknownKindText
                        : "Izaberi proizvod na ekranu Provera proizvoda.";
                unmatchedItems++;
            } else if (item.matchingRule()
                    == ShoppingItemRule.EXACT_PRODUCT
                    && item.matchingStatus()
                    == ShoppingItemMatchingStatus.UNMATCHED) {
                status = RecommendationItemStatus.UNMATCHED;
                explanation = "Ne nalazimo ovaj proizvod u cenovnicima, "
                        + "pa nije u računu.";
                unmatchedItems++;
            } else if (unknownKind) {
                // The same "not found" the list and the product check show.
                status = RecommendationItemStatus.UNMATCHED;
                explanation = unknownKindText;
                unmatchedItems++;
            } else {
                status = RecommendationItemStatus.NO_VALID_PRICE;
                DearOfKind dear = evaluated == null
                        ? null
                        : cheapestDearOfKind(evaluated.plan().stores(), item.id(), dearOfKind);
                if (dear != null) {
                    explanation = dearOfKindText(item, dear);
                } else if (itemsWithAnyNearbyOffer.contains(item.id())) {
                    explanation = "U prodavnicama ovog plana nema cene, "
                            + "a ima je u drugom planu.";
                } else if (walking) {
                    // Not sent farther on foot: the circle says why.
                    explanation = "Nijedna prodavnica u krugu hoda ("
                            + decimalKm(candidateRadius) + " km) nema cenu za ovo."
                            + (item.matchingRule() == ShoppingItemRule.FLEXIBLE_CATEGORY
                                    ? ""
                                    : " Izmeni stavku u opšti naziv (npr. „jaja“) da"
                                            + " plan nađe sličan proizvod u blizini.");
                } else if (item.flexibleConstraints() != null
                        && item.flexibleConstraints().targetQuantity() != null) {
                    explanation = "Nijedna obližnja prodavnica nema pakovanja"
                            + " od kojih se sastavlja tražena količina, ni do"
                            + " duplo više. To ne znači da proizvoda nema na polici.";
                } else {
                    explanation = "Nijedna obližnja prodavnica nema cenu za"
                            + " ovo. To ne znači da proizvoda nema na polici.";
                }
                unavailableItems++;
            }

            itemResponses.add(
                    unavailableItem(item, status, explanation)
            );
        }

        int coveredItems = (int) itemResponses.stream()
                .filter(item -> item.resultStatus()
                        == RecommendationItemStatus.AVAILABLE)
                .count();

        boolean available = evaluated != null && coveredItems > 0;
        boolean complete = available
                && coveredItems == shoppingItems.size();

        Set<String> sources = new LinkedHashSet<>();

        for (RecommendationItemResponse item : itemResponses) {
            if (item.resultStatus()
                    == RecommendationItemStatus.AVAILABLE) {
                sources.add(item.retailerCode());
            }
        }

        LocalDate dataAsOf = itemResponses.stream()
                .map(RecommendationItemResponse::priceDate)
                .filter(value -> value != null)
                .min(Comparator.naturalOrder())
                .orElse(null);

        BigDecimal savings = null;

        // A saving only against one shop that covers the same, and only
        // where there is one: both plans are built from offers that kept
        // the rules (PlanRules), so no absurd pack makes one shop look dear.
        boolean comparableWithSingleStore = type
                != RecommendationScenarioType.SINGLE_STORE
                && available
                && bestSingle != null
                && sameCoverage(evaluated, bestSingle);

        if (comparableWithSingleStore) {
            BigDecimal difference = money(
                    shownTotal(bestSingle, walking).subtract(
                            shownTotal(evaluated, walking)
                    )
            );
            savings = difference.signum() > 0 ? difference : null;
        }

        return new OptimizationScenarioResponse(
                type,
                available,
                complete,
                scenarioExplanation(
                        type,
                        available,
                        complete,
                        unmatchedItems,
                        unavailableItems,
                        onTheWay,
                        walking
                ),
                coveredItems,
                unmatchedItems,
                unavailableItems,
                evaluated == null
                        ? 0
                        : evaluated.plan().stores().size(),
                evaluated == null
                        ? BigDecimal.ZERO.setScale(2)
                        : evaluated.plan().basketCost(),
                evaluated == null
                        ? 0
                        : evaluated.distanceKm(),
                evaluated == null
                        ? 0
                        : evaluated.durationSeconds(),
                evaluated == null
                        ? BigDecimal.ZERO.setScale(2)
                        : evaluated.travelCost(),
                // On foot the plan costs only the basket: minutes and shops
                // are shown as such, not as money (utisak 31.10.). They still
                // weigh in choosing it, so it never walks far for a few dinars.
                evaluated == null || walking
                        ? BigDecimal.ZERO.setScale(2)
                        : evaluated.timeCost(),
                evaluated == null || walking
                        ? BigDecimal.ZERO.setScale(2)
                        : evaluated.stopCost(),
                evaluated == null ? null : shownTotal(evaluated, walking),
                savings,
                routeMatrix.providerCode(),
                routeMatrix.distanceMethod(),
                routeMatrix.approximate(),
                List.copyOf(sources),
                dataAsOf,
                evaluated == null
                        ? List.of()
                        : evaluated.stops(),
                itemResponses,
                DISCLAIMER,
                onTheWay
        );
    }

    /**
     * The items only {@code withAll} covers, when together they are worth
     * less than a stop costs the shopper: one shop is the better plan, and
     * they are bought on the way. Null when they are worth the stop, or when
     * the smaller plan leaves out anything else.
     */
    private OnTheWay smallItemsOnTheWay(
            EvaluatedPlan withAll,
            EvaluatedPlan withoutSmallOnes,
            Market market,
            boolean walking
    ) {
        if (withoutSmallOnes == null
                || market.costPerStop().signum() <= 0
                || !withAll.plan().assignments().keySet()
                .containsAll(withoutSmallOnes.plan().assignments().keySet())) {
            return null;
        }

        List<StoreItemOffer> extra = withAll.plan().assignments().values().stream()
                .filter(offer -> !withoutSmallOnes.plan().assignments().containsKey(offer.itemId()))
                .sorted(Comparator.comparing(StoreItemOffer::itemId))
                .toList();
        BigDecimal extraValue = extra.stream()
                .map(StoreItemOffer::lineTotal)
                .reduce(BigDecimal.ZERO, BigDecimal::add);
        BigDecimal extraCost = withAll.totalCost().subtract(withoutSmallOnes.totalCost());

        if (extra.isEmpty()
                || extraValue.compareTo(market.costPerStop()) >= 0
                || extraCost.compareTo(extraValue) <= 0) {
            return null;
        }

        return new OnTheWay(
                extra.stream().map(StoreItemOffer::itemId).toList(),
                extra.stream().map(StoreItemOffer::requestedName).toList(),
                money(extraValue),
                // On foot the other shop costs minutes, not money.
                walking ? BigDecimal.ZERO.setScale(2) : money(extraCost),
                Math.max(0, withAll.durationSeconds() - withoutSmallOnes.durationSeconds()),
                market.currencyCode()
        );
    }

    /** What the plan is shown to cost: on foot, the basket alone. */
    private static BigDecimal shownTotal(EvaluatedPlan evaluated, boolean walking) {
        return walking ? evaluated.plan().basketCost() : evaluated.totalCost();
    }

    /**
     * An offer left out for a plain line because the kind usually costs far
     * less: shown with the item, so the shopper reads why the shop has none.
     */
    record DearOfKind(StoreItemOffer offer, PlanRules.PricePerThousand price, PlanRules.KindLimit limit) {
    }

    private Map<Long, PlanRules.KindLimit> kindLimits(Long listId, Market market) {
        Map<Long, BaseKindPrices.PlainKind> plain = baseKindPrices.plainLines(listId);
        Map<Long, PlanRules.KindLimit> limits = new java.util.HashMap<>();
        plain.forEach((itemId, kind) -> {
            Map<String, BigDecimal> usual = new java.util.HashMap<>();
            for (String unit : List.of("g", "ml")) {
                baseKindPrices.usualPerThousand(market, kind.baseKindId(), unit)
                        .ifPresent(price -> usual.put(unit, price));
            }
            if (!usual.isEmpty()) {
                limits.put(itemId, new PlanRules.KindLimit(kind.name(), Map.copyOf(usual), market.currencyCode()));
            }
        });
        return limits;
    }

    /** The offers within their base kind; the rest are noted per shop and item. */
    private List<StoreItemOffer> withinBaseKinds(
            List<StoreItemOffer> offers,
            Map<Long, PlanRules.KindLimit> kindLimits,
            Map<Long, Map<Long, DearOfKind>> dearOfKind
    ) {
        if (kindLimits.isEmpty()) {
            return offers;
        }
        List<Long> unknownAmounts = offers.stream()
                .filter(offer -> offer.available() && kindLimits.containsKey(offer.itemId()))
                .filter(offer -> PlanRules.perThousand(offer, null) == null)
                .map(StoreItemOffer::retailerProductId)
                .filter(java.util.Objects::nonNull)
                .distinct()
                .toList();
        Map<Long, BaseKindPrices.PackAmount> packs = baseKindPrices.packAmounts(unknownAmounts);
        List<StoreItemOffer> kept = new ArrayList<>(offers.size());
        for (StoreItemOffer offer : offers) {
            PlanRules.KindLimit limit = kindLimits.get(offer.itemId());
            BaseKindPrices.PackAmount pack = offer.retailerProductId() == null
                    ? null
                    : packs.get(offer.retailerProductId());
            if (PlanRules.belowBaseKind(offer, limit, pack)) {
                continue;
            }
            if (PlanRules.withinBaseKind(offer, limit, pack)) {
                kept.add(offer);
            } else {
                dearOfKind.computeIfAbsent(offer.storeId(), id -> new java.util.HashMap<>())
                        .put(offer.itemId(), new DearOfKind(offer, PlanRules.perThousand(offer, pack), limit));
            }
        }
        return kept;
    }

    private static DearOfKind cheapestDearOfKind(
            List<NearbyStore> stores,
            Long itemId,
            Map<Long, Map<Long, DearOfKind>> dearOfKind
    ) {
        DearOfKind cheapest = null;
        for (NearbyStore store : stores) {
            DearOfKind dear = dearOfKind.getOrDefault(store.storeId(), Map.of()).get(itemId);
            if (dear != null && (cheapest == null
                    || dear.price().price().compareTo(cheapest.price().price()) < 0)) {
                cheapest = dear;
            }
        }
        return cheapest;
    }

    /** "Ovde nema obične vrste za „riba“: „Brancin svež“ je 2504 RSD/kg, a sveža riba obično oko 1000 RSD/kg." */
    static String dearOfKindText(ShoppingListItemResponse item, DearOfKind dear) {
        String unit = "ml".equals(dear.price().baseUnit()) ? "l" : "kg";
        BigDecimal usual = dear.limit().usualFor(dear.price().baseUnit());
        String kind = dear.limit().kindName() == null
                ? "ova vrsta"
                : dear.limit().kindName().toLowerCase(java.util.Locale.ROOT);
        return "Ovde nema obične vrste za „" + item.name() + "“: „" + dear.offer().productName()
                + "“ je " + wholeAmount(dear.price().price()) + " " + dear.limit().currency() + "/" + unit
                + ", a " + kind + " obično košta oko " + wholeAmount(usual) + " "
                + dear.limit().currency() + "/" + unit + ".";
    }

    private static String decimalKm(int meters) {
        BigDecimal km = BigDecimal.valueOf(meters).divide(BigDecimal.valueOf(1000), 1, RoundingMode.HALF_UP);
        return km.stripTrailingZeros().scale() <= 0
                ? km.setScale(0, RoundingMode.HALF_UP).toPlainString()
                : km.toPlainString().replace('.', ',');
    }

    private static String wholeAmount(BigDecimal amount) {
        return amount.setScale(0, RoundingMode.HALF_UP).toPlainString();
    }

    private static String minutes(long seconds) {
        return Math.max(1, Math.round(seconds / 60.0)) + " min";
    }

    private RecommendationItemResponse availableItem(
            ShoppingListItemResponse item,
            StoreItemOffer offer,
            Map<String, BigDecimal> usualAmounts
    ) {
        String biggerPack = biggerPackNote(offer, usualAmounts);
        return new RecommendationItemResponse(
                item.id(),
                item.name(),
                item.quantity(),
                item.matchingRule(),
                item.matchingStatus(),
                RecommendationItemStatus.AVAILABLE,
                offer.storeId(),
                offer.retailerCode(),
                offer.retailerName(),
                offer.canonicalProductId(),
                offer.retailerProductId(),
                offer.productName(),
                offer.productBrand(),
                offer.productBarcode(),
                offer.priceDate(),
                offer.effectivePrice(),
                offer.lineTotal(),
                offer.priceScope(),
                biggerPack != null ? biggerPack : priceSourceText(offer.priceScope()),
                offer.purchaseQuantity(),
                offer.wantedMissing()
                        ? "Zamena: ovde nema „" + item.name()
                                + "“, ovo je najsličnije."
                        : PlanRules.overTheAmount(offer)
                        ? "Najbliže pakovanje: manjeg ovde nema, pa dobijaš više"
                                + " nego što piše na spisku."
                        : biggerPack != null ? biggerPack
                        : piecesWeighedNote(item, offer)
        );
    }

    /**
     * "3 kom ≈ 0,3 kg": pieces of fruit or vegetables bought where the shop
     * weighs them, so the line says how many kilograms its price is for
     * (V156). Null where the shop sells them by the piece.
     */
    static String piecesWeighedNote(ShoppingListItemResponse item, StoreItemOffer offer) {
        FlexibleItemConstraints constraints = item.flexibleConstraints();
        PurchaseQuantity bought = offer.purchaseQuantity();
        if (constraints == null
                || !"piece".equals(constraints.requiredBaseUnit())
                || constraints.targetQuantity() == null
                || bought == null
                || !"g".equals(bought.baseUnit())
                || bought.targetAmount() == null
                || bought.targetAmount().signum() <= 0) {
            return null;
        }
        BigDecimal pieces = constraints.targetQuantity()
                .multiply(item.quantity() == null ? BigDecimal.ONE : item.quantity());
        BigDecimal kilograms = bought.targetAmount()
                .divide(BigDecimal.valueOf(1000), 2, RoundingMode.HALF_UP)
                .stripTrailingZeros();
        if (kilograms.signum() == 0) {
            kilograms = new BigDecimal("0.01");
        }
        String weight = (kilograms.scale() <= 0 ? kilograms.setScale(0) : kilograms)
                .toPlainString().replace('.', ',');
        return amountText(pieces, "piece") + " ≈ " + weight + " kg.";
    }

    /**
     * "Veće pakovanje: 1,02 kg, a obično oko 85 g, pa je i cena veća." Said
     * where the line names no amount and the pack is at least twice what the
     * item usually comes in, so a dearer line is not taken for a dearer shop.
     */
    static String biggerPackNote(StoreItemOffer offer, Map<String, BigDecimal> usualAmounts) {
        BigDecimal usual = PlanRules.usualAmountOfBiggerPack(offer, usualAmounts);
        if (usual == null) {
            return null;
        }
        String unit = offer.purchaseQuantity().baseUnit();
        return "Veće pakovanje: " + amountText(offer.purchaseQuantity().suppliedAmount(), unit)
                + ", a obično oko " + amountText(usual, unit) + ", pa je i cena veća.";
    }

    /** Where the price comes from, in words (it was "scope prioritet"). */
    static String priceSourceText(String priceScope) {
        if (priceScope == null) {
            return "Cena iz cenovnika.";
        }
        return switch (priceScope) {
            case "STORE" -> "Cena iz ove prodavnice.";
            case "STORE_FORMAT" -> "Cena za ovu vrstu prodavnica lanca.";
            case "RETAILER" -> "Cena lanca, ista u njegovim prodavnicama.";
            default -> "Cena iz cenovnika.";
        };
    }

    /** 85 g, 1,02 kg, 250 ml, 1,5 l, 12 kom. */
    static String amountText(BigDecimal amount, String unit) {
        String shownUnit = unit;
        BigDecimal shown = amount;
        if (("g".equals(unit) || "ml".equals(unit)) && amount.compareTo(BigDecimal.valueOf(1000)) >= 0) {
            shown = amount.divide(BigDecimal.valueOf(1000), 2, RoundingMode.HALF_UP);
            shownUnit = "g".equals(unit) ? "kg" : "l";
        } else if ("piece".equals(unit)) {
            shownUnit = "kom";
        }
        shown = shown.setScale(Math.min(2, Math.max(0, shown.stripTrailingZeros().scale())), RoundingMode.HALF_UP)
                .stripTrailingZeros();
        String text = shown.scale() <= 0 ? shown.setScale(0).toPlainString() : shown.toPlainString();
        return text.replace('.', ',') + " " + shownUnit;
    }

    private RecommendationItemResponse unavailableItem(
            ShoppingListItemResponse item,
            RecommendationItemStatus status,
            String explanation
    ) {
        return new RecommendationItemResponse(
                item.id(),
                item.name(),
                item.quantity(),
                item.matchingRule(),
                item.matchingStatus(),
                status,
                null,
                null,
                null,
                item.matchedCanonicalProductId(),
                null,
                null,
                null,
                item.barcode(),
                null,
                null,
                null,
                null,
                explanation
        );
    }

    private String scenarioExplanation(
            RecommendationScenarioType type,
            boolean available,
            boolean complete,
            int unmatchedItems,
            int unavailableItems,
            OnTheWay onTheWay,
            boolean walking
    ) {
        if (!available) {
            return "Plan nije moguć: nijedna stavka nema cenu u obližnjim"
                    + " prodavnicama.";
        }

        String base = switch (type) {
            case SINGLE_STORE -> walking
                    ? "Najbolja jedna prodavnica u krugu hoda kad se uračunaju korpa i vreme hoda."
                    : "Najbolja jedna prodavnica kad se uračunaju korpa, put i vreme.";
            case RECOMMENDED_BALANCE -> walking
                    ? "Najbolji balans korpe, vremena hoda i broja prodavnica. Sat hoda"
                            + " računamo po tvojoj ceni vremena, a kilometar peške ne košta;"
                            + " prikazujemo samo korpu i minute hoda."
                    : "Najbolji balans cene korpe, puta, vremena i broja stajanja.";
            case LOWEST_PRICE ->
                    "Najniža cena korpe među svim jednom i dvema prodavnicama; put nije kriterijum rangiranja.";
        };

        if (onTheWay != null) {
            base = base + " " + String.join(", ", onTheWay.itemNames())
                    + (walking
                    ? " kupi usput: druga prodavnica bi bila oko "
                            + minutes(onTheWay.extraSeconds()) + " hoda više."
                    : " kupi usput: druga prodavnica bi bila +"
                            + wholeAmount(onTheWay.extraCost()) + " " + onTheWay.currency()
                            + " i oko " + minutes(onTheWay.extraSeconds()) + " više.");
        }

        if (complete || unmatchedItems + unavailableItems == 0) {
            return base;
        }

        return base + " " + missingItems(unmatchedItems, unavailableItems);
    }

    static String missingItems(int unmatchedItems, int unavailableItems) {
        List<String> parts = new ArrayList<>();

        if (unmatchedItems > 0) {
            parts.add(counted(unmatchedItems, "stavka nije prepoznata",
                    "stavke nisu prepoznate", "stavki nije prepoznato"));
        }

        if (unavailableItems > 0) {
            parts.add(counted(unavailableItems, "stavka nema cenu",
                    "stavke nemaju cenu", "stavki nema cenu"));
        }

        return "Nije sve u računu: " + String.join(", a ", parts) + ".";
    }

    /** Serbian counts: 1 stavka, 2 stavke, 5 stavki, 21 stavka. */
    static String counted(int count, String one, String few, String many) {
        int lastDigit = count % 10;
        int lastTwoDigits = count % 100;
        String word = lastDigit == 1 && lastTwoDigits != 11
                ? one
                : lastDigit >= 2 && lastDigit <= 4
                && (lastTwoDigits < 12 || lastTwoDigits > 14)
                ? few
                : many;
        return count + " " + word;
    }

    private RouteMatrix createRouteMatrix(
            double latitude,
            double longitude,
            List<NearbyStore> stores
    ) {
        List<RouteWaypoint> waypoints = new ArrayList<>();

        waypoints.add(
                new RouteWaypoint(
                        USER_WAYPOINT_ID,
                        latitude,
                        longitude
                )
        );

        for (NearbyStore store : stores) {
            waypoints.add(
                    new RouteWaypoint(
                            waypointId(store),
                            store.latitude(),
                            store.longitude()
                    )
            );
        }

        return routeMatrixProvider.calculate(waypoints);
    }

    private String waypointId(NearbyStore store) {
        return "STORE:" + store.storeId();
    }

    private OptimizationAssumptions assumptions(Market market, boolean walking, int candidateRadius) {
        return new OptimizationAssumptions(
                candidateRadius,
                properties.getMaxCandidateStores(),
                properties.getMaxPriceAgeDays(),
                money(tripPrices(market, walking).perKm()),
                money(tripPrices(market, walking).perHour()),
                money(tripPrices(market, walking).perStop()),
                money(walking
                        ? properties.getWalkingSpeedKmh()
                        : properties.getStraightLineAverageSpeedKmh()),
                market.currencyCode(),
                walking ? TravelMode.WALKING : TravelMode.DRIVING
        );
    }

    /** Peške kilometar ne košta; sat (po ceni naloga) i stajanja i dalje koštaju. */
    private static TripPrices tripPrices(Market market, boolean walking) {
        return TripPrices.of(market).forMode(walking ? TravelMode.WALKING : TravelMode.DRIVING);
    }

    /** Isto rastojanje, ali vreme brzinom hoda, ne kolima. */
    private RouteMatrix onFoot(RouteMatrix matrix) {
        double metersPerSecond = properties.getWalkingSpeedKmh().doubleValue() / 3.6;
        return new RouteMatrix(
                matrix.providerCode(),
                matrix.distanceMethod(),
                matrix.approximate(),
                matrix.entries().stream()
                        .map(entry -> new RouteMatrixEntry(
                                entry.originId(),
                                entry.destinationId(),
                                entry.distanceMeters(),
                                Math.round(entry.distanceMeters() / metersPerSecond)
                        ))
                        .toList()
        );
    }

    private void validate(
            double latitude,
            double longitude
    ) {
        if (!Double.isFinite(latitude)
                || latitude < -90
                || latitude > 90) {
            throw badRequest(
                    "Latitude mora biti između -90 i 90"
            );
        }

        if (!Double.isFinite(longitude)
                || longitude < -180
                || longitude > 180) {
            throw badRequest(
                    "Longitude mora biti između -180 i 180"
            );
        }

        if (properties.getCandidateRadiusMeters() <= 0
                || properties.getMaxCandidateStores() <= 0
                || properties.getMaxCandidateStores() > 20
                || properties.getStraightLineAverageSpeedKmh() == null
                || properties.getStraightLineAverageSpeedKmh()
                .compareTo(BigDecimal.ZERO) <= 0
                || properties.getWalkingCandidateRadiusMeters() <= 0
                || properties.getWalkingSpeedKmh() == null
                || properties.getWalkingSpeedKmh().compareTo(BigDecimal.ZERO) <= 0) {
            throw new IllegalStateException(
                    "Shopping optimization konfiguracija nije ispravna"
            );
        }
    }

    private ResponseStatusException badRequest(String message) {
        return new ResponseStatusException(
                HttpStatus.BAD_REQUEST,
                message
        );
    }

    private BigDecimal money(BigDecimal value) {
        return value.setScale(2, RoundingMode.HALF_UP);
    }

    private double roundDistance(double value) {
        return Math.round(value * 100.0) / 100.0;
    }

    private record CandidatePlan(
            List<NearbyStore> stores,
            Map<Long, StoreItemOffer> assignments,
            int coveredItems,
            BigDecimal basketCost
    ) {
    }

    private record EvaluatedPlan(
            CandidatePlan plan,
            List<NearbyStore> orderedStores,
            List<RecommendationStoreResponse> stops,
            double distanceKm,
            long durationSeconds,
            BigDecimal travelCost,
            BigDecimal timeCost,
            BigDecimal stopCost,
            BigDecimal totalCost
    ) implements CostedPlan {

        @Override
        public int coveredItems() {
            return plan.coveredItems();
        }

        @Override
        public long wantedItems() {
            return ShoppingRecommendationService.wantedItems(this);
        }

        @Override
        public long usualItems() {
            return ShoppingRecommendationService.usualItems(this);
        }

        @Override
        public BigDecimal basketCost() {
            return plan.basketCost();
        }

        @Override
        public java.util.Set<Long> storeIds() {
            return plan.stores().stream()
                    .map(NearbyStore::storeId)
                    .collect(java.util.stream.Collectors.toUnmodifiableSet());
        }
    }

    private record RouteEvaluation(
            List<NearbyStore> orderedStores,
            List<RecommendationStoreResponse> stops,
            double distanceKm,
            long durationSeconds
    ) {
    }
}
