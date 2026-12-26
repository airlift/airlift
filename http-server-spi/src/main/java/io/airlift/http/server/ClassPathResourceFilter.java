package io.airlift.http.server;

import com.google.common.base.CharMatcher;
import com.google.common.base.Splitter;
import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableMap;
import com.google.common.net.HttpHeaders;
import jakarta.annotation.Nullable;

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
 * Serves static files from a given folder on the classpath.
 */
public class ClassPathResourceFilter
        implements HttpFilter
{
    private static final Splitter PATH_SPLITTER = Splitter.on(CharMatcher.anyOf("/\\"));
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

    private final String baseUri;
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
    public void filter(HttpRequest request, HttpResponse response, HttpHandler next)
            throws IOException
    {
        String resourcePath = getResourcePath(request);
        if (resourcePath == null) {
            next.handle(request, response);
            return;
        }

        if (resourcePath.isEmpty()) {
            response.setStatus(307);
            response.setHeader(HttpHeaders.LOCATION, baseUri + "/");
            return;
        }

        URL resource = getResource(resourcePath);
        if (resource == null) {
            next.handle(request, response);
            return;
        }

        String method = request.getMethod();
        boolean skipContent = false;
        if (!"GET".equalsIgnoreCase(method)) {
            if ("HEAD".equalsIgnoreCase(method)) {
                skipContent = true;
            }
            else {
                response.sendError(405);
                return;
            }
        }

        try (InputStream resourceStream = resource.openStream()) {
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
    private String getResourcePath(HttpRequest request)
    {
        String pathInfo = request.getPath();
        if (pathInfo == null || !pathInfo.startsWith(baseUri)) {
            return null;
        }
        pathInfo = pathInfo.substring(baseUri.length());
        if (!pathInfo.startsWith("/") && !pathInfo.isEmpty()) {
            return null;
        }
        return pathInfo;
    }

    @Nullable
    private URL getResource(String resourcePath)
    {
        if (resourcePath.endsWith("/")) {
            for (String welcomeFile : welcomeFiles) {
                URL url = getClassPathResource(resourcePath + welcomeFile.substring(1));
                if (url != null) {
                    return url;
                }
            }
            return null;
        }
        return getClassPathResource(resourcePath);
    }

    @Nullable
    private URL getClassPathResource(String resourcePath)
    {
        // The path is already decoded, so with LEGACY_URI_COMPLIANCE an encoded slash or backslash can smuggle in a parent segment
        if (resourcePath.contains("..") && PATH_SPLITTER.splitToStream(resourcePath).anyMatch(".."::equals)) {
            return null;
        }
        String normalizedBase = classPathResourceBase.endsWith("/")
                ? classPathResourceBase.substring(0, classPathResourceBase.length() - 1)
                : classPathResourceBase;
        String path = normalizedBase + resourcePath;
        if (path.startsWith("/")) {
            path = path.substring(1);
        }
        ClassLoader loader = Thread.currentThread().getContextClassLoader();
        if (loader == null) {
            loader = ClassPathResourceFilter.class.getClassLoader();
        }
        return loader.getResource(path);
    }
}
