package io.airlift.http.server.jetty;

import io.airlift.http.server.HttpFilter;
import io.airlift.http.server.HttpResponse;
import jakarta.servlet.Filter;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.ServletOutputStream;
import jakarta.servlet.ServletRequest;
import jakarta.servlet.ServletResponse;
import jakarta.servlet.WriteListener;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.servlet.http.HttpServletResponseWrapper;

import java.io.IOException;
import java.io.OutputStream;
import java.io.PrintWriter;
import java.util.Collection;

import static java.util.Objects.requireNonNull;

final class HttpFilterServletFilter
        implements Filter
{
    private final HttpFilter filter;

    HttpFilterServletFilter(HttpFilter filter)
    {
        this.filter = requireNonNull(filter, "filter is null");
    }

    @Override
    public void doFilter(ServletRequest servletRequest, ServletResponse servletResponse, FilterChain chain)
            throws IOException, ServletException
    {
        HttpServletRequest httpServletRequest = (HttpServletRequest) servletRequest;
        HttpServletResponse httpServletResponse = (HttpServletResponse) servletResponse;
        JettyHttpRequest request = new JettyHttpRequest(httpServletRequest);
        JettyHttpResponse response = new JettyHttpResponse(httpServletResponse);

        filter.filter(request, response, (nextReq, nextResp) -> {
            HttpServletRequest downstreamReq = nextReq instanceof JettyHttpRequest jhr ? jhr.delegate() : httpServletRequest;
            HttpServletResponse downstreamResp = unwrapResponse(nextResp, httpServletResponse);
            try {
                chain.doFilter(downstreamReq, downstreamResp);
            }
            catch (ServletException e) {
                if (e.getCause() instanceof IOException io) {
                    throw io;
                }
                if (e.getCause() instanceof RuntimeException re) {
                    throw re;
                }
                throw new IOException(e);
            }
        });
    }

    private static HttpServletResponse unwrapResponse(HttpResponse response, HttpServletResponse original)
    {
        if (response instanceof JettyHttpResponse jhr) {
            return jhr.delegate();
        }
        return new HttpResponseAdapter(original, response);
    }

    private static final class HttpResponseAdapter
            extends HttpServletResponseWrapper
    {
        private final HttpResponse target;

        private HttpResponseAdapter(HttpServletResponse base, HttpResponse target)
        {
            super(base);
            this.target = target;
        }

        @Override
        public int getStatus()
        {
            return target.getStatus();
        }

        @Override
        public void setStatus(int sc)
        {
            target.setStatus(sc);
        }

        @Override
        public String getHeader(String name)
        {
            return target.getHeader(name);
        }

        @Override
        public Collection<String> getHeaders(String name)
        {
            return target.getHeaders(name);
        }

        @Override
        public Collection<String> getHeaderNames()
        {
            return target.getHeaderNames();
        }

        @Override
        public void setHeader(String name, String value)
        {
            target.setHeader(name, value);
        }

        @Override
        public void addHeader(String name, String value)
        {
            target.addHeader(name, value);
        }

        @Override
        public String getContentType()
        {
            return target.getContentType();
        }

        @Override
        public void setContentType(String type)
        {
            target.setContentType(type);
        }

        @Override
        public void setCharacterEncoding(String encoding)
        {
            target.setCharacterEncoding(encoding);
        }

        @Override
        public ServletOutputStream getOutputStream()
                throws IOException
        {
            OutputStream out = target.getOutputStream();
            if (out instanceof ServletOutputStream sos) {
                return sos;
            }
            return new DelegatingServletOutputStream(out);
        }

        @Override
        public PrintWriter getWriter()
                throws IOException
        {
            return target.getWriter();
        }

        @Override
        public void sendError(int sc)
                throws IOException
        {
            target.sendError(sc);
        }

        @Override
        public void sendError(int sc, String msg)
                throws IOException
        {
            target.sendError(sc, msg);
        }

        @Override
        public void flushBuffer()
                throws IOException
        {
            target.flushBuffer();
        }

        @Override
        public boolean isCommitted()
        {
            return target.isCommitted();
        }
    }

    private static final class DelegatingServletOutputStream
            extends ServletOutputStream
    {
        private final OutputStream out;

        private DelegatingServletOutputStream(OutputStream out)
        {
            this.out = out;
        }

        @Override
        public void write(int b)
                throws IOException
        {
            out.write(b);
        }

        @Override
        public void write(byte[] b, int off, int len)
                throws IOException
        {
            out.write(b, off, len);
        }

        @Override
        public void flush()
                throws IOException
        {
            out.flush();
        }

        @Override
        public void close()
                throws IOException
        {
            out.close();
        }

        @Override
        public boolean isReady()
        {
            return true;
        }

        @Override
        public void setWriteListener(WriteListener writeListener)
        {
            throw new UnsupportedOperationException();
        }
    }
}
