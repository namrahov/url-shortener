package az.urlshortener.dto.event;

import java.time.Instant;
import java.util.UUID;

/**
 * One redirect, as published to Kafka (JSON) and stored in ClickHouse.
 *
 * @param eventId unique per click; lets a redelivered event be recognised as the same click
 * @param country ISO 3166 alpha-2 code, or UNKNOWN
 * @param device  MOBILE, TABLET, DESKTOP, BOT or UNKNOWN
 */
public record ClickEvent(UUID eventId, String shortCode, Instant clickedAt, String country, String device) {
}
