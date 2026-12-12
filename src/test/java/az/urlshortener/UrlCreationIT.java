package az.urlshortener;

import az.urlshortener.entity.UrlEntity;
import az.urlshortener.repository.UrlRepository;
import az.urlshortener.util.Base62;
import az.urlshortener.util.SnowflakeIdGenerator;
import az.urlshortener.util.WorkerIdLeaseService;

import com.jayway.jsonpath.JsonPath;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.data.cassandra.core.CassandraOperations;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** Full stack against the url_shortener_test keyspace and Redis (docker/docker-compose.yml must be up). */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
class UrlCreationIT {

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private UrlRepository urlRepository;

    @Autowired
    private CassandraOperations cassandra;

    @Autowired
    private WorkerIdLeaseService leaseService;

    private final List<String> createdCodes = Collections.synchronizedList(new ArrayList<>());

    @AfterEach
    void cleanUp() {
        createdCodes.forEach(urlRepository::deleteByShortCode);
    }

    // --- 1-2: generated codes ---

    @Test
    void createsShortUrlAndPersistsMapping() throws Exception {
        String body = create("{\"longUrl\": \"https://example.com/article\"}")
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.longUrl").value("https://example.com/article"))
                .andExpect(jsonPath("$.expiresAt").isEmpty())
                .andReturn().getResponse().getContentAsString();

        String code = remember(body);
        assertThat((String) JsonPath.read(body, "$.shortUrl")).isEqualTo("http://localhost:8081/" + code);

        // The code is the Snowflake id in Base62, made with this instance's leased worker id.
        long id = Base62.decode(code);
        assertThat(SnowflakeIdGenerator.workerIdOf(id)).isEqualTo(leaseService.workerId());

        UrlEntity row = urlRepository.findByShortCode(code).orElseThrow();
        assertThat(row.longUrl()).isEqualTo("https://example.com/article");
        assertThat(row.createdAt().toEpochMilli()).isEqualTo(SnowflakeIdGenerator.timestampOf(id));
        assertThat(row.expiresAt()).isNull();
        assertThat(ttlOf(code)).isNull();
    }

    @Test
    void sameLongUrlTwiceGetsTwoDifferentCodes() throws Exception {
        String first = remember(createOk("{\"longUrl\": \"https://example.com/same\"}"));
        String second = remember(createOk("{\"longUrl\": \"https://example.com/same\"}"));

        assertThat(first).isNotEqualTo(second);
    }

    @Test
    void locationHeaderIsTheShortUrl() throws Exception {
        MockHttpServletResponse response = create("{\"longUrl\": \"https://example.com/loc\"}")
                .andExpect(status().isCreated())
                .andReturn().getResponse();
        String code = remember(response.getContentAsString());

        assertThat(response.getHeader("Location")).isEqualTo("http://localhost:8081/" + code);
    }

    @Test
    void invalidUrlIsRejected() throws Exception {
        create("{\"longUrl\": \"javascript:alert(1)\"}").andExpect(status().isBadRequest());
        create("{\"longUrl\": \"\"}").andExpect(status().isBadRequest());
    }

    // --- 4: custom alias ---

    @Test
    void customAliasIsUsedAsTheShortCode() throws Exception {
        String alias = "promo-" + shortRandom();

        String body = createOk("{\"longUrl\": \"https://example.com/promo\", \"customAlias\": \"" + alias + "\"}");

        assertThat(remember(body)).isEqualTo(alias);
        assertThat(urlRepository.findByShortCode(alias)).map(UrlEntity::longUrl).contains("https://example.com/promo");
    }

    @Test
    void takenAliasIsAConflictAndTheFirstMappingStays() throws Exception {
        String alias = "taken-" + shortRandom();
        remember(createOk("{\"longUrl\": \"https://example.com/first\", \"customAlias\": \"" + alias + "\"}"));

        create("{\"longUrl\": \"https://example.com/second\", \"customAlias\": \"" + alias + "\"}")
                .andExpect(status().isConflict());

        assertThat(urlRepository.findByShortCode(alias)).map(UrlEntity::longUrl).contains("https://example.com/first");
    }

    @Test
    void concurrentRequestsForOneAliasHaveExactlyOneWinner() throws Exception {
        String alias = "race-" + shortRandom();
        int threads = 8;
        CountDownLatch start = new CountDownLatch(1);
        List<Callable<Integer>> calls = new ArrayList<>();
        for (int i = 0; i < threads; i++) {
            String longUrl = "https://example.com/race/" + i;
            calls.add(() -> {
                start.await();
                return create("{\"longUrl\": \"" + longUrl + "\", \"customAlias\": \"" + alias + "\"}")
                        .andReturn().getResponse().getStatus();
            });
        }

        List<Integer> statuses = new ArrayList<>();
        try (ExecutorService pool = Executors.newFixedThreadPool(threads)) {
            List<Future<Integer>> futures = calls.stream().map(pool::submit).toList();
            start.countDown();
            for (Future<Integer> f : futures) {
                statuses.add(f.get());
            }
        }
        createdCodes.add(alias);

        assertThat(statuses).containsOnly(201, 409);
        assertThat(statuses).filteredOn(s -> s == 201).hasSize(1);
    }

    @Test
    void reservedOrMalformedAliasesAreRejected() throws Exception {
        create("{\"longUrl\": \"https://example.com\", \"customAlias\": \"abcdefghij\"}") // generated-code shape
                .andExpect(status().isBadRequest());
        create("{\"longUrl\": \"https://example.com\", \"customAlias\": \"api\"}")
                .andExpect(status().isBadRequest());
        create("{\"longUrl\": \"https://example.com\", \"customAlias\": \"has space\"}")
                .andExpect(status().isBadRequest());
        create("{\"longUrl\": \"https://example.com\", \"customAlias\": \"ab\"}")
                .andExpect(status().isBadRequest());
    }

    // --- 4: expiry ---

    @Test
    void expiringLinkIsStoredWithACassandraTtl() throws Exception {
        Instant expiresAt = Instant.now().plus(2, ChronoUnit.HOURS).truncatedTo(ChronoUnit.MILLIS);

        String body = createOk("{\"longUrl\": \"https://example.com/exp\", \"expiresAt\": \"" + expiresAt + "\"}");
        String code = remember(body);

        assertThat(Instant.parse(JsonPath.read(body, "$.expiresAt"))).isEqualTo(expiresAt);
        assertThat(urlRepository.findByShortCode(code).orElseThrow().expiresAt()).isEqualTo(expiresAt);
        // Cassandra removes the row by itself when the TTL runs out.
        assertThat(ttlOf(code)).isBetween(7_190, 7_201);
    }

    @Test
    void expiryInThePastOrTooFarIsRejected() throws Exception {
        create("{\"longUrl\": \"https://example.com\", \"expiresAt\": \"2020-01-01T00:00:00Z\"}")
                .andExpect(status().isBadRequest());
        create("{\"longUrl\": \"https://example.com\", \"expiresAt\": \"2099-01-01T00:00:00Z\"}")
                .andExpect(status().isBadRequest());
    }

    // --- 4: urls_by_user ---

    @Test
    void userLinksAreListedNewestFirstWithCursorPaging() throws Exception {
        UUID user = UUID.randomUUID();
        List<String> codes = new ArrayList<>();
        for (int i = 0; i < 3; i++) {
            codes.add(remember(createAs(user, "{\"longUrl\": \"https://example.com/u/" + i + "\"}")));
        }
        remember(createOk("{\"longUrl\": \"https://example.com/anonymous\"}")); // not in anyone's list

        String page1 = mockMvc.perform(get("/api/v1/urls").header("X-User-Id", user).param("limit", "2"))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        List<String> firstCodes = JsonPath.read(page1, "$.items[*].shortCode");
        String cursor = JsonPath.read(page1, "$.nextCursor");

        String page2 = mockMvc.perform(get("/api/v1/urls").header("X-User-Id", user)
                        .param("limit", "2").param("cursor", cursor))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        List<String> secondCodes = JsonPath.read(page2, "$.items[*].shortCode");

        assertThat(firstCodes).containsExactly(codes.get(2), codes.get(1));
        assertThat(secondCodes).containsExactly(codes.get(0));
        assertThat((String) JsonPath.read(page2, "$.nextCursor")).isNull();
    }

    @Test
    void listingRequiresTheUserHeader() throws Exception {
        mockMvc.perform(get("/api/v1/urls")).andExpect(status().isBadRequest());
        mockMvc.perform(get("/api/v1/urls").header("X-User-Id", "not-a-uuid")).andExpect(status().isBadRequest());
    }

    // --- helpers ---

    private org.springframework.test.web.servlet.ResultActions create(String json) throws Exception {
        return mockMvc.perform(post("/api/v1/urls").contentType(MediaType.APPLICATION_JSON).content(json));
    }

    private String createOk(String json) throws Exception {
        return create(json).andExpect(status().isCreated()).andReturn().getResponse().getContentAsString();
    }

    private String createAs(UUID user, String json) throws Exception {
        return mockMvc.perform(post("/api/v1/urls").header("X-User-Id", user)
                        .contentType(MediaType.APPLICATION_JSON).content(json))
                .andExpect(status().isCreated())
                .andReturn().getResponse().getContentAsString();
    }

    private String remember(String responseBody) {
        String code = JsonPath.read(responseBody, "$.shortCode");
        createdCodes.add(code);
        return code;
    }

    private Integer ttlOf(String code) {
        return cassandra.getCqlOperations()
                .queryForObject("SELECT TTL(long_url) FROM urls WHERE short_code = ?", Integer.class, code);
    }

    private static String shortRandom() {
        return UUID.randomUUID().toString().substring(0, 8);
    }
}
