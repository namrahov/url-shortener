package az.urlshortener.service;

import az.urlshortener.dto.response.ClickStatsResponse;
import az.urlshortener.repository.ClickRepository;
import az.urlshortener.repository.ClickRepository.Dimension;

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

    public ClickStatsResponse stats(String shortCode, UUID userId, int days) {
        urlService.getOwned(shortCode, userId); // 404 / 403
        Map<String, Long> byDay = clickRepository.countBy(shortCode, days, Dimension.DAY);
        long total = byDay.values().stream().mapToLong(Long::longValue).sum();
        return new ClickStatsResponse(shortCode, days, total, byDay,
                clickRepository.countBy(shortCode, days, Dimension.COUNTRY),
                clickRepository.countBy(shortCode, days, Dimension.DEVICE));
    }
}
