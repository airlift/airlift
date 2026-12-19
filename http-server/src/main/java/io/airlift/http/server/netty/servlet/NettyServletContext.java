package io.airlift.http.server.netty.servlet;

import jakarta.servlet.ServletContext;

import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicReference;

import static java.util.Objects.requireNonNull;

public final class NettyServletContext
{
    private NettyServletContext() {}

    public static ServletContext create(String contextName)
    {
        requireNonNull(contextName, "contextName is null");
        Map<String, Object> attributes = new ConcurrentHashMap<>();
        Map<String, String> initParameters = new ConcurrentHashMap<>();
        AtomicReference<String> requestEncoding = new AtomicReference<>(StandardCharsets.UTF_8.name());
        AtomicReference<String> responseEncoding = new AtomicReference<>(StandardCharsets.UTF_8.name());

        return (ServletContext) Proxy.newProxyInstance(
                NettyServletContext.class.getClassLoader(),
                new Class<?>[] {ServletContext.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "getContextPath" -> "";
                    case "getContext" -> proxy;
                    case "getMajorVersion", "getEffectiveMajorVersion" -> 6;
                    case "getMinorVersion", "getEffectiveMinorVersion", "getSessionTimeout" -> 0;
                    case "getServerInfo" -> "Airlift-Netty";
                    case "getServletContextName", "getVirtualServerName" -> contextName;
                    case "getClassLoader" -> NettyServletContext.class.getClassLoader();
                    case "getInitParameter" -> initParameters.get(args[0]);
                    case "getInitParameterNames" -> Collections.enumeration(initParameters.keySet());
                    case "setInitParameter" -> initParameters.putIfAbsent((String) args[0], (String) args[1]) == null;
                    case "getAttribute" -> attributes.get(args[0]);
                    case "getAttributeNames" -> Collections.enumeration(attributes.keySet());
                    case "setAttribute" -> {
                        if (args[1] == null) {
                            attributes.remove(args[0]);
                        }
                        else {
                            attributes.put((String) args[0], args[1]);
                        }
                        yield null;
                    }
                    case "removeAttribute" -> {
                        attributes.remove(args[0]);
                        yield null;
                    }
                    case "getRequestCharacterEncoding" -> requestEncoding.get();
                    case "setRequestCharacterEncoding" -> {
                        requestEncoding.set((String) args[0]);
                        yield null;
                    }
                    case "getResponseCharacterEncoding" -> responseEncoding.get();
                    case "setResponseCharacterEncoding" -> {
                        responseEncoding.set((String) args[0]);
                        yield null;
                    }
                    case "getResourcePaths", "getDefaultSessionTrackingModes", "getEffectiveSessionTrackingModes" -> Set.of();
                    case "getServletRegistrations", "getFilterRegistrations" -> Map.of();
                    case "getMimeType", "getResource", "getResourceAsStream", "getRequestDispatcher", "getNamedDispatcher",
                         "getRealPath", "getServletRegistration", "getFilterRegistration", "getJspConfigDescriptor" -> null;
                    case "log", "declareRoles", "setSessionTimeout" -> null;
                    case "toString" -> "NettyServletContext(" + contextName + ")";
                    case "hashCode" -> System.identityHashCode(proxy);
                    case "equals" -> proxy == args[0];
                    default -> throw new UnsupportedOperationException("ServletContext." + method.getName() + " is not supported");
                });
    }
}
