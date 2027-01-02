package io.airlift.api.servertests.standard;

import jakarta.ws.rs.POST;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.Produces;

import static jakarta.ws.rs.core.MediaType.TEXT_PLAIN;

@Path("plain")
public class PlainResource
{
    @POST
    @Produces(TEXT_PLAIN)
    public String create(NewThing thing)
    {
        return String.valueOf(thing);
    }
}
