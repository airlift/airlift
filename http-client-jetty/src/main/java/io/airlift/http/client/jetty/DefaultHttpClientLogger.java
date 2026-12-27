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
package io.airlift.http.client.jetty;

import io.airlift.http.client.spi.RollingFileLogSupport;
import io.airlift.units.DataSize;
import io.airlift.units.Duration;

import static io.airlift.http.client.jetty.HttpRequestEvent.createHttpRequestEvent;

class DefaultHttpClientLogger
        implements HttpClientLogger
{
    private final RollingFileLogSupport<HttpRequestEvent> logSupport;

    DefaultHttpClientLogger(
            String filename,
            int maxHistory,
            int queueSize,
            DataSize bufferSize,
            Duration flushInterval,
            long maxFileSizeInBytes,
            boolean compressionEnabled)
    {
        this.logSupport = new RollingFileLogSupport<>(
                filename,
                maxHistory,
                queueSize,
                bufferSize,
                flushInterval,
                maxFileSizeInBytes,
                compressionEnabled,
                false,
                new HttpClientLogLayout());
    }

    @Override
    public void log(RequestInfo requestInfo, ResponseInfo responseInfo)
    {
        logSupport.append(createHttpRequestEvent(requestInfo, responseInfo));
    }

    @Override
    public void close()
    {
        logSupport.stop();
    }

    @Override
    public int getQueueSize()
    {
        return logSupport.getQueueSize();
    }
}
