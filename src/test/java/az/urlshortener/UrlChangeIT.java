package az.urlshortener;

import az.urlshortener.dto.cache.CachedUrl;
import az.urlshortener.repository.UrlRepository;
import az.urlshortener.service.CacheInvalidationService;

import com.github.benmanes.caffeine.cache.AsyncCache;
import com.jayway.jsonpath.JsonPath;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.data.cassandra.core.CassandraOperations;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.MediaType;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.BooleanSupplier;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** Update/delete and cache invalidation against real Cassandra, Redis and Pub/Sub. */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
class UrlChangeIT {

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private UrlRepository urlRepository;

    @Autowired
    private CassandraOperations cassandra;

    @Autowired
    private StringRedisTemplate redis;

    @Autowired
    private AsyncCache<String, CachedUrl> urlLocalCache;

    @Autowired
    private CacheInvalidationService invalidation;

    private final UUID owner = UUID.randomUUID();
    private final List<String> codes = Collections.synchronizedList(new ArrayList<>());

    @AfterEach
    void cleanUp() {
        codes.forEach(code -> {
            urlRepository.deleteByShortCode(code);
            redis.delete("url:" + code);
        });
    }

    // --- update ---

    @Test
    void ownerUpdatesTargetAndRedirectFollowsAtOnce() throws Exception {
        awaitL1Trusted();
        String code = create(owner, "{\"longUrl\": \"https://old.example\"}");
        redirect(code).andExpect(header().string("Location", "https://old.example")); // now in L1 and Redis

        mockMvc.perform(patch("/api/v1/urls/" + code).header("X-User-Id", owner)
                        .contentType(MediaType.APPLICATION_JSON).content("{\"longUrl\": \"https://new.example\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.longUrl").value("https://new.example"));

        redirect(code).andExpect(header().string("Location", "https://new.example"));
        assertThat(redis.opsForValue().get("url:" + code)).contains("https://new.example");
    }

    @Test
    void updateKeepsTheVersionAndTheUserListInLine() throws Exception {
        String code = create(owner, "{\"longUrl\": \"https://old.example\"}");
        long before = versionOf(code);

        update(owner, code, "https://new.example").andExpect(status().isOk());

        assertThat(versionOf(code)).isGreaterThan(before);
        String list = mockMvc.perform(get("/api/v1/urls").header("X-User-Id", owner))
                .andReturn().getResponse().getContentAsString();
        assertThat((List<String>) JsonPath.read(list, "$.items[*].longUrl")).containsExactly("https://new.example");
    }

    @Test
    void updateOfAnExpiringLinkKeepsItExpiring() throws Exception {
        Instant expiresAt = Instant.now().plus(2, ChronoUnit.HOURS);
        String code = create(owner, "{\"longUrl\": \"https://old.example\", \"expiresAt\": \"" + expiresAt + "\"}");

        update(owner, code, "https://new.example").andExpect(status().isOk());

        // Without USING TTL on the UPDATE, long_url would now live forever while the rest of the row expires.
        Integer ttl = cassandra.getCqlOperations()
                .queryForObject("SELECT TTL(long_url) FROM urls WHERE short_code = ?", Integer.class, code);
        assertThat(ttl).isBetween(7_100, 7_201);
    }

    @Test
    void onlyTheOwnerMayChangeALink() throws Exception {
        String code = create(owner, "{\"longUrl\": \"https://example.com\"}");
        String anonymous = create(null, "{\"longUrl\": \"https://example.com\"}");

        update(UUID.randomUUID(), code, "https://evil.example").andExpect(status().isForbidden());
        update(owner, anonymous, "https://evil.example").andExpect(status().isForbidden());
        mockMvc.perform(delete("/api/v1/urls/" + code).header("X-User-Id", UUID.randomUUID()))
                .andExpect(status().isForbidden());
        update(owner, "missing-" + shortRandom(), "https://example.com").andExpect(status().isNotFound());
        update(owner, code, "javascript:alert(1)").andExpect(status().isBadRequest());

        redirect(code).andExpect(header().string("Location", "https://example.com"));
    }

    @Test
    void concurrentUpdatesNeverOverwriteEachOtherSilently() throws Exception {
        String code = create(owner, "{\"longUrl\": \"https://example.com/0\"}");
        int threads = 8;
        CountDownLatch start = new CountDownLatch(1);
        Map<String, Integer> statusByTarget = new ConcurrentHashMap<>();

        try (ExecutorService pool = Executors.newFixedThreadPool(threads)) {
            List<CompletableFuture<Void>> futures = new ArrayList<>();
            for (int i = 1; i <= threads; i++) {
                String target = "https://example.com/" + i;
                futures.add(CompletableFuture.runAsync(() -> {
                    try {
                        start.await();
                        statusByTarget.put(target, update(owner, code, target).andReturn().getResponse().getStatus());
                    } catch (Exception e) {
                        throw new RuntimeException(e);
                    }
                }, pool));
            }
            start.countDown();
            CompletableFuture.allOf(futures.toArray(CompletableFuture[]::new)).join();
        }

        assertThat(statusByTarget.values()).containsOnly(200, 409).contains(200);
        // Whatever won last is what Cassandra and the redirect agree on.
        String stored = urlRepository.findByShortCode(code).orElseThrow().longUrl();
        assertThat(statusByTarget.get(stored)).isEqualTo(200);
        redirect(code).andExpect(header().string("Location", stored));
    }

    // --- delete ---

    @Test
    void deletedLinkStopsRedirectingAtOnce() throws Exception {
        awaitL1Trusted();
        String code = create(owner, "{\"longUrl\": \"https://example.com/gone\"}");
        redirect(code).andExpect(status().isFound()); // cached

        mockMvc.perform(delete("/api/v1/urls/" + code).header("X-User-Id", owner))
                .andExpect(status().isNoContent());

        mockMvc.perform(get("/" + code)).andExpect(status().isNotFound());
        assertThat(urlRepository.findByShortCode(code)).isEmpty();
        String list = mockMvc.perform(get("/api/v1/urls").header("X-User-Id", owner))
                .andReturn().getResponse().getContentAsString();
        assertThat((List<?>) JsonPath.read(list, "$.items")).isEmpty();
        mockMvc.perform(delete("/api/v1/urls/" + code).header("X-User-Id", owner))
                .andExpect(status().isNotFound());
    }

    @Test
    void deletedAliasCanBeClaimedAgainAndRedirectsAtOnce() throws Exception {
        String alias = "again-" + shortRandom();
        create(owner, "{\"longUrl\": \"https://first.example\", \"customAlias\": \"" + alias + "\"}");
        mockMvc.perform(delete("/api/v1/urls/" + alias).header("X-User-Id", owner)).andExpect(status().isNoContent());
        Thread.sleep(5); // a later millisecond: the new version outranks the "deleted" marker

        create(owner, "{\"longUrl\": \"https://second.example\", \"customAlias\": \"" + alias + "\"}");

        redirect(alias).andExpect(header().string("Location", "https://second.example"));
    }

    // --- broadcast ---

    @Test
    void anotherInstancesInvalidationReachesThisInstancesL1() throws Exception {
        awaitL1Trusted();
        String code = "l1-" + shortRandom();
        urlLocalCache.put(code, CompletableFuture.completedFuture(new CachedUrl("https://stale.example", null, 1)));

        // What another instance publishes after changing this code.
        redis.convertAndSend(CacheInvalidationService.CHANNEL, code);

        await(() -> urlLocalCache.getIfPresent(code) == null);
    }

    // --- helpers ---

    private String create(UUID user, String json) throws Exception {
        var request = post("/api/v1/urls").contentType(MediaType.APPLICATION_JSON).content(json);
        if (user != null) {
            request.header("X-User-Id", user);
        }
        String body = mockMvc.perform(request).andExpect(status().isCreated())
                .andReturn().getResponse().getContentAsString();
        String code = JsonPath.read(body, "$.shortCode");
        codes.add(code);
        return code;
    }

    private ResultActions update(UUID user, String code, String longUrl) throws Exception {
        return mockMvc.perform(patch("/api/v1/urls/" + code).header("X-User-Id", user)
                .contentType(MediaType.APPLICATION_JSON).content("{\"longUrl\": \"" + longUrl + "\"}"));
    }

    private ResultActions redirect(String code) throws Exception {
        return mockMvc.perform(get("/" + code)).andExpect(status().isFound());
    }

    private long versionOf(String code) {
        return urlRepository.findByShortCode(code).orElseThrow().versionOrZero();
    }

    /** L1 is only used once this instance's Pub/Sub subscription has proven itself with a heartbeat. */
    private void awaitL1Trusted() throws InterruptedException {
        await(invalidation::isLocalCacheTrusted);
    }

    private static void await(BooleanSupplier condition) throws InterruptedException {
        long deadline = System.nanoTime() + 5_000_000_000L;
        while (!condition.getAsBoolean()) {
            assertThat(System.nanoTime()).as("condition not met within 5 s").isLessThan(deadline);
            Thread.sleep(50);
        }
    }

    private static String shortRandom() {
        return UUID.randomUUID().toString().substring(0, 8);
    }
}
