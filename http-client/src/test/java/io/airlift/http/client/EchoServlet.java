/*
 * Copyright 2010 Proofpoint, Inc.
 *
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
package io.airlift.http.client;

import com.google.common.collect.ArrayListMultimap;
import com.google.common.collect.ImmutableListMultimap;
import com.google.common.collect.ListMultimap;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServlet;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static java.nio.charset.StandardCharsets.UTF_8;

public final class EchoServlet
        extends HttpServlet
{
    private String requestMethod;
    private URI requestUri;
    private final ListMultimap<HeaderName, String> requestHeaders = ArrayListMultimap.create();
    private byte[] requestBytes;
    private final AtomicInteger inFlight = new AtomicInteger();

    private int responseStatusCode = 200;
    private final ListMultimap<String, String> responseHeaders = ArrayListMultimap.create();
    private String responseBody;

    @Override
    protected void service(HttpServletRequest request, HttpServletResponse response)
            throws ServletException, IOException
    {
        inFlight.incrementAndGet();
        try {
            doService(request, response);
        }
        finally {
            inFlight.decrementAndGet();
        }
    }

    private void doService(HttpServletRequest request, HttpServletResponse response)
            throws ServletException, IOException
    {
        requestMethod = request.getMethod();
        requestUri = URI.create(request.getRequestURL().toString());
        if (request.getQueryString() != null) {
            requestUri = URI.create(requestUri.toASCIIString() + "?" + request.getQueryString());
        }

        synchronized (requestHeaders) {
            requestHeaders.clear();
            for (String name : Collections.list(request.getHeaderNames())) {
                requestHeaders.putAll(HeaderName.of(name), Collections.list(request.getHeaders(name)));
            }
        }

        try (InputStream inputStream = request.getInputStream()) {
            requestBytes = inputStream.readAllBytes();
        }

        response.setStatus(responseStatusCode);

        for (Map.Entry<String, String> entry : responseHeaders.entries()) {
            response.addHeader(entry.getKey(), entry.getValue());
        }

        try {
            if (request.getParameter("sleep") != null) {
                Thread.sleep(Long.parseLong(request.getParameter("sleep")));
            }
        }
        catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return;
        }

        if (request.getParameter("remotePort") != null) {
            response.addHeader("remotePort", String.valueOf(request.getRemotePort()));
        }

        if (request.getParameter("redirect") != null) {
            response.sendRedirect(request.getParameter("redirect"));
        }

        if (request.getParameter("incomplete") != null) {
            // terminate the response abruptly after committing a longer-than-written
            // content length so the client observes a premature EOF
            response.setContentLength(100);
            response.getOutputStream().write(new byte[] {1});
            response.getOutputStream().flush();
            throw new ServletException("abrupt response termination");
        }

        if (responseBody != null) {
            response.getOutputStream().write(responseBody.getBytes(UTF_8));
        }
    }

    public String getRequestMethod()
    {
        return requestMethod;
    }

    public URI getRequestUri()
    {
        return requestUri;
    }

    public int getInFlight()
    {
        return inFlight.get();
    }

    public ListMultimap<HeaderName, String> getRequestHeaders()
    {
        synchronized (requestHeaders) {
            return ImmutableListMultimap.copyOf(requestHeaders);
        }
    }

    public List<String> getRequestHeaders(HeaderName name)
    {
        synchronized (requestHeaders) {
            return List.copyOf(requestHeaders.get(name));
        }
    }

    public byte[] getRequestBytes()
    {
        return requestBytes.clone();
    }

    public void setResponseStatusCode(int responseStatusCode)
    {
        this.responseStatusCode = responseStatusCode;
    }

    public void addResponseHeader(String name, String value)
    {
        this.responseHeaders.put(name, value);
    }

    public void setResponseBody(String responseBody)
    {
        this.responseBody = responseBody;
    }
}
