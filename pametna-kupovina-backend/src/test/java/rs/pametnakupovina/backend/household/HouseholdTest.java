package rs.pametnakupovina.backend.household;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.WebApplicationContext;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.setup.SecurityMockMvcConfigurers.springSecurity;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;

/**
 * Dad is in the shop, I add milk at home: his phone hears about it on its
 * next call, mine does not hear about my own milk, and both see how far
 * along he is. A stranger's phone sees none of it.
 */
@SpringBootTest(properties = "price-import.minimum-snapshot-date=")
@Testcontainers
class HouseholdTest {

    @Container
    @ServiceConnection
    static final PostgreSQLContainer POSTGRES =
            new PostgreSQLContainer(
                    DockerImageName
                            .parse("ghcr.io/baosystems/postgis:16-3.5")
                            .asCompatibleSubstituteFor("postgres")
            )
                    .withDatabaseName("pametna_kupovina_test")
                    .withUsername("test")
                    .withPassword("test");

    private static final ObjectMapper JSON = new ObjectMapper();

    @Autowired
    private WebApplicationContext context;

    @Autowired
    private JdbcClient jdbcClient;

    private MockMvc mvc;

    @BeforeEach
    void throughTheSameFilterAsProduction() {
        mvc = MockMvcBuilders.webAppContextSetup(context)
                .apply(springSecurity())
                .build();
    }

    @Test
    void whatIAddWhileDadShopsReachesHisPhoneAndNotMine() throws Exception {
        String me = access(open());
        String dad = access(open());
        join(me, dad);
        String listId = createList(me, "Nedelja");

        rename(me, "Milki");
        rename(dad, "Tata");

        // Oba telefona počinju od istog broja.
        long dadAfter = live(dad, null).path("latestEventId").asLong();
        long myAfter = live(me, null).path("latestEventId").asLong();

        JsonNode trip = send(post("/api/v1/shopping-lists/" + listId + "/trip"), dad,
                "{\"storeId\":7,\"storeLabel\":\"Maxi, Južni bulevar\",\"itemsTotal\":3}", 201);
        assertThat(trip.path("who").asText()).isEqualTo("Tata");
        assertThat(trip.path("me").asBoolean()).isTrue();

        JsonNode milk = send(post("/api/v1/shopping-lists/" + listId + "/items"), me,
                "{\"name\":\"Mleko\",\"rawInput\":\"mleko\"}", 201);

        JsonNode dadSees = live(dad, dadAfter);
        assertThat(dadSees.path("events")).hasSize(1);
        JsonNode added = dadSees.path("events").get(0);
        assertThat(added.path("kind").asText()).isEqualTo("ITEM_ADDED");
        assertThat(added.path("who").asText()).isEqualTo("Milki");
        assertThat(added.path("itemName").asText()).isEqualTo("Mleko");
        assertThat(added.path("itemId").asLong()).isEqualTo(milk.path("id").asLong());
        assertThat(added.path("listId").asText()).isEqualTo(listId);

        JsonNode iSee = live(me, myAfter);
        assertThat(iSee.path("events")).hasSize(1);
        assertThat(iSee.path("events").get(0).path("kind").asText()).isEqualTo("TRIP_STARTED");
        assertThat(iSee.path("events").get(0).path("storeLabel").asText()).isEqualTo("Maxi, Južni bulevar");
        assertThat(iSee.path("trips")).hasSize(1);
        assertThat(iSee.path("trips").get(0).path("who").asText()).isEqualTo("Tata");
        assertThat(iSee.path("trips").get(0).path("me").asBoolean()).isFalse();

        // Ono što je već viđeno ne stiže ponovo.
        assertThat(live(dad, dadSees.path("latestEventId").asLong()).path("events")).isEmpty();
    }

    @Test
    void theHouseholdSeesWhatTheShopperBoughtAndHowItEnded() throws Exception {
        String me = access(open());
        String dad = access(open());
        join(me, dad);
        String listId = createList(me, "Subota");
        JsonNode bread = send(post("/api/v1/shopping-lists/" + listId + "/items"), me,
                "{\"name\":\"Hleb\",\"rawInput\":\"hleb\"}", 201);
        long after = live(me, null).path("latestEventId").asLong();

        send(post("/api/v1/shopping-lists/" + listId + "/trip"), dad,
                "{\"storeLabel\":\"Lidl\",\"itemsTotal\":2}", 201);
        send(put("/api/v1/accounts/household/trip"), dad,
                "{\"itemsTotal\":2,\"boughtItemIds\":[" + bread.path("id").asLong() + "],\"missingItemIds\":[]}", 200);

        JsonNode household = send(get("/api/v1/accounts/household"), me, null, 200);
        assertThat(household.path("shared").asBoolean()).isTrue();
        assertThat(household.path("members")).hasSize(2);
        JsonNode dadTrip = null;
        for (JsonNode member : household.path("members")) {
            if (!member.path("me").asBoolean()) {
                dadTrip = member.path("trip");
            }
        }
        assertThat(dadTrip).isNotNull();
        assertThat(dadTrip.path("boughtItemIds").get(0).asLong()).isEqualTo(bread.path("id").asLong());

        assertThat(status(delete("/api/v1/accounts/household/trip"), dad)).isEqualTo(204);
        // Završiti dvaput nije greška.
        assertThat(status(delete("/api/v1/accounts/household/trip"), dad)).isEqualTo(204);

        JsonNode seen = live(me, after);
        JsonNode ended = seen.path("events").get(seen.path("events").size() - 1);
        assertThat(ended.path("kind").asText()).isEqualTo("TRIP_ENDED");
        assertThat(ended.path("boughtCount").asInt()).isEqualTo(1);
        assertThat(ended.path("itemsTotal").asInt()).isEqualTo(2);
        assertThat(seen.path("trips")).isEmpty();

        // Posle kraja javljanje stanja nema šta da menja.
        assertThat(status(put("/api/v1/accounts/household/trip"), dad, "{\"itemsTotal\":2}")).isEqualTo(404);
    }

    @Test
    void aPhoneAloneWritesNoEventsAndAStrangerSeesNothing() throws Exception {
        String alone = access(open());
        String stranger = access(open());
        String listId = createList(alone, "Sam");

        send(post("/api/v1/shopping-lists/" + listId + "/items"), alone,
                "{\"name\":\"Jaja\",\"rawInput\":\"jaja\"}", 201);
        assertThat(count("app.household_event", listId)).isZero();

        assertThat(status(post("/api/v1/shopping-lists/" + listId + "/trip"), stranger, "{}")).isEqualTo(404);
        assertThat(send(get("/api/v1/accounts/household"), stranger, null, 200).path("members")).hasSize(1);
        assertThat(live(stranger, 0L).path("events")).isEmpty();
    }

    @Test
    void aNameIsShortAndOptional() throws Exception {
        String me = access(open());

        assertThat(status(put("/api/v1/accounts/household/me"), me,
                "{\"name\":\"" + "x".repeat(25) + "\"}")).isEqualTo(400);
        JsonNode named = send(put("/api/v1/accounts/household/me"), me, "{\"name\":\"  Mama  \"}", 200);
        assertThat(named.path("members").get(0).path("name").asText()).isEqualTo("Mama");
        JsonNode cleared = send(put("/api/v1/accounts/household/me"), me, "{\"name\":\" \"}", 200);
        assertThat(cleared.path("members").get(0).path("name").isNull()).isTrue();
    }

    @Test
    void aRemovedItemIsToldWithItsName() throws Exception {
        String me = access(open());
        String dad = access(open());
        join(me, dad);
        String listId = createList(me, "Utorak");
        JsonNode eggs = send(post("/api/v1/shopping-lists/" + listId + "/items"), me,
                "{\"name\":\"Jaja\",\"rawInput\":\"jaja\"}", 201);
        long after = live(dad, null).path("latestEventId").asLong();

        assertThat(status(delete("/api/v1/shopping-lists/" + listId + "/items/" + eggs.path("id").asLong()), me))
                .isEqualTo(204);

        JsonNode removed = live(dad, after).path("events").get(0);
        assertThat(removed.path("kind").asText()).isEqualTo("ITEM_REMOVED");
        assertThat(removed.path("itemName").asText()).isEqualTo("Jaja");
    }

    @Test
    void oldEventsAndTripsAreForgotten() throws Exception {
        String me = access(open());
        String dad = access(open());
        join(me, dad);
        String listId = createList(me, "Staro");
        send(post("/api/v1/shopping-lists/" + listId + "/items"), me, "{\"name\":\"So\",\"rawInput\":\"so\"}", 201);
        send(post("/api/v1/shopping-lists/" + listId + "/trip"), dad, "{}", 201);
        jdbcClient.sql("""
                        UPDATE app.household_event SET created_at = NOW() - INTERVAL '4 days'
                         WHERE account_id = (SELECT account_id FROM app.shopping_list WHERE public_id = CAST(:list AS UUID))
                        """).param("list", listId).update();
        jdbcClient.sql("""
                        UPDATE app.shopping_trip SET heartbeat_at = NOW() - INTERVAL '4 days'
                         WHERE account_id = (SELECT account_id FROM app.shopping_list WHERE public_id = CAST(:list AS UUID))
                        """).param("list", listId).update();

        context.getBean(HouseholdCleanup.class).forgetOld();

        assertThat(count("app.household_event", listId)).isZero();
        assertThat(count("app.shopping_trip", listId)).isZero();
    }

    /** Rows of the account that owns the list; other tests share the database. */
    private long count(String table, String listId) {
        return jdbcClient.sql("""
                        SELECT COUNT(*) FROM %s
                        WHERE account_id = (SELECT account_id FROM app.shopping_list WHERE public_id = CAST(:list AS UUID))
                        """.formatted(table))
                .param("list", listId)
                .query(Long.class)
                .single();
    }

    private JsonNode open() throws Exception {
        MvcResult result = mvc.perform(post("/api/v1/sessions")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"deviceToken\":\"" + UUID.randomUUID() + "\",\"deviceName\":\"Test telefon\"}"))
                .andReturn();
        assertThat(result.getResponse().getStatus()).isEqualTo(200);
        return json(result);
    }

    private void join(String inviter, String joiner) throws Exception {
        String code = send(post("/api/v1/accounts/invite"), inviter, null, 200).path("code").asText();
        send(post("/api/v1/accounts/join"), joiner, "{\"code\":\"" + code + "\"}", 200);
    }

    private void rename(String token, String name) throws Exception {
        send(put("/api/v1/accounts/household/me"), token, "{\"name\":\"" + name + "\"}", 200);
    }

    private String createList(String token, String name) throws Exception {
        return send(post("/api/v1/shopping-lists"), token, "{\"name\":\"" + name + "\"}", 201)
                .path("publicId").asText();
    }

    private JsonNode live(String token, Long after) throws Exception {
        String path = "/api/v1/accounts/household/live" + (after == null ? "" : "?after=" + after);
        return send(get(path), token, null, 200);
    }

    private JsonNode send(MockHttpServletRequestBuilder request, String token, String body, int expected)
            throws Exception {
        MockHttpServletRequestBuilder authorized = request.header("Authorization", "Bearer " + token);
        if (body != null) {
            authorized = authorized.contentType(MediaType.APPLICATION_JSON).content(body);
        }
        MvcResult result = mvc.perform(authorized).andReturn();
        assertThat(result.getResponse().getStatus())
                .as(result.getResponse().getContentAsString())
                .isEqualTo(expected);
        String content = result.getResponse().getContentAsString();
        return content.isEmpty() ? null : JSON.readTree(content);
    }

    private int status(MockHttpServletRequestBuilder request, String token) throws Exception {
        return status(request, token, null);
    }

    private int status(MockHttpServletRequestBuilder request, String token, String body) throws Exception {
        MockHttpServletRequestBuilder authorized = request.header("Authorization", "Bearer " + token);
        if (body != null) {
            authorized = authorized.contentType(MediaType.APPLICATION_JSON).content(body);
        }
        return mvc.perform(authorized).andReturn().getResponse().getStatus();
    }

    private static String access(JsonNode session) {
        return session.path("accessToken").asText();
    }

    private static JsonNode json(MvcResult result) throws Exception {
        return JSON.readTree(result.getResponse().getContentAsString());
    }
}
