package az.urlshortener.dto.response;

import java.util.Map;

/**
 * Clicks of one link over the last {@code days} days.
 *
 * @param byDay     ISO date -> clicks, oldest first; days without clicks are absent
 * @param byCountry ISO country code (or UNKNOWN) -> clicks, most first
 * @param byDevice  MOBILE / TABLET / DESKTOP / BOT / UNKNOWN -> clicks, most first
 */
public record ClickStatsResponse(String shortCode, int days, long totalClicks, Map<String, Long> byDay,
                                 Map<String, Long> byCountry, Map<String, Long> byDevice) {
}
