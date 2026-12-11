package rs.pametnakupovina.backend.household;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;
import rs.pametnakupovina.backend.security.DeviceCaller;

import java.time.Instant;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * A household is the phones of one account. This is what they tell each
 * other while they shop: who is in which shop, how far along, and what the
 * others added or took off the list in the meantime.
 *
 * <p>Nothing here is pushed. The phones ask ({@link #live}) — often while
 * someone is shopping, rarely otherwise — so the server needs no push
 * service and no third party learns who shops where.
 */
@Service
public class HouseholdService {

    static final int LONGEST_MEMBER_NAME = 24;
    static final int LONGEST_STORE_LABEL = 120;
    static final int MOST_EVENTS_AT_ONCE = 50;
    static final int MOST_ITEMS_ON_A_TRIP = 1000;

    private static final Logger log = LoggerFactory.getLogger(HouseholdService.class);

    private final HouseholdRepository repository;

    public HouseholdService(HouseholdRepository repository) {
        this.repository = repository;
    }

    public Household household(DeviceCaller caller) {
        List<HouseholdRepository.MemberRow> rows = repository.members(caller.accountId());
        Map<Long, HouseholdRepository.MemberRow> byDevice = byDevice(rows);
        Map<Long, Trip> trips = new HashMap<>();
        for (HouseholdRepository.TripRow trip : repository.openTrips(caller.accountId())) {
            trips.put(trip.deviceId(), trip(trip, byDevice, caller));
        }

        List<Member> members = rows.stream()
                .map(row -> new Member(
                        row.deviceId(),
                        row.memberName(),
                        row.deviceName(),
                        row.deviceId() == caller.deviceId(),
                        row.lastSeenAt(),
                        trips.get(row.deviceId())
                ))
                .toList();

        return new Household(members.size() > 1, members);
    }

    @Transactional
    public Household rename(DeviceCaller caller, String name) {
        String cleaned = name == null ? null : name.strip().replaceAll("\\s+", " ");
        if (cleaned != null && cleaned.isEmpty()) {
            cleaned = null;
        }
        if (cleaned != null && cleaned.length() > LONGEST_MEMBER_NAME) {
            throw new ResponseStatusException(
                    HttpStatus.BAD_REQUEST,
                    "Ime može imati najviše " + LONGEST_MEMBER_NAME + " znakova."
            );
        }
        repository.rename(caller.accountId(), caller.deviceId(), cleaned);
        return household(caller);
    }

    /**
     * What happened since {@code afterId}, and who is shopping now. A phone
     * that has seen nothing yet (no {@code afterId}) gets only the number to
     * start from, so joining does not replay the last three days.
     */
    public Live live(DeviceCaller caller, Long afterId) {
        long latest = repository.latestEventId(caller.accountId());
        Map<Long, HouseholdRepository.MemberRow> byDevice = byDevice(repository.members(caller.accountId()));

        List<Event> events = afterId == null || afterId < 0
                ? List.of()
                : repository.eventsAfter(caller.accountId(), caller.deviceId(), afterId, MOST_EVENTS_AT_ONCE)
                .stream()
                .map(row -> new Event(
                        row.id(),
                        row.kind(),
                        row.deviceId(),
                        nameOf(row.deviceId(), byDevice),
                        row.listId(),
                        row.itemId(),
                        row.itemName(),
                        row.storeLabel(),
                        row.boughtCount(),
                        row.itemsTotal(),
                        row.at()
                ))
                .toList();

        // Ako je stiglo više od jedne strane, sledeći put se nastavlja od poslednjeg poslatog.
        long next = events.size() == MOST_EVENTS_AT_ONCE ? events.getLast().id() : latest;

        List<Trip> trips = repository.openTrips(caller.accountId()).stream()
                .map(trip -> trip(trip, byDevice, caller))
                .toList();

        return new Live(next, events, trips);
    }

    @Transactional
    public Trip startTrip(DeviceCaller caller, long listId, TripRequest request) {
        TripRequest safe = request == null ? new TripRequest(null, null, 0, null, null) : request;
        String storeLabel = storeLabel(safe.storeLabel());
        int itemsTotal = itemsTotal(safe.itemsTotal());

        HouseholdRepository.TripRow trip = repository.startTrip(
                caller.accountId(),
                caller.deviceId(),
                listId,
                safe.storeId(),
                storeLabel,
                itemsTotal
        );
        repository.record(caller.accountId(), caller.deviceId(), HouseholdEventKind.TRIP_STARTED,
                listId, null, null, storeLabel, 0, itemsTotal);

        return trip(trip, byDevice(repository.members(caller.accountId())), caller);
    }

    @Transactional
    public Trip updateTrip(DeviceCaller caller, TripRequest request) {
        if (request == null) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Nedostaje stanje kupovine.");
        }
        List<Long> bought = ids(request.boughtItemIds());
        List<Long> missing = ids(request.missingItemIds());

        boolean updated = repository.updateTrip(
                caller.accountId(),
                caller.deviceId(),
                request.storeId(),
                storeLabel(request.storeLabel()),
                itemsTotal(request.itemsTotal()),
                bought,
                missing
        );
        if (!updated) {
            // Isteklo (pola sata bez javljanja) ili je završeno sa drugog mesta.
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Kupovina nije u toku.");
        }

        return repository.openTrip(caller.accountId(), caller.deviceId())
                .map(trip -> trip(trip, byDevice(repository.members(caller.accountId())), caller))
                .orElseThrow();
    }

    /** The shopper is done; the others hear how it went. Ending twice is fine. */
    @Transactional
    public void endTrip(DeviceCaller caller) {
        repository.endTrip(caller.accountId(), caller.deviceId()).ifPresent(trip ->
                repository.record(caller.accountId(), caller.deviceId(), HouseholdEventKind.TRIP_ENDED,
                        null, null, null, trip.storeLabel(), trip.boughtItemIds().size(), trip.itemsTotal()));
    }

    /**
     * The list change already happened; telling the household is extra, so
     * a failure here is logged and the shopper still gets their answer.
     */
    public void itemAdded(DeviceCaller caller, long listId, Long itemId, String itemName) {
        tell(caller, HouseholdEventKind.ITEM_ADDED, listId, itemId, itemName);
    }

    public void itemRemoved(DeviceCaller caller, long listId, Long itemId, String itemName) {
        tell(caller, HouseholdEventKind.ITEM_REMOVED, listId, itemId, itemName);
    }

    /** The item's name, read before it is deleted; null if there is none. */
    public String itemName(long listId, Long itemId) {
        return itemId == null ? null : repository.itemName(listId, itemId);
    }

    private void tell(DeviceCaller caller, HouseholdEventKind kind, long listId, Long itemId, String itemName) {
        try {
            repository.record(caller.accountId(), caller.deviceId(), kind,
                    listId, itemId, shorten(itemName), null, null, null);
        } catch (RuntimeException error) {
            log.warn("Household event {} not recorded: {}", kind, error.getMessage());
        }
    }

    private Trip trip(
            HouseholdRepository.TripRow row,
            Map<Long, HouseholdRepository.MemberRow> byDevice,
            DeviceCaller caller
    ) {
        return new Trip(
                row.deviceId(),
                nameOf(row.deviceId(), byDevice),
                row.deviceId() == caller.deviceId(),
                row.listId(),
                row.storeId(),
                row.storeLabel(),
                row.itemsTotal(),
                row.boughtItemIds(),
                row.missingItemIds(),
                row.startedAt(),
                row.heartbeatAt()
        );
    }

    private static Map<Long, HouseholdRepository.MemberRow> byDevice(List<HouseholdRepository.MemberRow> rows) {
        Map<Long, HouseholdRepository.MemberRow> byDevice = new HashMap<>();
        rows.forEach(row -> byDevice.put(row.deviceId(), row));
        return byDevice;
    }

    /** The name the household gave the phone; null lets the app say "Ukućanin". */
    private static String nameOf(Long deviceId, Map<Long, HouseholdRepository.MemberRow> byDevice) {
        if (deviceId == null) {
            return null;
        }
        HouseholdRepository.MemberRow member = byDevice.get(deviceId);
        return member == null ? null : member.memberName();
    }

    private static String storeLabel(String label) {
        if (label == null || label.isBlank()) {
            return null;
        }
        String stripped = label.strip();
        return stripped.length() > LONGEST_STORE_LABEL ? stripped.substring(0, LONGEST_STORE_LABEL) : stripped;
    }

    private static int itemsTotal(Integer total) {
        if (total == null) {
            return 0;
        }
        if (total < 0 || total > MOST_ITEMS_ON_A_TRIP) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Neispravan broj stavki.");
        }
        return total;
    }

    private static List<Long> ids(List<Long> ids) {
        if (ids == null) {
            return List.of();
        }
        if (ids.size() > MOST_ITEMS_ON_A_TRIP) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Previše stavki.");
        }
        return List.copyOf(new LinkedHashSet<>(ids.stream()
                .filter(id -> id != null && id > 0)
                .toList()));
    }

    private static String shorten(String name) {
        if (name == null) {
            return null;
        }
        String stripped = name.strip();
        return stripped.length() > 500 ? stripped.substring(0, 500) : stripped;
    }

    /** @param shared whether more than one phone is on the account */
    public record Household(boolean shared, List<Member> members) {
    }

    /**
     * @param name       the name the household gave this phone, or null
     * @param deviceName what the phone calls itself ("Pixel 8"), or null
     * @param trip       the shop this phone is in right now, or null
     */
    public record Member(
            long deviceId,
            String name,
            String deviceName,
            boolean me,
            Instant lastSeenAt,
            Trip trip
    ) {
    }

    public record Trip(
            long deviceId,
            String who,
            boolean me,
            UUID listId,
            Long storeId,
            String storeLabel,
            int itemsTotal,
            List<Long> boughtItemIds,
            List<Long> missingItemIds,
            Instant startedAt,
            Instant heartbeatAt
    ) {
    }

    /** @param latestEventId what to send as {@code after} next time */
    public record Live(long latestEventId, List<Event> events, List<Trip> trips) {
    }

    public record Event(
            long id,
            HouseholdEventKind kind,
            Long deviceId,
            String who,
            UUID listId,
            Long itemId,
            String itemName,
            String storeLabel,
            Integer boughtCount,
            Integer itemsTotal,
            Instant at
    ) {
    }

    public record TripRequest(
            Long storeId,
            String storeLabel,
            Integer itemsTotal,
            List<Long> boughtItemIds,
            List<Long> missingItemIds
    ) {
    }

    public record RenameRequest(String name) {
    }
}
