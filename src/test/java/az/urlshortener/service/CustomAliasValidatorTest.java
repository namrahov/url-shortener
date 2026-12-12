package az.urlshortener.service;

import az.urlshortener.exception.InvalidRequestException;
import az.urlshortener.util.Base62;
import az.urlshortener.util.SnowflakeIdGenerator;

import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class CustomAliasValidatorTest {

    private final CustomAliasValidator validator = new CustomAliasValidator();

    @ParameterizedTest
    @ValueSource(strings = {"my-link", "promo_2026", "abc", "summer", "abcdefghi", "abcdefghijkl", "abcde-fghij"})
    void acceptsAliasesThatCannotBeGeneratedCodes(String alias) {
        assertThatCode(() -> validator.validate(alias)).doesNotThrowAnyException();
    }

    @ParameterizedTest
    @ValueSource(strings = {"abcdefghij", "9g3WEvNFsI", "aZl8N0y58M7"})
    void rejectsAliasesShapedLikeGeneratedCodes(String alias) {
        assertThatThrownBy(() -> validator.validate(alias)).isInstanceOf(InvalidRequestException.class);
    }

    @ParameterizedTest
    @ValueSource(strings = {"api", "API", "actuator", "error"})
    void rejectsPathsTheAppUses(String alias) {
        assertThatThrownBy(() -> validator.validate(alias)).isInstanceOf(InvalidRequestException.class);
    }

    @Test
    void generatedCodesReallyHaveTheReservedShape() {
        var generator = new SnowflakeIdGenerator();
        generator.activate(1023, 0, Long.MAX_VALUE / 4, System.nanoTime() + TimeUnit.SECONDS.toNanos(60));

        String code = Base62.encode(generator.nextId());

        assertThat(code).matches("[0-9a-zA-Z]{10,11}");
        assertThatThrownBy(() -> validator.validate(code)).isInstanceOf(InvalidRequestException.class);
    }
}
