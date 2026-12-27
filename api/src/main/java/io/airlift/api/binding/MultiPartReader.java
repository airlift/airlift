package io.airlift.api.binding;

import com.google.common.collect.ImmutableSet;
import com.google.common.reflect.TypeToken;
import io.airlift.api.ApiMultiPart.ApiMultiPartForm;
import io.airlift.api.ApiMultiPart.ApiMultiPartFormWithResource;
import io.airlift.api.ApiMultiPart.ItemInput;
import io.airlift.api.validation.ValidationContext;
import io.airlift.log.Logger;
import jakarta.ws.rs.container.ContainerRequestContext;
import org.apache.commons.fileupload2.core.AbstractFileUpload;
import org.apache.commons.fileupload2.core.FileItem;
import org.apache.commons.fileupload2.core.FileItemFactory;
import org.apache.commons.fileupload2.core.FileItemInput;
import org.apache.commons.fileupload2.core.FileItemInputIterator;
import org.apache.commons.fileupload2.core.RequestContext;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.lang.reflect.Type;
import java.nio.charset.Charset;
import java.util.Collection;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Function;
import java.util.regex.Pattern;

import static com.google.common.base.Preconditions.checkArgument;
import static io.airlift.api.responses.ApiException.badRequest;
import static java.util.Objects.requireNonNull;

class MultiPartReader
        implements Function<ContainerRequestContext, Object>
{
    private static final Logger log = Logger.get(MultiPartReader.class);

    private static final ValidationContext validationContext = new ValidationContext();

    private final Class<?> resourceType;
    private final JsonMapper jsonMapper;
    private final boolean resourceIsFirstItem;

    MultiPartReader(Type type, JsonMapper jsonMapper)
    {
        this.jsonMapper = requireNonNull(jsonMapper, "jsonMapper is null");
        resourceType = validationContext.extractGenericParameterAsClass(type, 0);
        checkArgument(resourceType.isRecord(), "type is not a record: %s", resourceType);
        resourceIsFirstItem = TypeToken.of(type).isSubtypeOf(ApiMultiPartFormWithResource.class);
    }

    @Override
    public Object apply(ContainerRequestContext containerRequest)
    {
        try {
            AbstractFileUpload<?, ?, ?> upload = new RequestContextFileUpload<>();
            FileItemInputIterator itemIterator = upload.getItemIterator(map(containerRequest));

            if (resourceIsFirstItem && itemIterator.hasNext()) {
                FileItemInput itemInput = itemIterator.next();
                Object resource = jsonMapper.readValue(itemInput.getInputStream(), resourceType);
                return new ApiMultiPartFormWithResource<>(resource, itemInputIterator(itemIterator));
            }

            return new ApiMultiPartForm<>(itemInputIterator(itemIterator));
        }
        catch (IOException | JacksonException e) {
            log.error(e, "Could not read multipart form");
            throw badRequest("Could not read multipart form. Details: %s".formatted(e.getMessage()));
        }
    }

    private Iterator<ItemInput> itemInputIterator(FileItemInputIterator itemIterator)
    {
        return new Iterator<>()
        {
            @Override
            public boolean hasNext()
            {
                try {
                    return itemIterator.hasNext();
                }
                catch (IOException e) {
                    log.error(e, "Could not check next item");
                    throw new UncheckedIOException(e);
                }
            }

            @Override
            public ItemInput next()
            {
                try {
                    return itemInput(itemIterator.next());
                }
                catch (IOException e) {
                    log.error(e, "Could not read next item");
                    throw new UncheckedIOException(e);
                }
            }
        };
    }

    private ItemInput itemInput(FileItemInput fileItemInput)
    {
        return new ItemInput()
        {
            @Override
            public String contentType()
            {
                return fileItemInput.getContentType();
            }

            @Override
            public Optional<String> header(String name)
            {
                return Optional.ofNullable(fileItemInput.getHeaders().getHeader(name));
            }

            @Override
            public Collection<String> headerNames()
            {
                return ImmutableSet.copyOf(fileItemInput.getHeaders().getHeaderNames());
            }

            @Override
            public InputStream inputStream()
                    throws IOException
            {
                return fileItemInput.getInputStream();
            }

            @Override
            public String name()
            {
                return fileItemInput.getFieldName();
            }

            @Override
            public Optional<String> fileName()
            {
                return Optional.ofNullable(fileItemInput.getName());
            }
        };
    }

    private RequestContext map(ContainerRequestContext containerRequest)
    {
        return new RequestContext()
        {
            private static final Pattern MULTIPART_RELATED =
                    Pattern.compile("^\\s*multipart/related.*", Pattern.CASE_INSENSITIVE);

            @Override
            public String getCharacterEncoding()
            {
                return Charset.defaultCharset().name();
            }

            @Override
            public Charset getCharset()
            {
                return Charset.defaultCharset();
            }

            @Override
            public long getContentLength()
            {
                return containerRequest.getLength();
            }

            @Override
            public String getContentType()
            {
                return containerRequest.getMediaType().toString();
            }

            @Override
            public InputStream getInputStream()
            {
                return containerRequest.getEntityStream();
            }

            @Override
            public boolean isMultipartRelated()
            {
                return MULTIPART_RELATED.matcher(getContentType()).matches();
            }
        };
    }

    private static final class RequestContextFileUpload<I extends FileItem<I>, F extends FileItemFactory<I>>
            extends AbstractFileUpload<RequestContext, I, F>
    {
        @Override
        public FileItemInputIterator getItemIterator(RequestContext request)
                throws IOException
        {
            return super.getItemIterator(request);
        }

        @Override
        public Map<String, List<I>> parseParameterMap(RequestContext request)
        {
            throw new UnsupportedOperationException();
        }

        @Override
        public List<I> parseRequest(RequestContext request)
        {
            throw new UnsupportedOperationException();
        }
    }
}
