package az.urlshortener.repository;

import az.urlshortener.config.ClickHouseProperties;
import az.urlshortener.dto.event.ClickEvent;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.springframework.http.HttpHeaders;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.stereotype.Repository;
import org.springframework.web.client.RestClient;
import org.springframework.web.util.UriBuilder;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * The {@code clicks} table in ClickHouse, over its HTTP interface: an INSERT is a POST whose body is the rows, a
 * SELECT is a POST whose body is the query. Values are passed as query parameters ({@code {code:String}}), never
 * concatenated into SQL.
 */
@Repository
public class ClickRepository {

    private static final String INSERT =
            "INSERT INTO clicks (event_id, short_code, clicked_at, country, device) FORMAT JSONEachRow";

    private final RestClient http;
    private final JsonMapper json;
    private final String database;

    public ClickRepository(ClickHouseProperties properties, JsonMapper json) {
        var requestFactory = new SimpleClientHttpRequestFactory();
        requestFactory.setConnectTimeout(Duration.ofSeconds(2));
        requestFactory.setReadTimeout(Duration.ofSeconds(30));
        String credentials = properties.user() + ":" + (properties.password() == null ? "" : properties.password());
        this.http = RestClient.builder()
                .baseUrl(properties.url().toString())
                .requestFactory(requestFactory)
                .defaultHeader(HttpHeaders.AUTHORIZATION,
                        "Basic " + Base64.getEncoder().encodeToString(credentials.getBytes(StandardCharsets.UTF_8)))
                .build();
        this.json = json;
        this.database = properties.database();
    }

    /**
     * One INSERT for the whole batch: ClickHouse writes each INSERT as a new data part on disk, so thousands of
     * single-row inserts per second would drown it in tiny parts; one insert of 5000 rows is one part.
     *
     * @throws org.springframework.web.client.RestClientException if ClickHouse rejected or did not answer; nothing
     *                                                            may be assumed written then
     */
    public void insertBatch(Collection<ClickEvent> events) {
        if (events.isEmpty()) {
            return;
        }
        StringBuilder body = new StringBuilder(events.size() * 160);
        for (ClickEvent e : events) {
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("event_id", e.eventId().toString());
            row.put("short_code", e.shortCode());
            row.put("clicked_at", e.clickedAt().toString()); // ISO-8601, parsed with best_effort below
            row.put("country", e.country());
            row.put("device", e.device());
            body.append(json.writeValueAsString(row)).append('\n');
        }
        http.post()
                .uri(b -> base(b).queryParam("query", INSERT)
                        .queryParam("date_time_input_format", "best_effort")
                        .build())
                .body(body.toString())
                .retrieve()
                .toBodilessEntity();
    }

    /**
     * Clicks of one link in the last {@code days} days, grouped by {@code dimension}.
     *
     * <p>FINAL merges duplicate rows (redelivered events) at query time, so counts are exact even before the
     * background merge has removed them. It costs extra work, but only within one link's range of the sorting key.
     *
     * @param dimension one of {@code toDate(clicked_at)}, {@code country}, {@code device} (fixed strings, not input)
     * @return key -> clicks, largest first (by day: oldest day first)
     */
    public Map<String, Long> countBy(String shortCode, int days, Dimension dimension) {
        String sql = "SELECT toString(" + dimension.expression + ") AS k, count() AS c FROM clicks FINAL"
                + " WHERE short_code = {code:String} AND clicked_at >= now64(3) - toIntervalDay({days:UInt32})"
                + " GROUP BY k ORDER BY " + dimension.orderBy + " FORMAT JSON";
        String response = http.post()
                .uri(b -> base(b).queryParam("param_code", shortCode)
                        .queryParam("param_days", days)
                        // UInt64 as JSON numbers, not strings
                        .queryParam("output_format_json_quote_64bit_integers", 0)
                        .build())
                .body(sql)
                .retrieve()
                .body(String.class);

        Map<String, Long> result = new LinkedHashMap<>();
        for (JsonNode row : json.readTree(response).get("data")) {
            result.put(row.get("k").asString(), row.get("c").asLong());
        }
        return result;
    }

    /** Raw rows of one link, duplicates included (tests). */
    public List<String> eventIds(String shortCode) {
        String response = http.post()
                .uri(b -> base(b).queryParam("param_code", shortCode).build())
                .body("SELECT toString(event_id) AS id FROM clicks WHERE short_code = {code:String} FORMAT JSON")
                .retrieve()
                .body(String.class);
        List<String> ids = new ArrayList<>();
        json.readTree(response).get("data").forEach(row -> ids.add(row.get("id").asString()));
        return ids;
    }

    private UriBuilder base(UriBuilder builder) {
        return builder.path("/").queryParam("database", database);
    }

    public enum Dimension {
        DAY("toDate(clicked_at)", "k ASC"),
        COUNTRY("country", "c DESC, k ASC"),
        DEVICE("device", "c DESC, k ASC");

        private final String expression;
        private final String orderBy;

        Dimension(String expression, String orderBy) {
            this.expression = expression;
            this.orderBy = orderBy;
        }
    }
}
