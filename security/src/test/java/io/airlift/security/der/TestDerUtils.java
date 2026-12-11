/*
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package io.airlift.security.der;

import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.Arrays;

import static io.airlift.security.der.DerUtils.GENERALIZED_TIME_TAG;
import static io.airlift.security.der.DerUtils.decodeOctetString;
import static io.airlift.security.der.DerUtils.encodeGeneralizedTime;
import static io.airlift.security.der.DerUtils.encodeOctetString;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

public class TestDerUtils
{
    @Test
    public void testDecodeOctetString()
    {
        assertThat(decodeOctetString(new byte[] {0x04, 0x00})).isEmpty();
        assertThat(decodeOctetString(new byte[] {0x04, 0x01, 0x7F})).containsExactly(0x7F);

        byte[] payload = new byte[200];
        Arrays.fill(payload, (byte) 0x5A);
        assertThat(decodeOctetString(encodeOctetString(payload))).isEqualTo(payload);
    }

    @Test
    public void testDecodeOctetStringRejectsMalformedLengths()
    {
        // Truncated long-form length header
        assertThatThrownBy(() -> decodeOctetString(new byte[] {0x04, (byte) 0x82}))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("Truncated DER length");
        assertThatThrownBy(() -> decodeOctetString(new byte[] {0x04, (byte) 0x82, 0x01}))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("Truncated DER length");

        // Non-minimal DER lengths
        assertThatThrownBy(() -> decodeOctetString(new byte[] {0x04, (byte) 0x81, 0x01}))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("Non-minimal DER length");
        assertThatThrownBy(() -> decodeOctetString(new byte[] {0x04, (byte) 0x81, 0x01, 0x7F}))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("Non-minimal DER length");
        assertThatThrownBy(() -> decodeOctetString(new byte[] {0x04, (byte) 0x82, 0x00, (byte) 0x80}))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("Non-minimal DER length");

        // 4-byte length overflowing signed int
        assertThatThrownBy(() -> decodeOctetString(new byte[] {0x04, (byte) 0x84, (byte) 0x80, 0x00, 0x00, 0x00}))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> decodeOctetString(new byte[] {0x04, (byte) 0x84, 0x7F, (byte) 0xFF, (byte) 0xFF, (byte) 0xFF}))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("Invalid octet string");

        // Trailing bytes
        assertThatThrownBy(() -> decodeOctetString(new byte[] {0x04, 0x01, 0x7F, 0x00}))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("Invalid octet string");
    }

    @Test
    public void testEncodeGeneralizedTime()
    {
        byte[] encoded = encodeGeneralizedTime(Instant.parse("2050-01-01T00:00:00Z"));
        assertThat(encoded[0]).isEqualTo((byte) GENERALIZED_TIME_TAG);
        assertThat(encoded[1]).isEqualTo((byte) 15);
        assertThat(new String(encoded, 2, 15, UTF_8)).isEqualTo("20500101000000Z");

        byte[] yearZero = encodeGeneralizedTime(Instant.parse("0000-01-01T00:00:00Z"));
        assertThat(new String(yearZero, 2, 15, UTF_8)).isEqualTo("00000101000000Z");

        byte[] yearOne = encodeGeneralizedTime(Instant.parse("0001-01-01T00:00:00Z"));
        assertThat(new String(yearOne, 2, 15, UTF_8)).isEqualTo("00010101000000Z");

        assertThatThrownBy(() -> encodeGeneralizedTime(Instant.parse("+10000-01-01T00:00:00Z")))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Year out of range");
    }
}
