package rs.pametnakupovina.backend.shoppinglist;

import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.bind.annotation.PutMapping;
import rs.pametnakupovina.backend.household.HouseholdService;
import rs.pametnakupovina.backend.security.DeviceCaller;

import java.util.List;

@RestController
@RequestMapping("/api/v1/shopping-lists")
public class ShoppingListController {

    private final ShoppingListService service;
    private final ShoppingListPricingService pricingService;
    private final ShoppingListOptimizationService optimizationService;
    private final ShoppingListMatchingService matchingService;
    private final HouseholdService householdService;

    public ShoppingListController(
            ShoppingListService service,
            ShoppingListPricingService pricingService,
            ShoppingListOptimizationService optimizationService,
            ShoppingListMatchingService matchingService,
            HouseholdService householdService
    ) {
        this.service = service;
        this.pricingService = pricingService;
        this.optimizationService = optimizationService;
        this.matchingService = matchingService;
        this.householdService = householdService;
    }

    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    public ShoppingListSummary create(
            DeviceCaller caller,
            @RequestBody CreateShoppingListRequest request
    ) {
        return service.create(request, caller.accountId());
    }

    @GetMapping
    public List<ShoppingListSummary> findAll(
            DeviceCaller caller
    ) {
        return service.findAll(caller.accountId());
    }

    @GetMapping("/{listId}")
    public ShoppingListResponse findById(
            @ListRef Long listId,
            DeviceCaller caller
    ) {
        return service.findById(listId, caller.accountId());
    }

    @PutMapping("/{listId}")
    public ShoppingListResponse updateList(
            @ListRef Long listId,
            DeviceCaller caller,
            @RequestBody UpdateShoppingListRequest request
    ) {
        return service.updateList(listId, caller.accountId(), request);
    }

    @PostMapping("/{listId}/items")
    @ResponseStatus(HttpStatus.CREATED)
    public ShoppingListItemResponse addItem(
            @ListRef Long listId,
            DeviceCaller caller,
            @RequestBody AddShoppingListItemRequest request
    ) {
        ShoppingListItemResponse added = service.addItem(listId, caller.accountId(), request);
        // Ukućanin koji je baš u prodavnici treba to da vidi.
        householdService.itemAdded(caller, listId, added.id(), added.name());
        return added;
    }

    @PostMapping("/{listId}/items/paste")
    @ResponseStatus(HttpStatus.CREATED)
    public PasteShoppingListItemsResponse pasteItems(
            @ListRef Long listId,
            DeviceCaller caller,
            @RequestBody PasteShoppingListItemsRequest request
    ) {
        PasteShoppingListItemsResponse pasted = service.addPastedItems(
                listId,
                caller.accountId(),
                request
        );
        pasted.items().forEach(item -> householdService.itemAdded(caller, listId, item.id(), item.name()));
        return matchingService.checkPasted(listId, caller, pasted);
    }

    @GetMapping("/{listId}/best-prices")
    public ShoppingListBestPriceResponse calculateBestPrices(
            @ListRef Long listId,
            DeviceCaller caller
    ) {
        service.requireOwnedList(listId, caller.accountId());
        return pricingService.calculateBestPrices(listId);
    }

    @PostMapping("/{listId}/matching")
    public ShoppingListMatchingResponse matchItems(
            @ListRef Long listId,
            DeviceCaller caller,
            @RequestParam(
                    name = "includeProductsWithoutBarcode",
                    defaultValue = "false"
            ) boolean includeProductsWithoutBarcode
    ) {
        return matchingService.match(
                listId,
                caller,
                includeProductsWithoutBarcode
        );
    }

    @PostMapping("/{listId}/items/{itemId}/matching")
    public ShoppingItemMatchResult matchItem(
            @ListRef Long listId,
            @PathVariable("itemId") Long itemId,
            DeviceCaller caller,
            @RequestParam(
                    name = "includeProductsWithoutBarcode",
                    defaultValue = "false"
            ) boolean includeProductsWithoutBarcode
    ) {
        return matchingService.matchOne(
                listId,
                itemId,
                caller,
                includeProductsWithoutBarcode
        );
    }

    @PutMapping("/{listId}/items/{itemId}/match")
    public ShoppingListItemResponse resolveItemMatch(
            @ListRef Long listId,
            @PathVariable("itemId") Long itemId,
            DeviceCaller caller,
            @RequestBody ResolveShoppingItemMatchRequest request
    ) {
        return matchingService.resolve(
                listId,
                itemId,
                caller,
                request
        );
    }

    /** „Neka aplikacija izabere najpovoljnije": bilo koji proizvod te vrste. */
    @PutMapping("/{listId}/items/{itemId}/any-of-kind")
    public ShoppingListItemResponse useAnyOfTheKind(
            @ListRef Long listId,
            @PathVariable("itemId") Long itemId,
            DeviceCaller caller
    ) {
        return service.useAnyOfTheKind(
                listId,
                itemId,
                caller.accountId()
        );
    }

    @GetMapping("/{listId}/optimization")
    public ShoppingListOptimizationResponse optimize(
            @ListRef Long listId,
            DeviceCaller caller
    ) {
        service.requireOwnedList(listId, caller.accountId());
        return optimizationService.optimize(listId);
    }

    @PutMapping("/{listId}/items/{itemId}")
    public ShoppingListItemResponse updateItem(
            @ListRef Long listId,
            @PathVariable("itemId") Long itemId,
            DeviceCaller caller,
            @RequestBody UpdateShoppingListItemRequest request
    ) {
        return service.updateItem(
                listId,
                itemId,
                caller.accountId(),
                request
        );
    }

    @DeleteMapping("/{listId}/items/{itemId}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void deleteItem(
            @ListRef Long listId,
            @PathVariable("itemId") Long itemId,
            DeviceCaller caller
    ) {
        String name = householdService.itemName(listId, itemId);
        service.deleteItem(listId, itemId, caller.accountId());
        householdService.itemRemoved(caller, listId, itemId, name);
    }

    @DeleteMapping("/{listId}/items")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void deleteAllItems(
            @ListRef Long listId,
            DeviceCaller caller
    ) {
        service.deleteAllItems(listId, caller.accountId());
    }

    @DeleteMapping("/{listId}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void deleteList(
            @ListRef Long listId,
            DeviceCaller caller
    ) {
        service.deleteList(listId, caller.accountId());
    }
}
