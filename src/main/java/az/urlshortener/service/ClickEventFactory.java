package az.urlshortener.service;

import az.urlshortener.dto.event.ClickEvent;

import java.time.Clock;
import java.util.Locale;
import java.util.UUID;
import java.util.regex.Pattern;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

/**
 * Turns a redirect request into a {@link ClickEvent}. Cheap on purpose (no lookups): it runs on every redirect.
 *
 * <ul>
 *   <li>Country: from the {@code CF-IPCountry} header a CDN such as Cloudflare adds. Without a CDN in front, a GeoIP
 *       database lookup on the client IP would go here.</li>
 *   <li>Device: a rough User-Agent classification. Link-preview fetchers (Slack, WhatsApp, Telegram, ...) and
 *       scripts are BOT, so dashboards can leave them out.</li>
 * </ul>
 */
@Component
public class ClickEventFactory {

    public static final String UNKNOWN = "UNKNOWN";

    private static final Pattern COUNTRY = Pattern.compile("[A-Za-z]{2}");
    private static final Pattern BOT = Pattern.compile(
            "bot|crawl|spider|slurp|preview|facebookexternalhit|whatsapp|curl|wget|python|okhttp|httpclient|java/",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern TABLET = Pattern.compile("ipad|tablet", Pattern.CASE_INSENSITIVE);
    private static final Pattern MOBILE = Pattern.compile("mobi|iphone|android", Pattern.CASE_INSENSITIVE);

    private final Clock clock;

    @Autowired
    public ClickEventFactory() {
        this(Clock.systemUTC());
    }

    ClickEventFactory(Clock clock) {
        this.clock = clock;
    }

    public ClickEvent create(String shortCode, String userAgent, String countryHeader) {
        return new ClickEvent(UUID.randomUUID(), shortCode, clock.instant(), country(countryHeader), device(userAgent));
    }

    static String country(String header) {
        if (header == null || !COUNTRY.matcher(header).matches()) {
            return UNKNOWN;
        }
        String code = header.toUpperCase(Locale.ROOT);
        return code.equals("XX") ? UNKNOWN : code; // Cloudflare's "no country"
    }

    static String device(String userAgent) {
        if (userAgent == null || userAgent.isBlank()) {
            return UNKNOWN;
        }
        if (BOT.matcher(userAgent).find()) {
            return "BOT";
        }
        if (TABLET.matcher(userAgent).find()) {
            return "TABLET";
        }
        if (MOBILE.matcher(userAgent).find()) {
            return "MOBILE";
        }
        return "DESKTOP";
    }
}
