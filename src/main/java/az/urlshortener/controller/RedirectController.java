package az.urlshortener.controller;

import az.urlshortener.service.ClickEventFactory;
import az.urlshortener.service.ClickEventPublisher;
import az.urlshortener.service.RedirectService;

import java.net.URI;

import org.springframework.http.CacheControl;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;

/**
 * {@code GET /{code}} is not a table, it is HTTP behaviour: {@code 302 Found} with the long URL in {@code Location},
 * and the browser opens it by itself.
 *
 * <p>302, not 301: a 301 is permanent, so browsers and CDNs keep it and later clicks never reach us — no analytics,
 * and the target could never be changed. {@code Cache-Control: no-store} makes the same explicit for 302.
 * (Letting a CDN cache redirects for a few seconds, {@code public, s-maxage=N}, would take hot-key load off the
 * origin; the price is counting those clicks from CDN logs instead.)
 *
 * <p>The pattern matches only what a short code can look like (generated Base62 or a custom alias), so paths such
 * as {@code /favicon.ico} never reach the caches or Cassandra.
 */
@RestController
public class RedirectController {

    /** Set by Cloudflare-style CDNs in front of the service. */
    static final String COUNTRY_HEADER = "CF-IPCountry";

    private final RedirectService redirectService;
    private final ClickEventFactory clickEventFactory;
    private final ClickEventPublisher clickEventPublisher;

    public RedirectController(RedirectService redirectService, ClickEventFactory clickEventFactory,
                              ClickEventPublisher clickEventPublisher) {
        this.redirectService = redirectService;
        this.clickEventFactory = clickEventFactory;
        this.clickEventPublisher = clickEventPublisher;
    }

    /** 302 to the long URL; 404 if the code is unknown or expired. HEAD is answered the same way. */
    @GetMapping("/{shortCode:[A-Za-z0-9_-]{1,30}}")
    public ResponseEntity<Void> redirect(@PathVariable String shortCode,
                                         @RequestHeader(name = HttpHeaders.USER_AGENT, required = false) String userAgent,
                                         @RequestHeader(name = COUNTRY_HEADER, required = false) String country) {
        String longUrl = redirectService.resolve(shortCode);
        // Only successful redirects count as clicks. Fire-and-forget: never delays or fails the redirect.
        clickEventPublisher.publish(clickEventFactory.create(shortCode, userAgent, country));
        return ResponseEntity.status(HttpStatus.FOUND)
                // URI.toASCIIString(): non-ASCII characters are percent-encoded, header values must be ASCII.
                .location(URI.create(longUrl))
                .cacheControl(CacheControl.noStore())
                .build();
    }
}
