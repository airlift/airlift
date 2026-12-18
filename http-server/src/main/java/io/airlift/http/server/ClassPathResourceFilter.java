/*
 * Copyright (C) 2012 Ness Computing, Inc.
 * <p>
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 * <p>
 * http://www.apache.org/licenses/LICENSE-2.0
 * <p>
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package io.airlift.http.server;

import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableMap;
import com.google.common.net.HttpHeaders;
import jakarta.annotation.Nullable;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpFilter;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

import java.io.IOException;
import java.io.InputStream;
import java.net.URL;
import java.net.URLConnection;
import java.util.List;
import java.util.Locale;
import java.util.Map;

import static com.google.common.base.Preconditions.checkArgument;
import static java.util.Objects.requireNonNull;

/**
 * Serves files from a given folder on the classpath.
 * Intended to serve a couple of static files e.g. for javascript or HTML.
 */
// Forked from https://github.com/NessComputing/components-ness-httpserver/
public class ClassPathResourceFilter
        extends HttpFilter
{
    private static final Map<String, String> MIME_TYPES = ImmutableMap.<String, String>builder()
            .put("txt", "text/plain")
            .put("html", "text/html")
            .put("htm", "text/html")
            .put("css", "text/css")
            .put("js", "application/javascript")
            .put("mjs", "application/javascript")
            .put("json", "application/json")
            .put("xml", "application/xml")
            .put("svg", "image/svg+xml")
            .put("png", "image/png")
            .put("jpg", "image/jpeg")
            .put("jpeg", "image/jpeg")
            .put("gif", "image/gif")
            .put("ico", "image/x-icon")
            .put("webp", "image/webp")
            .put("woff", "font/woff")
            .put("woff2", "font/woff2")
            .put("ttf", "font/ttf")
            .put("pdf", "application/pdf")
            .put("csv", "text/csv")
            .put("yaml", "application/yaml")
            .put("yml", "application/yaml")
            .put("map", "application/json")
            .put("wasm", "application/wasm")
            .buildOrThrow();

    private final String baseUri; // "" or "/foo"
    private final String classPathResourceBase;
    private final List<String> welcomeFiles;

    public ClassPathResourceFilter(String baseUri, String classPathResourceBase, List<String> welcomeFiles)
    {
        requireNonNull(baseUri, "baseUri is null");
        requireNonNull(classPathResourceBase, "classPathResourceBase is null");
        requireNonNull(welcomeFiles, "welcomeFiles is null");
        checkArgument(baseUri.equals("/") || !baseUri.endsWith("/"), "baseUri should not end with a slash: %s", baseUri);

        baseUri = baseUri.startsWith("/") ? baseUri : '/' + baseUri;
        baseUri = baseUri.equals("/") ? "" : baseUri;
        this.baseUri = baseUri;

        this.classPathResourceBase = classPathResourceBase;

        ImmutableList.Builder<String> files = ImmutableList.builder();
        for (String welcomeFile : welcomeFiles) {
            if (!welcomeFile.startsWith("/")) {
                welcomeFile = "/" + welcomeFile;
            }
            files.add(welcomeFile);
        }
        this.welcomeFiles = files.build();
    }

    public String getBaseUri()
    {
        return baseUri;
    }

    @Override
    public void doFilter(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws IOException, ServletException
    {
        String resourcePath = getResourcePath(request);
        if (resourcePath == null) {
            chain.doFilter(request, response);
            return;
        }

        if (resourcePath.isEmpty()) {
            response.setStatus(HttpServletResponse.SC_TEMPORARY_REDIRECT);
            response.setHeader(HttpHeaders.LOCATION, response.encodeRedirectURL(baseUri + "/"));
            return;
        }

        URL resource = getResource(resourcePath);
        if (resource == null) {
            chain.doFilter(request, response);
            return;
        }

        String method = request.getMethod();
        boolean skipContent = false;
        if (!"GET".equalsIgnoreCase(method)) {
            if ("HEAD".equalsIgnoreCase(method)) {
                skipContent = true;
            }
            else {
                response.sendError(HttpServletResponse.SC_METHOD_NOT_ALLOWED);
                return;
            }
        }

        InputStream resourceStream = null;
        try {
            resourceStream = resource.openStream();

            String contentType = detectContentType(resource.toString());
            if (contentType != null) {
                if (contentType.startsWith("text/")) {
                    response.setContentType(contentType + "; charset=utf-8");
                    response.setCharacterEncoding("utf-8");
                }
                else {
                    response.setContentType(contentType);
                }
            }

            if (skipContent) {
                return;
            }

            resourceStream.transferTo(response.getOutputStream());
        }
        finally {
            closeQuietly(resourceStream);
        }
    }

    @Nullable
    private static String detectContentType(String resourceName)
    {
        int dot = resourceName.lastIndexOf('.');
        if (dot >= 0 && dot + 1 < resourceName.length()) {
            String ext = resourceName.substring(dot + 1).toLowerCase(Locale.ROOT);
            String known = MIME_TYPES.get(ext);
            if (known != null) {
                return known;
            }
        }
        return URLConnection.guessContentTypeFromName(resourceName);
    }

    @Nullable
    private String getResourcePath(HttpServletRequest request)
    {
        String pathInfo = request.getPathInfo();

        // Only serve the content if the request matches the base path.
        if (pathInfo == null || !pathInfo.startsWith(baseUri)) {
            return null;
        }

        // chop off the base uri
        pathInfo = pathInfo.substring(baseUri.length());

        if (!pathInfo.startsWith("/") && !pathInfo.isEmpty()) {
            // basepath is /foo and request went to /foobar --> pathInfo starts with bar
            // basepath is /foo and request went to /foo --> pathInfo should be /index.html
            return null;
        }

        return pathInfo;
    }

    private URL getResource(String resourcePath)
    {
        checkArgument(resourcePath.startsWith("/"), "resourcePath does not start with a slash: %s", resourcePath);

        if (!"/".equals(resourcePath)) {
            return getClass().getClassLoader().getResource(classPathResourceBase + resourcePath);
        }

        // check welcome files
        for (String welcomeFile : welcomeFiles) {
            URL resource = getClass().getClassLoader().getResource(classPathResourceBase + welcomeFile);
            if (resource != null) {
                return resource;
            }
        }
        return null;
    }

    private static void closeQuietly(@Nullable InputStream in)
    {
        if (in != null) {
            try {
                in.close();
            }
            catch (IOException e) {
                // ignored
            }
        }
    }
}
