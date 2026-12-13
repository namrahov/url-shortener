package az.urlshortener;

import az.urlshortener.dto.event.ClickEvent;
import az.urlshortener.repository.ClickRepository;
import az.urlshortener.repository.UrlRepository;

import com.jayway.jsonpath.JsonPath;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;

import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.BooleanSupplier;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** Redirect -> Kafka -> batch consumer -> ClickHouse -> stats, end to end (docker/docker-compose.yml must be up). */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
class AnalyticsIT {

    private static final String IPHONE = "Mozilla/5.0 (iPhone; CPU iPhone OS 18_0 like Mac OS X) Mobile/15E148";
    private static final String WINDOWS = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) Chrome/131.0 Safari/537.36";

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private UrlRepository urlRepository;

    @Autowired
    private ClickRepository clickRepository;

    private final UUID owner = UUID.randomUUID();
    private final List<String> codes = new ArrayList<>();

    @AfterEach
    void cleanUp() {
        codes.forEach(urlRepository::deleteByShortCode);
    }

    @Test
    void redirectsShowUpInStatsByCountryDeviceAndDay() throws Exception {
        String code = create();

        for (int i = 0; i < 3; i++) {
            click(code, IPHONE, "AZ");
        }
        click(code, WINDOWS, "TR");
        click(code, "Slackbot-LinkExpanding 1.0", null);

        String stats = awaitStats(code, 5);
        assertThat((Integer) JsonPath.read(stats, "$.totalClicks")).isEqualTo(5);
        Map<String, Integer> byCountry = JsonPath.read(stats, "$.byCountry");
        assertThat(byCountry).containsEntry("AZ", 3).containsEntry("TR", 1).containsEntry("UNKNOWN", 1);
        assertThat(byCountry.keySet()).containsExactly("AZ", "TR", "UNKNOWN"); // most clicks first
        assertThat((Map<String, Integer>) JsonPath.read(stats, "$.byDevice"))
                .containsEntry("MOBILE", 3).containsEntry("DESKTOP", 1).containsEntry("BOT", 1);
        assertThat((Map<String, Integer>) JsonPath.read(stats, "$.byDay"))
                .containsEntry(LocalDate.now(ZoneOffset.UTC).toString(), 5);
    }

    @Test
    void notFoundRedirectsAreNotClicks() throws Exception {
        String code = create();
        mockMvc.perform(get("/no-such-" + code)).andExpect(status().isNotFound());
        click(code, IPHONE, "AZ");

        awaitStats(code, 1);
        Thread.sleep(1_500); // a stray event would arrive within the next consumer batch
        assertThat(clickRepository.eventIds(code)).hasSize(1);
    }

    @Test
    void redeliveredEventsAreCountedOnce() throws Exception {
        String code = create();
        List<ClickEvent> batch = List.of(
                new ClickEvent(UUID.randomUUID(), code, Instant.now(), "AZ", "MOBILE"),
                new ClickEvent(UUID.randomUUID(), code, Instant.now(), "AZ", "MOBILE"));

        // As after a consumer crash between the insert and the offset commit: the same batch arrives again.
        clickRepository.insertBatch(batch);
        clickRepository.insertBatch(batch);

        assertThat(clickRepository.eventIds(code)).hasSize(4); // both copies are on disk until a merge
        // Exact: clicks FINAL counts each event once.
        assertThat((Integer) JsonPath.read(statsOf(code, true), "$.totalClicks")).isEqualTo(2);
        // Summary: the materialized view saw both inserts — the accepted, documented overcount.
        assertThat((Integer) JsonPath.read(statsOf(code, false), "$.totalClicks")).isEqualTo(4);
    }

    @Test
    void summaryAndExactAgreeWithoutRedelivery() throws Exception {
        String code = create();
        for (int i = 0; i < 3; i++) {
            click(code, IPHONE, "AZ");
        }
        click(code, WINDOWS, "TR");

        String summary = awaitStats(code, 4);
        String exact = statsOf(code, true);

        assertThat((Boolean) JsonPath.read(summary, "$.exact")).isFalse();
        assertThat((Boolean) JsonPath.read(exact, "$.exact")).isTrue();
        for (String field : List.of("$.totalClicks", "$.byDay", "$.byCountry", "$.byDevice")) {
            assertThat((Object) JsonPath.read(summary, field)).as(field).isEqualTo(JsonPath.read(exact, field));
        }
    }

    @Test
    void statsAreForTheOwnerOnly() throws Exception {
        String code = create();

        mockMvc.perform(get("/api/v1/urls/" + code + "/stats").header("X-User-Id", UUID.randomUUID()))
                .andExpect(status().isForbidden());
        mockMvc.perform(get("/api/v1/urls/missing-x/stats").header("X-User-Id", owner))
                .andExpect(status().isNotFound());
    }

    // --- helpers ---

    private String create() throws Exception {
        String body = mockMvc.perform(post("/api/v1/urls").header("X-User-Id", owner)
                        .contentType(MediaType.APPLICATION_JSON).content("{\"longUrl\": \"https://example.com/a\"}"))
                .andExpect(status().isCreated())
                .andReturn().getResponse().getContentAsString();
        String code = JsonPath.read(body, "$.shortCode");
        codes.add(code);
        return code;
    }

    private void click(String code, String userAgent, String country) throws Exception {
        var request = get("/" + code).header("User-Agent", userAgent);
        if (country != null) {
            request.header("CF-IPCountry", country);
        }
        mockMvc.perform(request).andExpect(status().isFound());
    }

    private String statsOf(String code) throws Exception {
        return statsOf(code, false);
    }

    private String statsOf(String code, boolean exact) throws Exception {
        return mockMvc.perform(get("/api/v1/urls/" + code + "/stats").header("X-User-Id", owner)
                        .param("exact", String.valueOf(exact)))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
    }

    /** The pipeline is asynchronous: wait until the expected number of clicks has arrived in ClickHouse. */
    private String awaitStats(String code, int expectedClicks) throws Exception {
        String[] last = new String[1];
        await(() -> {
            try {
                last[0] = statsOf(code);
                return ((Integer) JsonPath.read(last[0], "$.totalClicks")) >= expectedClicks;
            } catch (Exception e) {
                throw new RuntimeException(e);
            }
        });
        return last[0];
    }

    private static void await(BooleanSupplier condition) throws InterruptedException {
        long deadline = System.nanoTime() + 20_000_000_000L;
        while (!condition.getAsBoolean()) {
            assertThat(System.nanoTime()).as("condition not met within 20 s").isLessThan(deadline);
            Thread.sleep(200);
        }
    }
}
