package az.urlshortener.service;

import az.urlshortener.dto.event.ClickEvent;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import static org.assertj.core.api.Assertions.assertThat;

class ClickEventFactoryTest {

    @ParameterizedTest
    @CsvSource(delimiter = '|', textBlock = """
            Mozilla/5.0 (iPhone; CPU iPhone OS 18_0 like Mac OS X) Mobile/15E148                        | MOBILE
            Mozilla/5.0 (Linux; Android 15; Pixel 9) Chrome/131.0 Mobile Safari/537.36                    | MOBILE
            Mozilla/5.0 (iPad; CPU OS 18_0 like Mac OS X)                                                 | TABLET
            Mozilla/5.0 (Windows NT 10.0; Win64; x64) Chrome/131.0 Safari/537.36                          | DESKTOP
            Mozilla/5.0 (Macintosh; Intel Mac OS X 14_7) Safari/605.1.15                                  | DESKTOP
            Mozilla/5.0 (compatible; Googlebot/2.1; +http://www.google.com/bot.html)                      | BOT
            Slackbot-LinkExpanding 1.0 (+https://api.slack.com/robots)                                    | BOT
            WhatsApp/2.24.1 A                                                                             | BOT
            curl/8.9.1                                                                                    | BOT
            """)
    void classifiesDevices(String userAgent, String device) {
        assertThat(ClickEventFactory.device(userAgent)).isEqualTo(device);
    }

    @Test
    void missingUserAgentIsUnknown() {
        assertThat(ClickEventFactory.device(null)).isEqualTo("UNKNOWN");
        assertThat(ClickEventFactory.device(" ")).isEqualTo("UNKNOWN");
    }

    @Test
    void countryComesFromTheCdnHeader() {
        assertThat(ClickEventFactory.country("AZ")).isEqualTo("AZ");
        assertThat(ClickEventFactory.country("tr")).isEqualTo("TR");
        assertThat(ClickEventFactory.country("XX")).isEqualTo("UNKNOWN");
        assertThat(ClickEventFactory.country(null)).isEqualTo("UNKNOWN");
        assertThat(ClickEventFactory.country("Azerbaijan")).isEqualTo("UNKNOWN");
    }

    @Test
    void eachClickGetsItsOwnEventId() {
        Instant now = Instant.parse("2026-12-13T12:00:00Z");
        var factory = new ClickEventFactory(Clock.fixed(now, ZoneOffset.UTC));

        ClickEvent a = factory.create("abc", "curl/8", "AZ");
        ClickEvent b = factory.create("abc", "curl/8", "AZ");

        assertThat(a.eventId()).isNotEqualTo(b.eventId());
        assertThat(a.clickedAt()).isEqualTo(now);
        assertThat(a.shortCode()).isEqualTo("abc");
    }
}
