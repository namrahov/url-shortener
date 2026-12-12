package az.urlshortener.service;

import az.urlshortener.config.UrlShortenerProperties;
import az.urlshortener.exception.InvalidLongUrlException;

import java.net.URI;
import java.net.URISyntaxException;
import java.util.Locale;
import java.util.Set;

import org.springframework.stereotype.Component;

/**
 * Redirect target policy: whatever we store here, browsers will later be sent to.
 * <ul>
 *   <li>Only absolute {@code http}/{@code https} URLs with a host: no {@code javascript:}, {@code data:}, {@code file:}.</li>
 *   <li>Not one of our own short links: those would chain redirects or loop.</li>
 * </ul>
 * Phishing/malware checks (blocklists, safe-browsing lookups) would also go here.
 */
@Component
public class LongUrlValidator {

    private static final Set<String> ALLOWED_SCHEMES = Set.of("http", "https");

    private final String ownHost;

    public LongUrlValidator(UrlShortenerProperties properties) {
        this.ownHost = properties.baseUrl().getHost().toLowerCase(Locale.ROOT);
    }

    /** @return the URL to store (trimmed) */
    public String validate(String raw) {
        String url = raw.strip();

        URI uri;
        try {
            uri = new URI(url);
        } catch (URISyntaxException e) {
            throw new InvalidLongUrlException("longUrl is not a valid URI: " + e.getReason());
        }

        String scheme = uri.getScheme();
        if (scheme == null || !ALLOWED_SCHEMES.contains(scheme.toLowerCase(Locale.ROOT))) {
            throw new InvalidLongUrlException("longUrl must be an absolute http or https URL");
        }
        String host = uri.getHost();
        if (host == null || host.isBlank()) {
            throw new InvalidLongUrlException("longUrl must have a valid host");
        }
        if (host.toLowerCase(Locale.ROOT).equals(ownHost)) {
            throw new InvalidLongUrlException("longUrl must not point to this URL shortener");
        }
        return url;
    }
}
