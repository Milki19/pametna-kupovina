package rs.pametnakupovina.backend.household;

import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;
import rs.pametnakupovina.backend.security.DeviceCaller;
import rs.pametnakupovina.backend.shoppinglist.ListRef;
import rs.pametnakupovina.backend.shoppinglist.ShoppingListService;

/**
 * The household's own paths live under the account (a household is the
 * phones of one account); starting a trip names its list, so it lives under
 * the list and gets the same ownership check as everything else there.
 */
@RestController
public class HouseholdController {

    private final HouseholdService householdService;
    private final ShoppingListService shoppingListService;

    public HouseholdController(HouseholdService householdService, ShoppingListService shoppingListService) {
        this.householdService = householdService;
        this.shoppingListService = shoppingListService;
    }

    @GetMapping("/api/v1/accounts/household")
    public HouseholdService.Household household(DeviceCaller caller) {
        return householdService.household(caller);
    }

    @PutMapping("/api/v1/accounts/household/me")
    public HouseholdService.Household rename(
            DeviceCaller caller,
            @RequestBody HouseholdService.RenameRequest request
    ) {
        return householdService.rename(caller, request == null ? null : request.name());
    }

    @GetMapping("/api/v1/accounts/household/live")
    public HouseholdService.Live live(
            DeviceCaller caller,
            @RequestParam(name = "after", required = false) Long after
    ) {
        return householdService.live(caller, after);
    }

    @PostMapping("/api/v1/shopping-lists/{listId}/trip")
    @ResponseStatus(HttpStatus.CREATED)
    public HouseholdService.Trip startTrip(
            @ListRef Long listId,
            DeviceCaller caller,
            @RequestBody(required = false) HouseholdService.TripRequest request
    ) {
        shoppingListService.requireOwnedList(listId, caller.accountId());
        return householdService.startTrip(caller, listId, request);
    }

    @PutMapping("/api/v1/accounts/household/trip")
    public HouseholdService.Trip updateTrip(
            DeviceCaller caller,
            @RequestBody HouseholdService.TripRequest request
    ) {
        return householdService.updateTrip(caller, request);
    }

    @DeleteMapping("/api/v1/accounts/household/trip")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void endTrip(DeviceCaller caller) {
        householdService.endTrip(caller);
    }
}
