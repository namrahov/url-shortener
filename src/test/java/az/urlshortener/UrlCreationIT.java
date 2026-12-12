package az.urlshortener;

import az.urlshortener.entity.UrlEntity;
import az.urlshortener.repository.UrlRepository;
import az.urlshortener.util.Base62;
import az.urlshortener.util.SnowflakeIdGenerator;

import com.jayway.jsonpath.JsonPath;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;

import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** Full stack against the url_shortener_test keyspace (docker/docker-compose.yml must be up). */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
class UrlCreationIT {

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private UrlRepository urlRepository;

    private final List<String> createdCodes = new ArrayList<>();

    @AfterEach
    void cleanUp() {
        urlRepository.deleteAllById(createdCodes);
    }

    @Test
    void createsShortUrlAndPersistsMapping() throws Exception {
        String body = mockMvc.perform(post("/api/v1/urls")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"longUrl": "https://example.com/article"}
                                """))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.longUrl").value("https://example.com/article"))
                .andReturn().getResponse().getContentAsString();

        String code = JsonPath.read(body, "$.shortCode");
        createdCodes.add(code);
        assertThat((String) JsonPath.read(body, "$.shortUrl")).isEqualTo("http://localhost:8081/" + code);

        // The code is just the Snowflake id in Base62.
        long id = Base62.decode(code);
        assertThat(SnowflakeIdGenerator.workerIdOf(id)).isZero();

        UrlEntity row = urlRepository.findById(code).orElseThrow();
        assertThat(row.longUrl()).isEqualTo("https://example.com/article");
        assertThat(row.createdAt().toEpochMilli()).isEqualTo(SnowflakeIdGenerator.timestampOf(id));
        assertThat(row.expiresAt()).isNull();
    }

    @Test
    void sameLongUrlTwiceGetsTwoDifferentCodes() throws Exception {
        String first = createAndGetCode("https://example.com/same");
        String second = createAndGetCode("https://example.com/same");

        assertThat(first).isNotEqualTo(second);
    }

    @Test
    void locationHeaderIsTheShortUrl() throws Exception {
        var response = mockMvc.perform(post("/api/v1/urls")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"longUrl\": \"https://example.com/loc\"}"))
                .andExpect(status().isCreated())
                .andReturn().getResponse();
        String code = JsonPath.read(response.getContentAsString(), "$.shortCode");
        createdCodes.add(code);

        assertThat(response.getHeader("Location")).isEqualTo("http://localhost:8081/" + code);
    }

    @Test
    void invalidUrlIsRejectedAsProblemDetail() throws Exception {
        mockMvc.perform(post("/api/v1/urls")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"longUrl\": \"javascript:alert(1)\"}"))
                .andExpect(status().isBadRequest());

        mockMvc.perform(post("/api/v1/urls")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"longUrl\": \"\"}"))
                .andExpect(status().isBadRequest());
    }

    private String createAndGetCode(String longUrl) throws Exception {
        String body = mockMvc.perform(post("/api/v1/urls")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"longUrl\": \"" + longUrl + "\"}"))
                .andExpect(status().isCreated())
                .andReturn().getResponse().getContentAsString();
        String code = JsonPath.read(body, "$.shortCode");
        createdCodes.add(code);
        return code;
    }
}
