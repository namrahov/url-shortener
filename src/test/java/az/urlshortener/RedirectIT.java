package az.urlshortener;

import az.urlshortener.dto.cache.CachedUrl;
import az.urlshortener.entity.UrlEntity;
import az.urlshortener.repository.UrlRepository;

import com.github.benmanes.caffeine.cache.AsyncCache;
import com.jayway.jsonpath.JsonPath;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.MediaType;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.head;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** Redirect through the real Caffeine, Redis and Cassandra (docker/docker-compose.yml must be up). */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
class RedirectIT {

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private UrlRepository urlRepository;

    @Autowired
    private StringRedisTemplate redis;

    @Autowired
    private AsyncCache<String, CachedUrl> urlLocalCache;

    private final List<String> codes = new ArrayList<>();

    @AfterEach
    void cleanUp() {
        codes.forEach(code -> {
            urlRepository.deleteByShortCode(code);
            redis.delete("url:" + code);
            urlLocalCache.synchronous().invalidate(code);
        });
    }

    @Test
    void redirectsWith302AndLocation() throws Exception {
        String code = create("{\"longUrl\": \"https://example.com/article?x=1\"}");

        mockMvc.perform(get("/" + code))
                .andExpect(status().isFound())
                .andExpect(header().string("Location", "https://example.com/article?x=1"))
                .andExpect(header().string("Cache-Control", "no-store"));
    }

    @Test
    void headIsAnsweredTheSameWay() throws Exception {
        String code = create("{\"longUrl\": \"https://example.com/head\"}");

        mockMvc.perform(head("/" + code))
                .andExpect(status().isFound())
                .andExpect(header().string("Location", "https://example.com/head"));
    }

    @Test
    void unknownCodeIs404() throws Exception {
        mockMvc.perform(get("/does-not-exist-" + shortRandom())).andExpect(status().isNotFound());
    }

    @Test
    void pathsThatCannotBeCodesNeverReachTheLookup() throws Exception {
        mockMvc.perform(get("/favicon.ico")).andExpect(status().isNotFound());
        assertThat(redis.hasKey("url:favicon.ico")).isFalse();
    }

    @Test
    void firstRedirectFillsRedisAndLaterOnesAreServedFromCache() throws Exception {
        String code = create("{\"longUrl\": \"https://example.com/cached\"}");
        redis.delete("url:" + code); // the create's short-lived fence entry: start from a cold cache

        mockMvc.perform(get("/" + code)).andExpect(status().isFound());
        assertThat(redis.opsForValue().get("url:" + code)).contains("https://example.com/cached");
        assertThat(redis.getExpire("url:" + code)).isGreaterThan(23 * 3600L);

        // Gone from Cassandra, still redirected: proof that Cassandra was not asked.
        urlRepository.deleteByShortCode(code);
        mockMvc.perform(get("/" + code))
                .andExpect(status().isFound())
                .andExpect(header().string("Location", "https://example.com/cached"));
    }

    @Test
    void redisIsUsedWhenTheLocalCacheIsCold() throws Exception {
        String code = create("{\"longUrl\": \"https://example.com/l2\"}");
        mockMvc.perform(get("/" + code)).andExpect(status().isFound());

        urlRepository.deleteByShortCode(code);
        urlLocalCache.synchronous().invalidate(code); // as on another instance

        mockMvc.perform(get("/" + code))
                .andExpect(status().isFound())
                .andExpect(header().string("Location", "https://example.com/l2"));
    }

    @Test
    void aliasLookedUpBeforeItExistedWorksRightAfterCreation() throws Exception {
        String alias = "soon-" + shortRandom();
        mockMvc.perform(get("/" + alias)).andExpect(status().isNotFound()); // cached as "does not exist"
        assertThat(redis.hasKey("url:" + alias)).isTrue();

        create("{\"longUrl\": \"https://example.com/promo\", \"customAlias\": \"" + alias + "\"}");

        mockMvc.perform(get("/" + alias))
                .andExpect(status().isFound())
                .andExpect(header().string("Location", "https://example.com/promo"));
    }

    @Test
    void expiredLinkIs404() throws Exception {
        String code = "expired-" + shortRandom();
        codes.add(code);
        // Written without a TTL so the row is still there: only the expires_at check can stop it.
        urlRepository.insert(new UrlEntity(code, "https://example.com/old", Instant.now().minusSeconds(3600),
                Instant.now().minusSeconds(1), null, 1L), false, null);

        mockMvc.perform(get("/" + code)).andExpect(status().isNotFound());
    }

    @Test
    void nonAsciiTargetIsPercentEncodedInLocation() throws Exception {
        String code = create("{\"longUrl\": \"https://example.com/xəbər\"}");

        mockMvc.perform(get("/" + code))
                .andExpect(status().isFound())
                .andExpect(header().string("Location", "https://example.com/x%C9%99b%C9%99r"));
    }

    private String create(String json) throws Exception {
        String body = mockMvc.perform(post("/api/v1/urls").contentType(MediaType.APPLICATION_JSON).content(json))
                .andExpect(status().isCreated())
                .andReturn().getResponse().getContentAsString();
        String code = JsonPath.read(body, "$.shortCode");
        codes.add(code);
        return code;
    }

    private static String shortRandom() {
        return UUID.randomUUID().toString().substring(0, 8);
    }
}
