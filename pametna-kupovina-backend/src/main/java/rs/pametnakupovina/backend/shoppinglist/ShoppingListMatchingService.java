package rs.pametnakupovina.backend.shoppinglist;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;
import rs.pametnakupovina.backend.matching.FuzzyProductCandidate;
import rs.pametnakupovina.backend.matching.ProductMatchDecision;
import rs.pametnakupovina.backend.matching.ProductMatchDecisionService;
import rs.pametnakupovina.backend.matching.ProductMatchFeedbackAction;
import rs.pametnakupovina.backend.matching.ProductMatchFeedbackRequest;
import rs.pametnakupovina.backend.matching.ProductMatchFeedbackService;
import rs.pametnakupovina.backend.matching.ProductMatchStatus;
import rs.pametnakupovina.backend.matching.ProductNameNormalizer;
import rs.pametnakupovina.backend.security.DeviceCaller;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;

@Service
public class ShoppingListMatchingService {

    /** Helpers that check pasted lines side by side ({@link #checkPasted}). */
    private static final java.util.concurrent.ExecutorService PASTE_CHECKS =
            new java.util.concurrent.ThreadPoolExecutor(
                    3, 3, 60, java.util.concurrent.TimeUnit.SECONDS,
                    new java.util.concurrent.SynchronousQueue<>(),
                    task -> {
                        Thread thread = new Thread(task, "paste-check");
                        thread.setDaemon(true);
                        return thread;
                    },
                    new java.util.concurrent.ThreadPoolExecutor.CallerRunsPolicy());

    private static final Logger log =
            LoggerFactory.getLogger(ShoppingListMatchingService.class);

    private static final int CANDIDATE_LIMIT = 5;

    /** What a pasted line was found by before anyone pressed "Izračunaj". */
    static final String PASTE_CHECK_VERSION = "paste-name-check-v1";

    private final ShoppingListService shoppingListService;
    private final ShoppingListRepository shoppingListRepository;
    private final ProductMatchDecisionService decisionService;
    private final ProductMatchFeedbackService feedbackService;
    private final ProductNameNormalizer productNameNormalizer;
    private final ShoppingLineInterpreter lineInterpreter;

    public ShoppingListMatchingService(
            ShoppingListService shoppingListService,
            ShoppingListRepository shoppingListRepository,
            ProductMatchDecisionService decisionService,
            ProductMatchFeedbackService feedbackService,
            ProductNameNormalizer productNameNormalizer,
            ShoppingLineInterpreter lineInterpreter
    ) {
        this.shoppingListService = shoppingListService;
        this.shoppingListRepository = shoppingListRepository;
        this.decisionService = decisionService;
        this.feedbackService = feedbackService;
        this.productNameNormalizer = productNameNormalizer;
        this.lineInterpreter = lineInterpreter;
    }

    @Transactional
    public ShoppingListMatchingResponse match(
            Long listId,
            DeviceCaller caller
    ) {
        return match(listId, caller, false);
    }

    // Only a client that can confirm a product sold without a barcode asks
    // for such candidates; older apps expect every candidate to carry one.
    @Transactional
    public ShoppingListMatchingResponse match(
            Long listId,
            DeviceCaller caller,
            boolean includeProductsWithoutBarcode
    ) {
        ShoppingListResponse shoppingList =
                shoppingListService.requireOwnedList(
                        listId,
                        caller.accountId()
                );

        List<ShoppingItemMatchResult> results = new ArrayList<>();

        for (ShoppingListItemResponse stored : shoppingList.items()) {
            ShoppingListItemResponse item = readAgain(listId, stored);
            results.add(matchItem(
                    listId,
                    item,
                    caller,
                    includeProductsWithoutBarcode
            ));
        }

        List<Long> blockingItemIds = results.stream()
                .filter(ShoppingItemMatchResult::blocksOptimization)
                .map(ShoppingItemMatchResult::itemId)
                .toList();

        int automaticallyMatched = countItemsWithStatus(
                results,
                ShoppingItemMatchingStatus.AUTO_MATCHED
        );

        int confirmed = countItemsWithStatus(
                results,
                ShoppingItemMatchingStatus.CONFIRMED
        );

        int needsConfirmation = countItemsWithStatus(
                results,
                ShoppingItemMatchingStatus.NEEDS_CONFIRMATION
        );

        int unmatched = countItemsWithStatus(
                results,
                ShoppingItemMatchingStatus.UNMATCHED
        );

        int flexible = (int) results.stream()
                .filter(result -> result.matchingRule()
                        == ShoppingItemRule.FLEXIBLE_CATEGORY)
                .count();

        shoppingListRepository.touch(listId);

        return new ShoppingListMatchingResponse(
                listId,
                results.size(),
                automaticallyMatched,
                confirmed,
                needsConfirmation,
                unmatched,
                flexible,
                blockingItemIds.isEmpty(),
                blockingItemIds,
                results
        );
    }

    /**
     * One item read and matched again, as {@link #match} does for each item.
     * A decision in step 1 changes only that item, so the client replaces it
     * in what it shows instead of matching the whole list again.
     */
    @Transactional
    public ShoppingItemMatchResult matchOne(
            Long listId,
            Long itemId,
            DeviceCaller caller,
            boolean includeProductsWithoutBarcode
    ) {
        shoppingListService.requireOwnedList(listId, caller.accountId());

        ShoppingListItemResponse stored = shoppingListRepository
                .findItemById(listId, itemId)
                .orElseThrow(() -> itemNotFound(itemId));

        ShoppingItemMatchResult result = matchItem(
                listId,
                readAgain(listId, stored),
                caller,
                includeProductsWithoutBarcode
        );

        shoppingListRepository.touch(listId);
        return result;
    }

    /**
     * Pasted lines whose words name no kind are checked here, as "Izračunaj"
     * would check them, before the answer goes back. The list then marks as
     * not recognized only what the check finds nothing for: 32 of 100 pasted
     * words (med, senf, keks) were marked until the check found them (B3,
     * 12.11.2026). The lines are already saved, so a check that fails leaves
     * them as they were and the paste still succeeds.
     */
    public PasteShoppingListItemsResponse checkPasted(
            Long listId,
            DeviceCaller caller,
            PasteShoppingListItemsResponse pasted
    ) {
        if (pasted.items().stream().allMatch(item -> item.matchingStatus()
                == ShoppingItemMatchingStatus.CONFIRMED)) {
            return pasted;
        }

        // Each line asks the database on its own, and a line new to the
        // catalogue's memo costs a search: 98 pasted lines took 21,5 s one
        // after another (temeljni test 11.12.2026). A few helpers check
        // lines side by side; when they are all busy the request's own thread
        // checks the line, so a paste is never slower than before and the
        // helpers never take more than their share of connections.
        List<java.util.concurrent.Future<ShoppingListItemResponse>> checks = new ArrayList<>();
        for (ShoppingListItemResponse item : pasted.items()) {
            if (item.matchingStatus() == ShoppingItemMatchingStatus.CONFIRMED) {
                checks.add(java.util.concurrent.CompletableFuture.completedFuture(item));
                continue;
            }
            checks.add(PASTE_CHECKS.submit(() -> checkPastedLine(listId, caller, item)));
        }
        List<ShoppingListItemResponse> checked = new ArrayList<>();
        for (int index = 0; index < checks.size(); index++) {
            try {
                checked.add(checks.get(index).get());
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                checked.add(pasted.items().get(index));
            } catch (java.util.concurrent.ExecutionException failure) {
                checked.add(pasted.items().get(index));
            }
        }

        return new PasteShoppingListItemsResponse(
                pasted.createdCount(),
                pasted.ignoredBlankLineCount(),
                List.copyOf(checked),
                pasted.rejectedLines()
        );
    }

    private ShoppingListItemResponse checkPastedLine(
            Long listId,
            DeviceCaller caller,
            ShoppingListItemResponse item
    ) {
        try {
            return item.matchingRule() == ShoppingItemRule.FLEXIBLE_CATEGORY
                    ? checkByName(listId, item)
                    : check(listId, item, caller, true).updated();
        } catch (RuntimeException failure) {
            log.warn("Pasted item {} of list {} was not checked",
                    item.id(), listId, failure);
            return item;
        }
    }

    /**
     * A kind nobody taught us is found exactly when products are named by
     * its words, so pasting asks only that: the product search the full check
     * also runs decides nothing for such a line, and with 38 of 100 pasted
     * lines it made pasting 2 s slower (B3 uživo, 12.11.2026). "Izračunaj"
     * still checks the line in full.
     */
    private ShoppingListItemResponse checkByName(
            Long listId,
            ShoppingListItemResponse item
    ) {
        return updateResult(
                listId,
                item.id(),
                foundByName(listId, item)
                        ? ShoppingItemMatchingStatus.AUTO_MATCHED
                        : ShoppingItemMatchingStatus.UNMATCHED,
                null,
                null,
                null,
                PASTE_CHECK_VERSION
        );
    }

    private boolean foundByName(Long listId, ShoppingListItemResponse item) {
        return shoppingListRepository.hasProductsNamed(
                listId,
                item.id(),
                item.flexibleConstraints() == null
                        || item.flexibleConstraints().category() == null
                        ? productNameNormalizer.normalize(item.name())
                        : productNameNormalizer.normalize(
                                item.flexibleConstraints().category())
        );
    }

    static int countItemsWithStatus(
            List<ShoppingItemMatchResult> results,
            ShoppingItemMatchingStatus status
    ) {
        return (int) results.stream()
                .filter(result -> result.matchingStatus() == status)
                .count();
    }

    @Transactional
    public ShoppingListItemResponse resolve(
            Long listId,
            Long itemId,
            DeviceCaller caller,
            ResolveShoppingItemMatchRequest request
    ) {
        shoppingListService.requireOwnedList(listId, caller.accountId());

        if (request == null || request.action() == null) {
            throw badRequest("Match action je obavezan");
        }

        ShoppingListItemResponse item = shoppingListRepository
                .findItemById(listId, itemId)
                .orElseThrow(() -> itemNotFound(itemId));

        if (item.matchingDecisionId() == null) {
            throw badRequest(
                    "Stavka nema odluku o uparivanju koju je moguće potvrditi"
            );
        }

        if (request.action() == ShoppingItemMatchAction.CONFIRM) {
            if (request.canonicalProductId() == null
                    && request.productFamilyId() == null) {
                throw badRequest(
                        "canonicalProductId je obavezan za potvrdu"
                );
            }

            if (request.canonicalProductId() != null
                    && request.productFamilyId() != null) {
                throw badRequest(
                        "Potvrda bira kanonski proizvod ili porodicu, ne oba"
                );
            }

            if (request.productFamilyId() != null
                    && item.matchingRule() != ShoppingItemRule.EXACT_PRODUCT) {
                throw badRequest(
                        "Porodica proizvoda se potvrđuje samo za tačan proizvod"
                );
            }

            feedbackService.recordForDevice(
                    item.matchingDecisionId(),
                    caller.clientTokenHash(),
                    new ProductMatchFeedbackRequest(
                            null,
                            ProductMatchFeedbackAction.CONFIRMED,
                            request.canonicalProductId(),
                            request.note(),
                            request.productFamilyId()
                    )
            );

            if (request.productFamilyId() != null) {
                item = shoppingListRepository.confirmProductFamilyMatch(
                        listId,
                        itemId,
                        request.productFamilyId(),
                        item.matchingDecisionId()
                ).orElseThrow(() -> itemNotFound(itemId));
            } else {
                item = updateResult(
                        listId,
                        itemId,
                        ShoppingItemMatchingStatus.CONFIRMED,
                        request.canonicalProductId(),
                        item.matchingDecisionId(),
                        BigDecimal.ONE.setScale(4),
                        "user-confirmation-v1"
                );
            }
        } else {
            if (request.canonicalProductId() != null
                    || request.productFamilyId() != null) {
                throw badRequest(
                        "Odbijanje ne sme da izabere kanonski proizvod"
                );
            }

            feedbackService.recordForDevice(
                    item.matchingDecisionId(),
                    caller.clientTokenHash(),
                    new ProductMatchFeedbackRequest(
                            null,
                            ProductMatchFeedbackAction.REJECTED,
                            null,
                            request.note()
                    )
            );

            item = updateResult(
                    listId,
                    itemId,
                    ShoppingItemMatchingStatus.UNMATCHED,
                    null,
                    item.matchingDecisionId(),
                    item.matchingScore(),
                    "user-rejection-v1"
            );
        }

        shoppingListRepository.touch(listId);
        return item;
    }

    /**
     * A line keeps the reading it got when it was pasted, so the slava list of
     * 13.09. still had "Belo meso 3kg" as an unknown product after the words
     * were learned. What nobody has decided on is read again from what was
     * written. A product someone picked or turned down is left alone, and a
     * kind from the dictionary never falls back to a single product; a kind
     * found only by names does once no name says its words.
     */
    private ShoppingListItemResponse readAgain(
            Long listId,
            ShoppingListItemResponse item
    ) {
        if (item.rawInput() == null || item.rawInput().isBlank()) {
            return item;
        }

        boolean undecidedProduct =
                item.matchingRule() == ShoppingItemRule.EXACT_PRODUCT
                        && item.barcode() == null
                        && item.matchedCanonicalProductId() == null
                        && item.matchingStatus()
                        != ShoppingItemMatchingStatus.CONFIRMED
                        && (item.matchingAlgorithmVersion() == null
                        || !item.matchingAlgorithmVersion().startsWith("user-"));

        FlexibleItemConstraints constraints = item.flexibleConstraints();

        // A kind of product the words name is stored as confirmed.
        boolean unknownKind =
                item.matchingRule() == ShoppingItemRule.FLEXIBLE_CATEGORY
                        && item.matchingStatus()
                        != ShoppingItemMatchingStatus.CONFIRMED
                        && constraints != null
                        && constraints.requiredBrand() == null
                        && constraints.minPackageQuantity() == null
                        && constraints.maxPackageQuantity() == null;

        if (!undecidedProduct && !unknownKind) {
            return item;
        }

        ShoppingLineInterpreter.InterpretedLine line =
                lineInterpreter.interpret(item.rawInput());

        if (line.matchingRule() == ShoppingItemRule.FLEXIBLE_CATEGORY) {
            boolean keepsAmount = line.targetQuantity() == null
                    && constraints != null
                    && constraints.targetQuantity() != null;

            return shoppingListRepository.updateItem(
                    listId,
                    item.id(),
                    line.name(),
                    item.rawInput(),
                    null,
                    null,
                    null,
                    item.quantity(),
                    ShoppingItemRule.FLEXIBLE_CATEGORY,
                    line.category(),
                    line.normalizedCategory(),
                    line.shoppingIntentId(),
                    line.requiredBrand(),
                    null,
                    null,
                    keepsAmount ? constraints.requiredBaseUnit() : line.baseUnit(),
                    keepsAmount ? constraints.targetQuantity() : line.targetQuantity()
            ).orElse(item);
        }

        // A kind found only by the products' names ("tortilje") that no
        // name says as a whole word any more is one product to look up, so
        // it shows "Nije pronađeno" instead of what a name starts with:
        // "kinoa" was Kinder Cards (šesti test, 6.11.2026).
        if (unknownKind || !line.name().equals(item.name())) {
            return shoppingListRepository.updateItem(
                    listId,
                    item.id(),
                    line.name(),
                    item.rawInput(),
                    null,
                    null,
                    null,
                    item.quantity(),
                    ShoppingItemRule.EXACT_PRODUCT,
                    null,
                    null,
                    null,
                    null,
                    null,
                    null,
                    null,
                    null
            ).orElse(item);
        }

        return item;
    }

    private ShoppingItemMatchResult matchItem(
            Long listId,
            ShoppingListItemResponse item,
            DeviceCaller caller,
            boolean includeProductsWithoutBarcode
    ) {
        if (item.matchingStatus()
                == ShoppingItemMatchingStatus.CONFIRMED) {
            return resultForStoredItem(
                    item,
                    false,
                    item.matchingRule() == ShoppingItemRule.FLEXIBLE_CATEGORY
                            ? "Biramo najpovoljniju ponudu u prodavnicama u blizini."
                            : "Proizvod je potvrđen."
            );
        }

        Checked checked = check(
                listId,
                item,
                caller,
                includeProductsWithoutBarcode
        );
        ShoppingListItemResponse updated = checked.updated();
        ProductMatchDecision decision = checked.decision();

        boolean blocksOptimization =
                updated.matchingRule() == ShoppingItemRule.EXACT_PRODUCT
                        && updated.matchingStatus()
                        == ShoppingItemMatchingStatus.NEEDS_CONFIRMATION;

        return new ShoppingItemMatchResult(
                updated.id(),
                updated.name(),
                updated.matchingRule(),
                updated.matchingStatus(),
                updated.matchedCanonicalProductId(),
                updated.matchingDecisionId(),
                updated.matchingScore(),
                blocksOptimization,
                explanation(
                        updated,
                        decision.candidates().isEmpty()
                                ? null
                                : decision.candidates().getFirst().name()
                ),
                decision.candidates()
        );
    }

    private record Checked(
            ShoppingListItemResponse updated,
            ProductMatchDecision decision
    ) {
    }

    /** Looks the item up and stores what was found. */
    private Checked check(
            Long listId,
            ShoppingListItemResponse item,
            DeviceCaller caller,
            boolean includeProductsWithoutBarcode
    ) {
        ProductMatchDecision decision;

        if (item.matchingRule()
                == ShoppingItemRule.FLEXIBLE_CATEGORY) {
            FlexibleItemConstraints constraints =
                    item.flexibleConstraints();

            String query = flexibleQuery(item, constraints);

            // A flexible item is never pinned to one product, so it gets
            // no candidate it could only confirm as a family.
            decision = decisionService.decideFromProductSearch(
                    query,
                    CANDIDATE_LIMIT,
                    caller.clientTokenHash(),
                    candidate -> satisfiesConstraints(
                            candidate,
                            constraints
                    ),
                    false,
                    false
            );
        } else {
            decision = decisionService.decideFromProductSearch(
                    item.name(),
                    CANDIDATE_LIMIT,
                    caller.clientTokenHash(),
                    candidate -> true,
                    true,
                    includeProductsWithoutBarcode
            );
        }

        ShoppingItemMatchingStatus status = switch (
                decision.status()
        ) {
            case AUTO_ACCEPTED ->
                    ShoppingItemMatchingStatus.AUTO_MATCHED;
            case NEEDS_CONFIRMATION ->
                    ShoppingItemMatchingStatus.NEEDS_CONFIRMATION;
            case UNMATCHED -> ShoppingItemMatchingStatus.UNMATCHED;
        };

        // A kind nobody taught us is priced by name alone, so it is found
        // exactly when the plan can price it: one state here and in the plan.
        if (item.matchingRule() == ShoppingItemRule.FLEXIBLE_CATEGORY) {
            status = foundByName(listId, item)
                    ? ShoppingItemMatchingStatus.AUTO_MATCHED
                    : ShoppingItemMatchingStatus.UNMATCHED;
        }

        ShoppingListItemResponse updated = updateResult(
                listId,
                item.id(),
                status,
                decision.matchedCanonicalProductId(),
                decision.decisionId(),
                decision.score(),
                decision.algorithmVersion()
        );

        return new Checked(updated, decision);
    }

    private ShoppingItemMatchResult resultForStoredItem(
            ShoppingListItemResponse item,
            boolean blocksOptimization,
            String explanation
    ) {
        return new ShoppingItemMatchResult(
                item.id(),
                item.name(),
                item.matchingRule(),
                item.matchingStatus(),
                item.matchedCanonicalProductId(),
                item.matchingDecisionId(),
                item.matchingScore(),
                blocksOptimization,
                explanation,
                List.of()
        );
    }

    private ShoppingListItemResponse updateResult(
            Long listId,
            Long itemId,
            ShoppingItemMatchingStatus status,
            Long matchedCanonicalProductId,
            Long decisionId,
            BigDecimal score,
            String algorithmVersion
    ) {
        return shoppingListRepository.updateMatchingResult(
                listId,
                itemId,
                status,
                matchedCanonicalProductId,
                decisionId,
                score,
                algorithmVersion
        ).orElseThrow(() -> itemNotFound(itemId));
    }

    private String flexibleQuery(
            ShoppingListItemResponse item,
            FlexibleItemConstraints constraints
    ) {
        if (constraints == null) {
            return item.name();
        }

        StringBuilder query = new StringBuilder(
                constraints.category()
        );

        if (constraints.requiredBrand() != null) {
            query.append(' ').append(constraints.requiredBrand());
        }

        if (constraints.minPackageQuantity() != null
                && constraints.maxPackageQuantity() != null
                && constraints.minPackageQuantity().compareTo(
                constraints.maxPackageQuantity()
        ) == 0
                && constraints.requiredBaseUnit() != null) {
            query.append(' ')
                    .append(
                            constraints.minPackageQuantity()
                                    .stripTrailingZeros()
                                    .toPlainString()
                    )
                    .append(' ')
                    .append(constraints.requiredBaseUnit());
        }

        return query.toString();
    }

    private boolean satisfiesConstraints(
            FuzzyProductCandidate candidate,
            FlexibleItemConstraints constraints
    ) {
        if (constraints == null) {
            return true;
        }

        if (constraints.requiredBrand() != null) {
            String requestedBrand = productNameNormalizer.normalize(
                    constraints.requiredBrand()
            );

            String candidateBrand = productNameNormalizer.normalize(
                    candidate.brand()
            );

            if (!requestedBrand.equals(candidateBrand)) {
                return false;
            }
        }

        if (constraints.requiredBaseUnit() != null
                && !constraints.requiredBaseUnit().equals(
                candidate.baseUnit()
        )) {
            return false;
        }

        if (constraints.minPackageQuantity() != null
                && (
                candidate.quantityValue() == null
                        || candidate.quantityValue().compareTo(
                        constraints.minPackageQuantity()
                ) < 0
        )) {
            return false;
        }

        return constraints.maxPackageQuantity() == null
                || (
                candidate.quantityValue() != null
                        && candidate.quantityValue().compareTo(
                        constraints.maxPackageQuantity()
                ) <= 0
        );
    }

    private String explanation(
            ShoppingListItemResponse item,
            String topCandidateName
    ) {
        if (item.matchingRule()
                == ShoppingItemRule.FLEXIBLE_CATEGORY) {
            String category = item.flexibleConstraints() == null
                    ? item.name()
                    : item.flexibleConstraints().category();

            return switch (item.matchingStatus()) {
                case CONFIRMED -> "Biramo najpovoljniju ponudu u prodavnicama u blizini.";
                case AUTO_MATCHED -> "Biramo najpovoljniji proizvod čiji naziv kaže „"
                        + category + "“.";
                default -> "„" + category + "“ ne prepoznajemo kao vrstu proizvoda, "
                        + "pa neće ući u račun. Izaberi proizvod iz pretrage.";
            };
        }

        return switch (item.matchingStatus()) {
            case AUTO_MATCHED -> topCandidateName == null
                    ? "Proizvod je prepoznat."
                    : "Prepoznato kao: " + topCandidateName;
            case NEEDS_CONFIRMATION ->
                    "Ima više sličnih proizvoda. Izaberi pravi pre računanja.";
            case UNMATCHED ->
                    "Ne nalazimo ovaj proizvod u cenovnicima, pa neće ući u račun.";
            case CONFIRMED -> "Proizvod je potvrđen.";
            case PENDING -> "Provera još nije pokrenuta.";
        };
    }

    private ResponseStatusException itemNotFound(Long itemId) {
        return new ResponseStatusException(
                HttpStatus.NOT_FOUND,
                "Stavka nije pronađena: " + itemId
        );
    }

    private ResponseStatusException badRequest(String message) {
        return new ResponseStatusException(
                HttpStatus.BAD_REQUEST,
                message
        );
    }
}
