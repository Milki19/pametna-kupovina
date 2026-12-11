package rs.pametnakupovina.backend.household;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

import java.sql.Array;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * What the phones of one account tell each other: names the household gave
 * them, who is in a shop right now, and a short list of things that happened
 * (added, removed, went shopping, came back).
 */
@Repository
public class HouseholdRepository {

    /** A trip that has not called in for this long counts as over. */
    static final Duration TRIP_GOES_QUIET_AFTER = Duration.ofMinutes(30);

    private static final String OPEN_TRIP = """
            trip.ended_at IS NULL
            AND trip.heartbeat_at > NOW() - make_interval(secs => %d)
            """.formatted(TRIP_GOES_QUIET_AFTER.toSeconds());

    private final JdbcClient jdbcClient;

    public HouseholdRepository(JdbcClient jdbcClient) {
        this.jdbcClient = jdbcClient;
    }

    public List<MemberRow> members(long accountId) {
        return jdbcClient.sql("""
                        SELECT id, member_name, name, last_seen_at
                        FROM app.account_device
                        WHERE account_id = :accountId
                        ORDER BY first_seen_at, id
                        """)
                .param("accountId", accountId)
                .query((row, number) -> new MemberRow(
                        row.getLong("id"),
                        row.getString("member_name"),
                        row.getString("name"),
                        instant(row, "last_seen_at")
                ))
                .list();
    }

    public void rename(long accountId, long deviceId, String memberName) {
        jdbcClient.sql("""
                        UPDATE app.account_device
                           SET member_name = :memberName
                         WHERE id = :deviceId
                           AND account_id = :accountId
                        """)
                .param("memberName", memberName)
                .param("deviceId", deviceId)
                .param("accountId", accountId)
                .update();
    }

    public List<TripRow> openTrips(long accountId) {
        return jdbcClient.sql("""
                        SELECT trip.id, trip.device_id, list.public_id, trip.store_id,
                               trip.store_label, trip.items_total, trip.bought_item_ids,
                               trip.missing_item_ids, trip.started_at, trip.heartbeat_at
                        FROM app.shopping_trip AS trip
                        JOIN app.shopping_list AS list ON list.id = trip.shopping_list_id
                        WHERE trip.account_id = :accountId
                          AND %s
                        ORDER BY trip.started_at
                        """.formatted(OPEN_TRIP))
                .param("accountId", accountId)
                .query(HouseholdRepository::trip)
                .list();
    }

    public Optional<TripRow> openTrip(long accountId, long deviceId) {
        return openTrips(accountId).stream()
                .filter(trip -> trip.deviceId() == deviceId)
                .findFirst();
    }

    /**
     * A phone starts shopping. Whatever trip it left open (the app was
     * killed, the battery ran out) ends quietly first.
     */
    public TripRow startTrip(
            long accountId,
            long deviceId,
            long listId,
            Long storeId,
            String storeLabel,
            int itemsTotal
    ) {
        jdbcClient.sql("""
                        UPDATE app.shopping_trip
                           SET ended_at = NOW()
                         WHERE device_id = :deviceId
                           AND ended_at IS NULL
                        """)
                .param("deviceId", deviceId)
                .update();

        long tripId = jdbcClient.sql("""
                        INSERT INTO app.shopping_trip (
                            account_id, device_id, shopping_list_id,
                            store_id, store_label, items_total
                        )
                        VALUES (:accountId, :deviceId, :listId, :storeId, :storeLabel, :itemsTotal)
                        RETURNING id
                        """)
                .param("accountId", accountId)
                .param("deviceId", deviceId)
                .param("listId", listId)
                .param("storeId", storeId)
                .param("storeLabel", storeLabel)
                .param("itemsTotal", itemsTotal)
                .query(Long.class)
                .single();

        return openTrips(accountId).stream()
                .filter(trip -> trip.id() == tripId)
                .findFirst()
                .orElseThrow();
    }

    /** The shopper's progress; also says the trip is still going. */
    public boolean updateTrip(
            long accountId,
            long deviceId,
            Long storeId,
            String storeLabel,
            int itemsTotal,
            List<Long> boughtItemIds,
            List<Long> missingItemIds
    ) {
        return jdbcClient.sql("""
                        UPDATE app.shopping_trip AS trip
                           SET store_id = COALESCE(:storeId, trip.store_id),
                               store_label = COALESCE(:storeLabel, trip.store_label),
                               items_total = :itemsTotal,
                               bought_item_ids = CAST(:bought AS BIGINT[]),
                               missing_item_ids = CAST(:missing AS BIGINT[]),
                               heartbeat_at = NOW()
                         WHERE trip.account_id = :accountId
                           AND trip.device_id = :deviceId
                           AND %s
                        """.formatted(OPEN_TRIP))
                .param("storeId", storeId)
                .param("storeLabel", storeLabel)
                .param("itemsTotal", itemsTotal)
                .param("bought", pgArray(boughtItemIds))
                .param("missing", pgArray(missingItemIds))
                .param("accountId", accountId)
                .param("deviceId", deviceId)
                .update() > 0;
    }

    /** Ends the phone's open trip, if it has one, and returns it as it ended. */
    public Optional<TripRow> endTrip(long accountId, long deviceId) {
        Optional<TripRow> open = openTrip(accountId, deviceId);

        jdbcClient.sql("""
                        UPDATE app.shopping_trip
                           SET ended_at = NOW()
                         WHERE account_id = :accountId
                           AND device_id = :deviceId
                           AND ended_at IS NULL
                        """)
                .param("accountId", accountId)
                .param("deviceId", deviceId)
                .update();

        return open;
    }

    /**
     * Writes an event only where someone else could read it: a phone alone
     * on its account has nobody to tell, and it costs nothing then.
     */
    public void record(
            long accountId,
            long deviceId,
            HouseholdEventKind kind,
            Long listId,
            Long itemId,
            String itemName,
            String storeLabel,
            Integer boughtCount,
            Integer itemsTotal
    ) {
        jdbcClient.sql("""
                        INSERT INTO app.household_event (
                            account_id, device_id, kind, shopping_list_id, item_id,
                            item_name, store_label, bought_count, items_total
                        )
                        SELECT :accountId, :deviceId, :kind, :listId, :itemId,
                               :itemName, :storeLabel, :boughtCount, :itemsTotal
                        WHERE EXISTS (
                            SELECT 1 FROM app.account_device
                            WHERE account_id = :accountId
                              AND id <> :deviceId
                        )
                        """)
                .param("accountId", accountId)
                .param("deviceId", deviceId)
                .param("kind", kind.name())
                .param("listId", listId)
                .param("itemId", itemId)
                .param("itemName", itemName)
                .param("storeLabel", storeLabel)
                .param("boughtCount", boughtCount)
                .param("itemsTotal", itemsTotal)
                .update();
    }

    public String itemName(long listId, long itemId) {
        return jdbcClient.sql("""
                        SELECT name
                        FROM app.shopping_list_item
                        WHERE id = :itemId
                          AND shopping_list_id = :listId
                        """)
                .param("itemId", itemId)
                .param("listId", listId)
                .query(String.class)
                .optional()
                .orElse(null);
    }

    /** What the other phones did after the given event, oldest first. */
    public List<EventRow> eventsAfter(long accountId, long deviceId, long afterId, int limit) {
        return jdbcClient.sql("""
                        SELECT event.id, event.device_id, event.kind, list.public_id,
                               event.item_id, event.item_name, event.store_label,
                               event.bought_count, event.items_total, event.created_at
                        FROM app.household_event AS event
                        LEFT JOIN app.shopping_list AS list ON list.id = event.shopping_list_id
                        WHERE event.account_id = :accountId
                          AND event.id > :afterId
                          AND event.device_id IS DISTINCT FROM :deviceId
                        ORDER BY event.id
                        LIMIT :limit
                        """)
                .param("accountId", accountId)
                .param("afterId", afterId)
                .param("deviceId", deviceId)
                .param("limit", limit)
                .query((row, number) -> new EventRow(
                        row.getLong("id"),
                        nullableLong(row, "device_id"),
                        HouseholdEventKind.valueOf(row.getString("kind")),
                        row.getObject("public_id", UUID.class),
                        nullableLong(row, "item_id"),
                        row.getString("item_name"),
                        row.getString("store_label"),
                        nullableInt(row, "bought_count"),
                        nullableInt(row, "items_total"),
                        instant(row, "created_at")
                ))
                .list();
    }

    public long latestEventId(long accountId) {
        return jdbcClient.sql("""
                        SELECT COALESCE(MAX(id), 0)
                        FROM app.household_event
                        WHERE account_id = :accountId
                        """)
                .param("accountId", accountId)
                .query(Long.class)
                .single();
    }

    /** Events are for telling, not for keeping: a few days, then gone. */
    public int forgetOld(Duration keepFor) {
        int events = jdbcClient.sql("""
                        DELETE FROM app.household_event
                         WHERE created_at < NOW() - make_interval(secs => :seconds)
                        """)
                .param("seconds", keepFor.toSeconds())
                .update();

        int trips = jdbcClient.sql("""
                        DELETE FROM app.shopping_trip
                         WHERE COALESCE(ended_at, heartbeat_at) < NOW() - make_interval(secs => :seconds)
                        """)
                .param("seconds", keepFor.toSeconds())
                .update();

        return events + trips;
    }

    private static TripRow trip(ResultSet row, int number) throws SQLException {
        return new TripRow(
                row.getLong("id"),
                row.getLong("device_id"),
                row.getObject("public_id", UUID.class),
                nullableLong(row, "store_id"),
                row.getString("store_label"),
                row.getInt("items_total"),
                longs(row.getArray("bought_item_ids")),
                longs(row.getArray("missing_item_ids")),
                instant(row, "started_at"),
                instant(row, "heartbeat_at")
        );
    }

    private static String pgArray(List<Long> ids) {
        StringBuilder text = new StringBuilder("{");
        for (int index = 0; index < ids.size(); index++) {
            if (index > 0) {
                text.append(',');
            }
            text.append(ids.get(index).longValue());
        }
        return text.append('}').toString();
    }

    private static List<Long> longs(Array array) throws SQLException {
        if (array == null) {
            return List.of();
        }
        Object[] values = (Object[]) array.getArray();
        return Arrays.stream(values).map(value -> ((Number) value).longValue()).toList();
    }

    private static Instant instant(ResultSet row, String column) throws SQLException {
        OffsetDateTime value = row.getObject(column, OffsetDateTime.class);
        return value == null ? null : value.toInstant();
    }

    private static Long nullableLong(ResultSet row, String column) throws SQLException {
        long value = row.getLong(column);
        return row.wasNull() ? null : value;
    }

    private static Integer nullableInt(ResultSet row, String column) throws SQLException {
        int value = row.getInt(column);
        return row.wasNull() ? null : value;
    }

    public record MemberRow(long deviceId, String memberName, String deviceName, Instant lastSeenAt) {
    }

    public record TripRow(
            long id,
            long deviceId,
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

    public record EventRow(
            long id,
            Long deviceId,
            HouseholdEventKind kind,
            UUID listId,
            Long itemId,
            String itemName,
            String storeLabel,
            Integer boughtCount,
            Integer itemsTotal,
            Instant at
    ) {
    }
}
