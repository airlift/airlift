package io.airlift.http.client;

import org.junit.jupiter.api.Test;

import java.util.HashSet;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

public class TestHttpStatus
{
    @Test
    public void testFromStatusCode()
    {
        Set<Integer> knownCodes = new HashSet<>();
        for (HttpStatus status : HttpStatus.values()) {
            assertThat(HttpStatus.fromStatusCode(status.code())).isSameAs(status);
            knownCodes.add(status.code());
        }

        for (int code = -10; code <= 600; code++) {
            if (!knownCodes.contains(code)) {
                assertThat(HttpStatus.fromStatusCode(code)).isNull();
            }
        }
        assertThat(HttpStatus.fromStatusCode(Integer.MIN_VALUE)).isNull();
        assertThat(HttpStatus.fromStatusCode(Integer.MAX_VALUE)).isNull();
    }
}
