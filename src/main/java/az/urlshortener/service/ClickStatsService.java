package az.urlshortener.service;

import az.urlshortener.dto.response.ClickStatsResponse;
import az.urlshortener.repository.ClickRepository;
import az.urlshortener.repository.ClickRepository.Dimension;
import az.urlshortener.repository.ClickRepository.Source;

import java.util.Map;
import java.util.UUID;

import org.springframework.stereotype.Service;

/**
 * Reads click statistics from ClickHouse. Owner only: who clicked a link (countries, devices) is its creator's
 * business. Numbers lag the redirects by about a second (consumer batch interval) and miss clicks dropped while
 * Kafka was unavailable.
 */
@Service
public class ClickStatsService {

    private final UrlService urlService;
    private final ClickRepository clickRepository;

    public ClickStatsService(UrlService urlService, ClickRepository clickRepository) {
        this.urlService = urlService;
        this.clickRepository = clickRepository;
    }

    /**
     * @param exact false: from the daily summary (fast; a redelivered batch may be counted twice);
     *              true: from the raw clicks with duplicates removed (exact; reads every click in the range)
     */
    public ClickStatsResponse stats(String shortCode, UUID userId, int days, boolean exact) {
        urlService.getOwned(shortCode, userId); // 404 / 403
        Source source = exact ? Source.EXACT : Source.SUMMARY;
        Map<String, Long> byDay = clickRepository.countBy(shortCode, days, Dimension.DAY, source);
        long total = byDay.values().stream().mapToLong(Long::longValue).sum();
        return new ClickStatsResponse(shortCode, days, exact, total, byDay,
                clickRepository.countBy(shortCode, days, Dimension.COUNTRY, source),
                clickRepository.countBy(shortCode, days, Dimension.DEVICE, source));
    }
}
