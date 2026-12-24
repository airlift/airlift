package io.airlift.jaxrs.netty.context;

import jakarta.ws.rs.core.SecurityContext;

import java.security.Principal;

public final class NettySecurityContext
        implements SecurityContext
{
    private final boolean secure;
    private final Principal userPrincipal;

    public NettySecurityContext(boolean secure)
    {
        this(secure, null);
    }

    public NettySecurityContext(boolean secure, Principal userPrincipal)
    {
        this.secure = secure;
        this.userPrincipal = userPrincipal;
    }

    @Override
    public Principal getUserPrincipal()
    {
        return userPrincipal;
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
