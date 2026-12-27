package io.airlift.http.client.netty;

class RequestCancelledException
        extends RuntimeException
{
    public RequestCancelledException()
    {
        super("Request cancelled");
    }
}
