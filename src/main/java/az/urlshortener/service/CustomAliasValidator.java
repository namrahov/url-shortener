package az.urlshortener.service;

import az.urlshortener.exception.InvalidRequestException;

import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;

import org.springframework.stereotype.Component;

/**
 * Custom aliases share one namespace with generated codes ({@code GET /{code}} serves both), so an alias must never
 * be a string the generator could produce later:
 * <ul>
 *   <li>Generated codes are Base62 Snowflake ids, today 10 characters and 11 from ~2032. Pure {@code [0-9a-zA-Z]}
 *       aliases of 10-11 characters are therefore reserved. Shorter ones belong to timestamps in early 2026, before
 *       the service existed; longer ones exceed {@link Long#MAX_VALUE}.</li>
 *   <li>Without this rule a generated code, written with a plain INSERT (upsert), could silently overwrite an alias.</li>
 * </ul>
 * Path segments the app itself uses ({@code /api}, {@code /actuator}) are reserved too.
 */
@Component
public class CustomAliasValidator {

    private static final Pattern GENERATED_CODE_SHAPE = Pattern.compile("[0-9a-zA-Z]{10,11}");
    private static final Set<String> RESERVED = Set.of("api", "actuator", "error", "health", "admin", "static");

    public void validate(String alias) {
        if (GENERATED_CODE_SHAPE.matcher(alias).matches()) {
            throw new InvalidRequestException(
                    "Aliases of 10-11 letters/digits are reserved for generated codes; add '-' or '_' or change the length");
        }
        if (RESERVED.contains(alias.toLowerCase(Locale.ROOT))) {
            throw new InvalidRequestException("Alias '" + alias + "' is reserved");
        }
    }
}
