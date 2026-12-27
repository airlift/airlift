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
package io.airlift.http.client.spi;

import com.google.common.io.Files;
import io.airlift.http.client.HttpVersion;
import io.airlift.http.client.spi.HttpClientLogger.RequestInfo;
import io.airlift.http.client.spi.HttpClientLogger.ResponseInfo;
import io.airlift.units.DataSize;
import io.airlift.units.Duration;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.parallel.Execution;

import java.io.File;
import java.io.IOException;
import java.net.URI;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.TimeoutException;

import static io.airlift.http.client.spi.HttpRequestEvent.NO_RESPONSE;
import static io.airlift.http.client.spi.HttpRequestEvent.getFailureReason;
import static io.airlift.units.DataSize.Unit.MEGABYTE;
import static java.nio.charset.StandardCharsets.UTF_8;
import static java.nio.file.Files.createTempFile;
import static java.nio.file.Files.readAllLines;
import static java.time.format.DateTimeFormatter.ISO_OFFSET_DATE_TIME;
import static java.util.concurrent.TimeUnit.MILLISECONDS;
import static java.util.concurrent.TimeUnit.NANOSECONDS;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.TestInstance.Lifecycle.PER_CLASS;
import static org.junit.jupiter.api.parallel.ExecutionMode.SAME_THREAD;

@TestInstance(PER_CLASS)
@Execution(SAME_THREAD)
public class TestHttpClientLogger
{
    private static final DateTimeFormatter ISO_FORMATTER = ISO_OFFSET_DATE_TIME.withZone(ZoneId.systemDefault());

    private File file;

    @BeforeEach
    public void setup()
            throws IOException
    {
        file = createTempFile(getClass().getName(), ".log").toFile();
    }

    @AfterEach
    public void tearDown()
            throws IOException
    {
        if (file.exists() && !file.delete()) {
            throw new IOException("Error deleting " + file.getAbsolutePath());
        }
    }

    @Test
    public void testClientLog()
            throws Exception
    {
        String method = "GET";
        URI uri = new URI("http://www.google.com");
        int status = 200;
        long responseSize = 345;
        long requestTimestamp = System.currentTimeMillis();

        DefaultHttpClientLogger logger = createLogger(new Duration(10, SECONDS));

        long queueTime = MILLISECONDS.toNanos(1);
        long requestCreate = System.nanoTime();
        long requestBegin = requestCreate + queueTime;
        long requestEnd = requestCreate + MILLISECONDS.toNanos(3);
        long responseBegin = requestCreate + MILLISECONDS.toNanos(5);
        long responseComplete = requestCreate + MILLISECONDS.toNanos(7);
        long requestTotalTime = queueTime + (responseComplete - requestBegin);
        RequestInfo requestInfo = new RequestInfo(uri, method, HttpVersion.HTTP_2, requestTimestamp, requestCreate, requestBegin, requestEnd);
        ResponseInfo responseInfo = ResponseInfo.succeeded(status, responseSize, responseBegin, responseComplete);
        logger.log(requestInfo, responseInfo);
        logger.close();

        String actual = Files.asCharSource(file, UTF_8).read();
        String[] columns = actual.trim().split("\\t");
        assertThat(columns[0]).isEqualTo(ISO_FORMATTER.format(Instant.ofEpochMilli(requestTimestamp)));
        assertThat(columns[1]).isEqualTo("HTTP/2.0");
        assertThat(columns[2]).isEqualTo(method);
        assertThat(columns[3]).isEqualTo(uri.toString());
        assertThat(columns[4]).isEqualTo(Integer.toString(status));
        assertThat(columns[5]).isEqualTo(Long.toString(responseSize));
        assertThat(columns[6]).isEqualTo(Long.toString(NANOSECONDS.toMillis(requestTotalTime)));
        assertThat(columns[7]).isEqualTo(Long.toString(NANOSECONDS.toMillis(queueTime)));
        assertThat(columns[8]).isEqualTo(Long.toString(NANOSECONDS.toMillis(requestEnd - requestBegin)));
        assertThat(columns[9]).isEqualTo(Long.toString(NANOSECONDS.toMillis(responseBegin - requestEnd)));
        assertThat(columns[10]).isEqualTo(Long.toString(NANOSECONDS.toMillis(responseComplete - responseBegin)));
        assertThat(columns[11]).isEqualTo(Long.toString(responseInfo.responseTimestampMillis() - requestTimestamp));
    }

    @Test
    public void testClientLogNoResponse()
            throws Exception
    {
        String method = "GET";
        URI uri = new URI("http://www.google.com");
        long requestTimestamp = System.currentTimeMillis();

        DefaultHttpClientLogger logger = createLogger(new Duration(10, SECONDS));
        RequestInfo requestInfo = RequestInfo.from(uri, method, HttpVersion.HTTP_1, requestTimestamp);
        ResponseInfo responseInfo = ResponseInfo.failed(Optional.empty(), new TimeoutException("timeout"));
        logger.log(requestInfo, responseInfo);
        logger.close();

        String actual = Files.asCharSource(file, UTF_8).read();
        String[] columns = actual.trim().split("\\t");
        assertThat(columns[0]).isEqualTo(ISO_FORMATTER.format(Instant.ofEpochMilli(requestTimestamp)));
        assertThat(columns[1]).isEqualTo("HTTP/1.1");
        assertThat(columns[2]).isEqualTo(method);
        assertThat(columns[3]).isEqualTo(uri.toString());
        assertThat(columns[4]).isEqualTo(getFailureReason(responseInfo).orElseThrow());
        assertThat(columns[5]).isEqualTo(Integer.toString(NO_RESPONSE));
        assertThat(columns[6]).isNotEqualTo(Long.toString(0));
        assertThat(columns[7]).isEqualTo(Long.toString(0));
        assertThat(columns[8]).isEqualTo(Long.toString(0));
        assertThat(columns[9]).isEqualTo(Long.toString(0));
        assertThat(columns[10]).isEqualTo(Long.toString(0));
        assertThat(columns[11]).isEqualTo(Long.toString(responseInfo.responseTimestampMillis() - requestTimestamp));
    }

    @Test
    public void testClientLogExcludesCredentials()
            throws Exception
    {
        URI uri = new URI("http://user:password@www.google.com/a%2Fb?api_key=secret#fragment");

        DefaultHttpClientLogger logger = createLogger(new Duration(10, SECONDS));
        RequestInfo requestInfo = RequestInfo.from(uri, "GET", HttpVersion.HTTP_1, System.currentTimeMillis());
        ResponseInfo responseInfo = ResponseInfo.failed(Optional.empty(), new TimeoutException("timeout"));
        logger.log(requestInfo, responseInfo);
        logger.close();

        String actual = Files.asCharSource(file, UTF_8).read();
        String[] columns = actual.trim().split("\\t");
        assertThat(columns[3]).isEqualTo("http://www.google.com/a%2Fb");
    }

    @Test
    public void testClientLogPeriodicFlush()
            throws Exception
    {
        long now = System.currentTimeMillis();

        DefaultHttpClientLogger logger = createLogger(new Duration(1, MILLISECONDS));
        RequestInfo requestInfo = RequestInfo.from(new URI("http://www.google.com"), "GET", HttpVersion.HTTP_1, now);
        ResponseInfo responseInfo = ResponseInfo.from(Optional.empty(), 0, now, now);
        logger.log(requestInfo, responseInfo);

        // logging uses a background thread, so try a few times to make the test reliable
        for (int i = 0; i < 10; i++) {
            Thread.sleep(20);
            logger.log(requestInfo, responseInfo);
            if (!readAllLines(file.toPath(), UTF_8).isEmpty()) {
                break;
            }
        }

        List<String> lines = readAllLines(file.toPath(), UTF_8);
        assertThat(lines).size().isGreaterThanOrEqualTo(1);
        logger.close();
    }

    private DefaultHttpClientLogger createLogger(Duration flushInterval)
    {
        return new DefaultHttpClientLogger(
                file.getAbsolutePath(),
                1,
                256,
                DataSize.of(1, MEGABYTE),
                flushInterval,
                Long.MAX_VALUE,
                false,
                false);
    }
}
