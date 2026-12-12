package az.urlshortener.controller;

import az.urlshortener.config.UrlShortenerProperties;
import az.urlshortener.dto.request.CreateUrlRequest;
import az.urlshortener.dto.response.CreateUrlResponse;
import az.urlshortener.entity.UrlEntity;
import az.urlshortener.service.UrlService;

import jakarta.validation.Valid;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.net.URI;

@RestController
@RequestMapping("/api/v1/urls")
public class UrlController {

    private final UrlService urlService;
    private final UrlShortenerProperties properties;

    public UrlController(UrlService urlService, UrlShortenerProperties properties) {
        this.urlService = urlService;
        this.properties = properties;
    }

    /** 201 Created; {@code Location} is the new short link itself. */
    @PostMapping
    public ResponseEntity<CreateUrlResponse> create(@Valid @RequestBody CreateUrlRequest request) {
        UrlEntity url = urlService.create(request.longUrl());
        String shortUrl = properties.shortUrl(url.shortCode());
        return ResponseEntity.created(URI.create(shortUrl))
                .body(new CreateUrlResponse(url.shortCode(), shortUrl, url.longUrl(), url.createdAt()));
    }
}
