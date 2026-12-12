package az.urlshortener.util;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class Base62Test {

    @Test
    void encodesDigitsLowerThenUpperCase() {
        assertThat(Base62.encode(0)).isEqualTo("0");
        assertThat(Base62.encode(9)).isEqualTo("9");
        assertThat(Base62.encode(10)).isEqualTo("a");
        assertThat(Base62.encode(35)).isEqualTo("z");
        assertThat(Base62.encode(36)).isEqualTo("A");
        assertThat(Base62.encode(61)).isEqualTo("Z");
        assertThat(Base62.encode(62)).isEqualTo("10");
        assertThat(Base62.encode(62 * 62 - 1)).isEqualTo("ZZ");
    }

    @Test
    void lengthGrowsWithTheNumber() {
        assertThat(Base62.encode(916_132_831L)).hasSize(5);          // 62^5 - 1
        assertThat(Base62.encode(3_521_614_606_207L)).hasSize(7);    // 62^7 - 1
        assertThat(Base62.encode(3_521_614_606_208L)).hasSize(8);    // 62^7
        assertThat(Base62.encode(Long.MAX_VALUE)).isEqualTo("aZl8N0y58M7").hasSize(11);
    }

    @ParameterizedTest
    @ValueSource(longs = {0, 1, 61, 62, 123_456_789, 3_521_614_606_208L, Long.MAX_VALUE})
    void decodeReversesEncode(long n) {
        assertThat(Base62.decode(Base62.encode(n))).isEqualTo(n);
    }

    @Test
    void rejectsNegativeNumbers() {
        assertThatThrownBy(() -> Base62.encode(-1)).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void decodeRejectsInvalidInput() {
        assertThatThrownBy(() -> Base62.decode("")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> Base62.decode("ab-c")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> Base62.decode("aZl8N0y58M8")).isInstanceOf(ArithmeticException.class); // MAX + 1
    }
}
