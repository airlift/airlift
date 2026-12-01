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
package io.airlift.node;

import org.junit.jupiter.api.Test;

import javax.net.ssl.SNIHostName;

import java.net.InetAddress;
import java.net.URI;
import java.net.URISyntaxException;
import java.util.Optional;

import static io.airlift.node.AddressToHostname.encodeAddressAsHostname;
import static io.airlift.node.AddressToHostname.tryDecodeHostnameToAddress;
import static org.assertj.core.api.Assertions.assertThat;

public class TestAddressSource
{
    @Test
    public void testIpEncoding()
    {
        verifyEncoding("127.0.0.1", "127-0-0-1.ip");
        verifyEncoding("1.2.3.4", "1-2-3-4.ip");
        verifyEncoding("2001:db8:85a3::8a2e:370:7334", "x2001-db8-85a3--8a2e-370-7334.ip");
        verifyEncoding("2001:db8:85a3:0000::8a2e:0370:7334", "x2001-db8-85a3--8a2e-370-7334.ip");
        verifyEncoding("::1", "x--1.ip");
    }

    @Test
    public void testTrailingZeroCompression()
            throws URISyntaxException
    {
        String hostname = encodeAddressAsHostname(InetAddress.ofLiteral("2001:db8:1:2:3::"));
        assertThat(new URI("https", null, hostname, 443, "/", null, null).getHost()).isEqualTo(hostname);
        assertThat(new SNIHostName(hostname).getAsciiName()).isEqualTo(hostname);
        verifyEncoding("2001:db8:1:2:3::", "x2001-db8-1-2-3--0.ip");
        verifyEncoding("2001:db8:1:2:3:4::", "x2001-db8-1-2-3-4--0.ip");
        verifyEncoding("::", "x--0.ip");
    }

    @Test
    public void testScopedIpEncoding()
    {
        verifyEncoding("2001:db8::5%1", "x2001-db8--5.ip");
        verifyEncoding("2001:db8::%1", "x2001-db8--0.ip");
    }

    @Test
    public void testDecodingNonEncodedHostname()
    {
        assertThat(tryDecodeHostnameToAddress("example.com")).isEmpty();
        assertThat(tryDecodeHostnameToAddress("")).isEmpty();
    }

    @Test
    public void testDecodingMalformedEncodedHostname()
    {
        // the suffix matches, but the remainder does not decode to an address
        assertThat(tryDecodeHostnameToAddress("not-an-address.ip")).isEmpty();
        assertThat(tryDecodeHostnameToAddress("1-2-3-4-5.ip")).isEmpty();
        assertThat(tryDecodeHostnameToAddress("999-0-0-1.ip")).isEmpty();
        assertThat(tryDecodeHostnameToAddress("xnot-a-v6-address.ip")).isEmpty();
        assertThat(tryDecodeHostnameToAddress(".ip")).isEmpty();
        assertThat(tryDecodeHostnameToAddress("x.ip")).isEmpty();
    }

    private static void verifyEncoding(String addressString, String encodedHostname)
    {
        assertThat(encodeAddressAsHostname(InetAddress.ofLiteral(addressString))).isEqualTo(encodedHostname);
        assertThat(tryDecodeHostnameToAddress(encodedHostname)).isEqualTo(Optional.of(InetAddress.ofLiteral(addressString)));
    }
}
