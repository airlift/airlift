package io.airlift.jaxrs.netty.context;

import jakarta.ws.rs.core.SecurityContext;

import java.security.Principal;

public final class NettySecurityContext
        implements SecurityContext
{
    private final boolean secure;

    public NettySecurityContext(boolean secure)
    {
        this.secure = secure;
    }

    @Override
    public Principal getUserPrincipal()
    {
        return null;
    }

    @Override
    public boolean isUserInRole(String role)
    {
        return false;
    }

    @Override
    public boolean isSecure()
    {
        return secure;
    }

    @Override
    public String getAuthenticationScheme()
    {
        return null;
    }
}
