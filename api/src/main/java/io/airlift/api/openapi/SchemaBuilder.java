package io.airlift.api.openapi;

import com.google.common.collect.ImmutableList;
import com.google.common.reflect.TypeToken;
import io.airlift.api.ApiEnumValueResolver;
import io.airlift.api.ApiId;
import io.airlift.api.ApiResourceVersion;
import io.airlift.api.model.ModelPolyResource;
import io.airlift.api.model.ModelResource;
import io.airlift.api.model.ModelResourceModifier;
import io.airlift.api.model.ModelResourceType;
import io.airlift.api.openapi.OpenApiMetadata.OpenApiVersion;
import io.airlift.api.openapi.models.ArraySchema;
import io.airlift.api.openapi.models.BooleanSchema;
import io.airlift.api.openapi.models.DateSchema;
import io.airlift.api.openapi.models.DateTimeSchema;
import io.airlift.api.openapi.models.Discriminator;
import io.airlift.api.openapi.models.IntegerSchema;
import io.airlift.api.openapi.models.MapSchema;
import io.airlift.api.openapi.models.NumberSchema;
import io.airlift.api.openapi.models.Schema;
import io.airlift.api.openapi.models.StringSchema;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.lang.reflect.Type;
import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

import static io.airlift.api.ApiOpenApiTrait.USE_ONE_OF_DISCRIMINATORS;
import static io.airlift.api.internals.ApiJsonTypes.isApiJsonType;
import static io.airlift.api.internals.ApiJsonTypes.jacksonJsonType;
import static io.airlift.api.internals.Generics.extractGenericParameter;
import static io.airlift.api.internals.Strings.capitalize;
import static io.airlift.api.model.ModelResourceModifier.IS_ANY_OBJECT;
import static io.airlift.api.model.ModelResourceModifier.IS_UNWRAPPED;
import static io.airlift.api.model.ModelResourceModifier.MULTIPART_RESOURCE_IS_FIRST_ITEM;
import static io.airlift.api.model.ModelResourceModifier.RECURSIVE_REFERENCE;
import static io.airlift.api.openapi.OpenApiMetadata.TAG_MODEL_DEFINITIONS;
import static java.util.Comparator.comparing;
import static java.util.Objects.requireNonNull;
import static java.util.stream.Collectors.joining;

class SchemaBuilder
{
    private final Map<SchemaKey, Schema<?>> schemas;
    private final Map<Class<?>, Schema<?>> enumSchemas;
    private final Map<Class<?>, List<Schema<?>>> enumReferences;
    private final boolean enumsAsStrings;
    private final ApiEnumValueResolver enumValueResolver;
    private final String schemaTag;
    private final Map<Type, ModelResource> typeToResourceCache;
    private final Map<String, Schema<?>> ofSchemas;
    private final Map<SchemaKey, String> activeSchemaNames;
    private final Map<Type, String> activeTypeNames;
    private final boolean refSiblingsAllowed;

    SchemaBuilder(boolean enumsAsStrings, ApiEnumValueResolver enumValueResolver)
    {
        this(enumsAsStrings, enumValueResolver, OpenApiVersion.OPENAPI_3_0_1);
    }

    SchemaBuilder(boolean enumsAsStrings, ApiEnumValueResolver enumValueResolver, OpenApiVersion openApiVersion)
    {
        this(TAG_MODEL_DEFINITIONS, new LinkedHashMap<>(), new LinkedHashMap<>(), new LinkedHashMap<>(), enumsAsStrings, enumValueResolver, new LinkedHashMap<>(), new LinkedHashMap<>(), new LinkedHashMap<>(), new LinkedHashMap<>(), openApiVersion == OpenApiVersion.OPENAPI_3_2_0);
    }

    private SchemaBuilder(String schemaTag, Map<SchemaKey, Schema<?>> schemas, Map<Class<?>, Schema<?>> enumSchemas, Map<Class<?>, List<Schema<?>>> enumReferences, boolean enumsAsStrings, ApiEnumValueResolver enumValueResolver, Map<Type, ModelResource> typeToResourceCache, Map<String, Schema<?>> ofSchemas, Map<SchemaKey, String> activeSchemaNames, Map<Type, String> activeTypeNames, boolean refSiblingsAllowed)
    {
        this.refSiblingsAllowed = refSiblingsAllowed;
        this.schemaTag = requireNonNull(schemaTag, "schemaTag is null");
        // don't copy
        this.schemas = requireNonNull(schemas, "schemas is null");
        this.enumSchemas = requireNonNull(enumSchemas, "enumSchemas is null");
        this.enumReferences = requireNonNull(enumReferences, "enumReferences is null");  // don't copy
        this.enumsAsStrings = enumsAsStrings;
        this.enumValueResolver = requireNonNull(enumValueResolver, "enumValueResolver is null");
        this.typeToResourceCache = requireNonNull(typeToResourceCache, "typeToResourceCache is null");  // don't copy
        this.ofSchemas = requireNonNull(ofSchemas, "ofSchemas is null");  // don't copy
        this.activeSchemaNames = requireNonNull(activeSchemaNames, "activeSchemaNames is null");  // don't copy
        this.activeTypeNames = requireNonNull(activeTypeNames, "activeTypeNames is null");  // don't copy
    }

    @SuppressWarnings("SameParameterValue")
    SchemaBuilder withSchemaTag(String schemaTag)
    {
        return new SchemaBuilder(schemaTag, schemas, enumSchemas, enumReferences, enumsAsStrings, enumValueResolver, typeToResourceCache, ofSchemas, activeSchemaNames, activeTypeNames, refSiblingsAllowed);
    }

    private record SchemaKey(Optional<String> parent, Type containerType, ModelResourceType resourceType, BuildSchemaMode mode)
    {
        private SchemaKey
        {
            requireNonNull(parent, "parent is null");
            requireNonNull(containerType, "containerType is null");
            requireNonNull(resourceType, "resourceType is null");
            requireNonNull(mode, "mode is null");
        }
    }

    enum BuildSchemaMode
    {
        STANDARD(""),
        PATCH("Patch"),
        OF(""),
        OF_PATCH("");

        private final String suffix;

        boolean isStandard()
        {
            return (this == STANDARD) || (this == OF);
        }

        boolean isPartialPatch()
        {
            return (this == PATCH) || (this == OF_PATCH);
        }

        boolean isOf()
        {
            return (this == OF) || (this == OF_PATCH);
        }

        BuildSchemaMode(String suffix)
        {
            this.suffix = suffix;
        }
    }

    Collection<Schema<?>> build()
    {
        nameEnumSchemas();
        return withMissingRefs();
    }

    // Enum components are named once every resource schema is known: a resource always keeps its own
    // name, and an enum whose simple name a resource holds becomes "<Name>Enum", so published names do not
    // depend on the order in which the model was traversed. The recorded references are updated in place.
    private void nameEnumSchemas()
    {
        Set<String> usedNames = new HashSet<>();
        schemas.values().stream().map(Schema::getName).forEach(usedNames::add);
        ofSchemas.keySet().forEach(usedNames::add);
        // enums sharing a simple name are named in class name order, not in the order they were met
        List<Class<?>> enumClasses = enumSchemas.keySet().stream()
                .sorted(comparing(Class::getName))
                .toList();
        for (Class<?> clazz : enumClasses) {
            String baseName = clazz.getSimpleName();
            String name = baseName;
            if (usedNames.contains(name)) {
                name = baseName + "Enum";
            }
            if (usedNames.contains(name) && clazz.getEnclosingClass() != null) {
                name = clazz.getEnclosingClass().getSimpleName() + baseName;
            }
            for (int index = 2; usedNames.contains(name); index++) {
                name = baseName + "Enum" + index;
            }
            usedNames.add(name);
            enumSchemas.get(clazz).setName(name);
            String finalName = name;
            enumReferences.getOrDefault(clazz, List.of()).forEach(reference -> reference.$ref(finalName));
        }
    }

    Schema<?> buildMultiPartForm(ModelResource modelResource, BuildSchemaMode mode)
    {
        Schema<?> schema = new Schema<>().type("object");

        if (modelResource.modifiers().contains(MULTIPART_RESOURCE_IS_FIRST_ITEM)) {
            schema.addProperty(modelResource.name(), buildSchema(modelResource, mode));
            schema.addRequiredItem(modelResource.name());
        }

        schema.addProperty("files", new ArraySchema().items(new Schema<>().type("string").format("binary")).description("The files to upload"));

        return schema;
    }

    Schema<?> buildSchema(ModelResource modelResource, BuildSchemaMode mode)
    {
        if (modelResource.modifiers().contains(RECURSIVE_REFERENCE)) {
            ModelResource referencedModelResource = typeToResourceCache.get(modelResource.type());
            requireNonNull(referencedModelResource, "referencedModelResource could not be found for: " + modelResource.type());
            String referencedName = activeTypeNames.get(modelResource.type());
            if (referencedName == null) {
                referencedName = schemaName(referencedModelResource, mode, Optional.empty());
            }

            // recursive references are always lists
            return asList(modelResource, asRef(new Schema<>().name(referencedName)));
        }

        String activeName = activeSchemaNames.get(schemaKey(modelResource, mode, Optional.empty()));
        if (activeName != null) {
            return asRef(new Schema<>().name(activeName));
        }

        typeToResourceCache.putIfAbsent(modelResource.type(), modelResource);

        Schema<?> schema = schemas.get(new SchemaKey(Optional.empty(), modelResource.containerType(), modelResource.resourceType(), mode));
        if (schema == null) {
            schema = switch (modelResource.resourceType()) {
                case LIST -> modelResource.modifiers().contains(IS_ANY_OBJECT)
                        ? buildAnyObjectContainerSchema(modelResource)
                        : asList(modelResource, buildSchema(modelResource.asContainedResourceType(ModelResourceType.RESOURCE), mode));
                case MAP -> modelResource.modifiers().contains(IS_ANY_OBJECT)
                        ? buildAnyObjectContainerSchema(modelResource)
                        : new MapSchema().description(adjustedDescription(modelResource)).additionalProperties(buildSchema(modelResource.asContainedResourceType(ModelResourceType.RESOURCE), mode));
                case PAGINATED_RESULT -> buildPaginatedSchema(modelResource);
                case JSON -> buildApiJsonSchema(modelResource);
                default -> modelResource.modifiers().contains(IS_ANY_OBJECT)
                        ? new Schema<>().description(adjustedDescription(modelResource))
                        : buildBasicOrResourceSchema(modelResource, mode);
            };
        }
        else {
            schema = asRef(schema);
        }
        return schema;
    }

    @SuppressWarnings("unchecked")
    private Schema<?> asList(ModelResource modelResource, Schema<?> schema)
    {
        return new ArraySchema().description(adjustedDescription(modelResource)).items(schema);
    }

    private Schema<?> buildAnyObjectContainerSchema(ModelResource modelResource)
    {
        return buildAnyObjectContainerSchema(modelResource.containerType())
                .description(adjustedDescription(modelResource));
    }

    private Schema<?> buildAnyObjectContainerSchema(Type type)
    {
        TypeToken<?> typeToken = TypeToken.of(type);
        if (typeToken.isSubtypeOf(Collection.class)) {
            return new ArraySchema().items(buildAnyObjectContainerSchema(extractGenericParameter(typeToken.getType(), 0)));
        }
        if (typeToken.isSubtypeOf(Map.class)) {
            return new MapSchema().additionalProperties(buildAnyObjectContainerSchema(extractGenericParameter(typeToken.getType(), 1)));
        }
        return new Schema<>();
    }

    Optional<Schema<?>> buildBasicSchema(Class<?> clazz)
    {
        Schema<?> schema = null;
        if (boolean.class.isAssignableFrom(clazz)) {
            schema = new BooleanSchema().nullable(false);
        }
        else if (int.class.isAssignableFrom(clazz)) {
            schema = new IntegerSchema().nullable(false);
        }
        else if (long.class.isAssignableFrom(clazz)) {
            schema = new IntegerSchema().format("int64").nullable(false);
        }
        else if (double.class.isAssignableFrom(clazz) || BigDecimal.class.isAssignableFrom(clazz)) {
            schema = new NumberSchema().format("double").nullable(false);
        }
        else if (ApiResourceVersion.class.isAssignableFrom(clazz)) {
            schema = new StringSchema();
        }
        else if (String.class.isAssignableFrom(clazz) || ApiId.class.isAssignableFrom(clazz) || UUID.class.isAssignableFrom(clazz)) {
            schema = new StringSchema();
        }
        else if (Instant.class.isAssignableFrom(clazz)) {
            schema = new DateTimeSchema();
        }
        else if (LocalDate.class.isAssignableFrom(clazz)) {
            schema = new DateSchema();
        }
        else if (Enum.class.isAssignableFrom(clazz)) {
            schema = buildEnum(clazz);
        }
        return Optional.ofNullable(schema);
    }

    private List<Schema<?>> withMissingRefs()
    {
        List<Schema<?>> localSchemas = new ArrayList<>(schemas.values());
        localSchemas.addAll(enumSchemas.values());

        // of/allOf schemas do not add the sub-schema to the main schema list because they get merged with the
        // parent. See the buildResourceSchema() method and the line "if (mode.isOf())".
        // However, recursive references may exist to these sub-schemas and the schemas may not
        // have been added anywhere else. So, add in any missing referenced allOf/of schemas here.
        Map<String, Schema<?>> localOfSchemas = new LinkedHashMap<>(ofSchemas);
        // remove any allOf/of schemas that are already included
        schemas.values().stream().map(Schema::getName).forEach(localOfSchemas::remove);

        Set<Schema<?>> visited = Collections.newSetFromMap(new IdentityHashMap<>());
        List.copyOf(localSchemas).forEach(schema -> addReferencedOfSchemas(schema, localOfSchemas, localSchemas, visited));

        return localSchemas;
    }

    private void addReferencedOfSchemas(Schema<?> schema, Map<String, Schema<?>> localOfSchemas, List<Schema<?>> localSchemas, Set<Schema<?>> visited)
    {
        if ((schema == null) || !visited.add(schema)) {
            return;
        }

        addReferencedOfSchema(schema.get$ref(), localOfSchemas, localSchemas, visited);
        if (schema.getProperties() != null) {
            schema.getProperties().values().forEach(property -> addReferencedOfSchemas(property, localOfSchemas, localSchemas, visited));
        }
        addReferencedOfSchemas(schema.getItems(), localOfSchemas, localSchemas, visited);
        if (schema.getAdditionalProperties() instanceof Schema<?> additionalProperties) {
            addReferencedOfSchemas(additionalProperties, localOfSchemas, localSchemas, visited);
        }
        if (schema.getAllOf() != null) {
            schema.getAllOf().forEach(item -> addReferencedOfSchemas(item, localOfSchemas, localSchemas, visited));
        }
        if (schema.getAnyOf() != null) {
            schema.getAnyOf().forEach(item -> addReferencedOfSchemas(item, localOfSchemas, localSchemas, visited));
        }
        if (schema.getOneOf() != null) {
            schema.getOneOf().forEach(item -> addReferencedOfSchemas(item, localOfSchemas, localSchemas, visited));
        }
        if ((schema.getDiscriminator() != null) && (schema.getDiscriminator().getMapping() != null)) {
            schema.getDiscriminator().getMapping().values().forEach(ref -> addReferencedOfSchema(ref, localOfSchemas, localSchemas, visited));
        }
        addReferencedOfSchemas(schema.getContentSchema(), localOfSchemas, localSchemas, visited);
    }

    private void addReferencedOfSchema(String ref, Map<String, Schema<?>> localOfSchemas, List<Schema<?>> localSchemas, Set<Schema<?>> visited)
    {
        String prefix = "#/components/schemas/";
        if ((ref == null) || !ref.startsWith(prefix)) {
            return;
        }

        Schema<?> referencedSchema = localOfSchemas.remove(ref.substring(prefix.length()));
        if (referencedSchema != null) {
            localSchemas.add(referencedSchema);
            addReferencedOfSchemas(referencedSchema, localOfSchemas, localSchemas, visited);
        }
    }

    private Schema<?> buildEnum(Class<?> clazz)
    {
        Schema<?> enumSchema = enumSchemas.get(clazz);
        if (enumSchema == null) {
            StringSchema stringSchema = new StringSchema();
            // provisional; the final name is assigned in nameEnumSchemas() once every resource name is known
            stringSchema.name(clazz.getSimpleName());
            stringSchema.tags(ImmutableList.of(schemaTag));
            if (!enumsAsStrings) {
                enumValueResolver.values(clazz).forEach(stringSchema::addEnumItem);
            }
            enumSchemas.put(clazz, stringSchema);
            enumSchema = stringSchema;
        }
        Schema<?> reference = asRef(enumSchema);
        enumReferences.computeIfAbsent(clazz, _ -> new ArrayList<>()).add(reference);
        return reference;
    }

    private static String resourceName(ModelResource modelResource)
    {
        return modelResource.openApiName().orElseGet(modelResource::name);
    }

    private Schema<?> buildPaginatedSchema(ModelResource modelResource)
    {
        ModelResource resultResource = modelResource.asContainedResourceType(ModelResourceType.LIST);
        Optional<String> prefix = Optional.of("Paginated");
        SchemaKey nameKey = schemaKey(resultResource, BuildSchemaMode.STANDARD, prefix);
        String name = schemaName(resultResource, BuildSchemaMode.STANDARD, prefix);
        boolean reserved = activeSchemaNames.putIfAbsent(nameKey, name) == null;
        try {
            Schema<?> modelSchema = buildSchema(resultResource, BuildSchemaMode.STANDARD);
            Schema<?> schema = newNamedSchema(name);
            schema.addProperty("nextPageToken", new StringSchema().description("The next page token to use or \"\" if there are no more pages."));
            schema.addProperty("result", modelSchema.description("A page of results."));
            schemas.put(new SchemaKey(Optional.empty(), modelResource.containerType(), modelResource.resourceType(), BuildSchemaMode.STANDARD), schema);
            return asRef(schema);
        }
        finally {
            if (reserved) {
                activeSchemaNames.remove(nameKey);
            }
        }
    }

    private String schemaName(ModelResource modelResource, BuildSchemaMode mode, Optional<String> prefix)
    {
        String activeName = activeSchemaNames.get(schemaKey(modelResource, mode, prefix));
        if (activeName != null) {
            return activeName;
        }

        StringBuilder builder = new StringBuilder();
        prefix.ifPresent(builder::append);
        builder.append(capitalize(resourceName(modelResource)));
        builder.append(mode.suffix);
        return uniqueSchemaName(builder.toString());
    }

    private String uniqueSchemaName(String baseName)
    {
        // enum components are named after the resources (see nameEnumSchemas), so they never take a resource's name
        Set<String> usedNames = new HashSet<>();
        schemas.values().stream().map(Schema::getName).forEach(usedNames::add);
        usedNames.addAll(activeSchemaNames.values());

        String name = baseName;
        for (int index = 2; usedNames.contains(name); index++) {
            name = baseName + index;
        }
        return name;
    }

    private static SchemaKey schemaKey(ModelResource modelResource, BuildSchemaMode mode, Optional<String> parent)
    {
        BuildSchemaMode canonicalMode = mode.isPartialPatch() ? BuildSchemaMode.PATCH : BuildSchemaMode.STANDARD;
        return new SchemaKey(parent, modelResource.containerType(), modelResource.resourceType(), canonicalMode);
    }

    private Schema<?> asRef(Schema<?> schema)
    {
        return new Schema<>().$ref(schema.getName());
    }

    private Schema<?> buildBasicOrResourceSchema(ModelResource modelResource, BuildSchemaMode mode)
    {
        return buildBasicSchema(modelResource)
                .or(() -> buildApiJsonSchemaIfPresent(modelResource))
                .orElseGet(() -> buildResourceSchema(modelResource, mode));
    }

    private Schema<?> buildResourceSchema(ModelResource modelResource, BuildSchemaMode mode)
    {
        // prime the cache early to handle recursive references to themselves - Issue 1689
        typeToResourceCache.putIfAbsent(modelResource.type(), modelResource);

        if (modelResource.jsonValueResource().isPresent()) {
            return buildJsonValueResourceSchema(modelResource, modelResource.jsonValueResource().orElseThrow(), mode);
        }

        Optional<String> prefix = Optional.empty();
        SchemaKey nameKey = schemaKey(modelResource, mode, prefix);
        String name = schemaName(modelResource, mode, prefix);
        boolean reserved = activeSchemaNames.putIfAbsent(nameKey, name) == null;
        boolean typeReserved = activeTypeNames.putIfAbsent(modelResource.type(), name) == null;
        try {
            Schema<?> schema = newNamedSchema(name).description(adjustedDescription(modelResource));
            return buildResourceSchema(schema, modelResource, mode);
        }
        finally {
            if (reserved) {
                activeSchemaNames.remove(nameKey);
            }
            if (typeReserved) {
                activeTypeNames.remove(modelResource.type());
            }
        }
    }

    private Schema<?> buildJsonValueResourceSchema(ModelResource modelResource, ModelResource jsonValueResource, BuildSchemaMode mode)
    {
        Optional<String> prefix = Optional.empty();
        SchemaKey nameKey = schemaKey(modelResource, mode, prefix);
        String name = schemaName(modelResource, mode, prefix);
        boolean reserved = activeSchemaNames.putIfAbsent(nameKey, name) == null;
        boolean typeReserved = activeTypeNames.putIfAbsent(modelResource.type(), name) == null;
        try {
            Schema<?> valueSchema = buildSchema(jsonValueResource, mode);
            Schema<?> schema = asNamedJsonValueSchema(valueSchema, name, adjustedDescription(modelResource));

            if (mode.isOf()) {
                ofSchemas.put(schema.getName(), schema);
                return schema;
            }

            schemas.put(new SchemaKey(Optional.empty(), modelResource.containerType(), modelResource.resourceType(), mode), schema);
            return asRef(schema);
        }
        finally {
            if (reserved) {
                activeSchemaNames.remove(nameKey);
            }
            if (typeReserved) {
                activeTypeNames.remove(modelResource.type());
            }
        }
    }

    private Schema<?> asNamedJsonValueSchema(Schema<?> valueSchema, String name, String description)
    {
        if (valueSchema.get$ref() != null) {
            return newNamedSchema(name)
                    .description(description)
                    .addAllOfItem(valueSchema);
        }
        return valueSchema
                .name(name)
                .tags(ImmutableList.of(schemaTag))
                .description(description);
    }

    private Schema<?> buildResourceSchema(Schema<?> schema, ModelResource modelResource, BuildSchemaMode mode)
    {
        modelResource.polyResource().ifPresentOrElse(polyResource -> buildPolySchema(schema, polyResource, mode), () -> modelResource.components()
                .stream()
                .filter(component -> mode.isStandard() || !ModelResourceModifier.hasReadOnly(component.modifiers()))
                .forEach(component -> buildComponentSchema(mode, schema, component)));

        if (mode.isOf()) {
            // we don't save allOf/of schemas. They get merged with the parent.
            // However, keep track of them in case there are recursive references to them
            // that need to be added prior to building.
            ofSchemas.put(schema.getName(), schema);
            return schema;
        }

        schemas.put(new SchemaKey(Optional.empty(), modelResource.containerType(), modelResource.resourceType(), mode), schema);
        return asRef(schema);
    }

    private void buildComponentSchema(BuildSchemaMode mode, Schema<?> schema, ModelResource component)
    {
        if (component.modifiers().contains(IS_UNWRAPPED)) {
            if ((component.resourceType() == ModelResourceType.LIST) && component.jsonValueResource().isPresent()) {
                buildUnwrappedJsonValueListComponentSchema(mode, schema, component);
            }
            else {
                buildResourceSchema(schema, component, ofMode(mode));
            }
        }
        else {
            Schema<?> componentSchema = buildSchema(component, mode);
            boolean nullable = mode.isPartialPatch() && component.modifiers().contains(ModelResourceModifier.OPTIONAL);
            schema.addProperty(component.name(), nullable ? nullableProperty(componentSchema) : describedProperty(componentSchema));
            if (!mode.isPartialPatch() && !component.modifiers().contains(ModelResourceModifier.OPTIONAL)) {
                schema.addRequiredItem(component.name());
            }
        }
    }

    // OpenAPI 3.0 consumers ignore sibling keys of $ref, so a described property that is a reference (an enum)
    // wraps the reference in allOf there; 3.2 allows the description beside the reference
    private Schema<?> describedProperty(Schema<?> property)
    {
        if (refSiblingsAllowed || property.get$ref() == null || property.getDescription() == null || property.getDescription().isEmpty()) {
            return property;
        }
        String description = property.getDescription();
        property.description(null);
        return new Schema<>().addAllOfItem(property).description(description);
    }

    private Schema<?> nullableProperty(Schema<?> property)
    {
        if (!refSiblingsAllowed && (property.get$ref() == null)) {
            return property.nullable(true);
        }
        String description = property.getDescription();
        property.description(null);
        return new Schema<>().addAnyOfItem(property).addAnyOfItem(nullSchema()).description(description);
    }

    private Schema<?> nullSchema()
    {
        if (refSiblingsAllowed) {
            return new Schema<>().type("null");
        }
        Schema<Object> nullSchema = new Schema<>();
        nullSchema.setType("string");
        nullSchema.setNullable(true);
        nullSchema.addEnumItemObject(null);
        return nullSchema;
    }

    private void buildUnwrappedJsonValueListComponentSchema(BuildSchemaMode mode, Schema<?> schema, ModelResource component)
    {
        ModelResource jsonValueResource = component.jsonValueResource().orElseThrow();
        Schema<?> componentSchema = asList(jsonValueResource, buildSchema(jsonValueResource, mode));
        schema.addProperty(jsonValueResource.name(), componentSchema);
        if (!mode.isPartialPatch() && !component.modifiers().contains(ModelResourceModifier.OPTIONAL)) {
            schema.addRequiredItem(jsonValueResource.name());
        }
    }

    private Optional<Schema<?>> buildBasicSchema(ModelResource modelResource)
    {
        Class<?> rawType = TypeToken.of(modelResource.type()).getRawType();
        Optional<Schema<?>> schema = buildBasicSchema(rawType);
        schema.ifPresent(s -> s.description(adjustedDescription(modelResource)));
        if (Enum.class.isAssignableFrom(rawType)) {
            describeEnumSchema(rawType, modelResource);
        }
        return schema;
    }

    // Enum properties reference a shared component schema. OpenAPI 3.0 consumers ignore sibling keys of
    // $ref, so the enum value documentation must also live on the component schema they resolve.
    private void describeEnumSchema(Class<?> clazz, ModelResource modelResource)
    {
        Schema<?> enumSchema = enumSchemas.get(clazz);
        if ((enumSchema != null) && (enumSchema.getDescription() == null)) {
            enumValueDescriptions(modelResource).ifPresent(enumSchema::description);
        }
    }

    private Optional<Schema<?>> buildApiJsonSchemaIfPresent(ModelResource modelResource)
    {
        return Optional.of(modelResource)
                .filter(resource -> isApiJsonType(resource.type()))
                .map(this::buildApiJsonSchema);
    }

    private Schema<?> buildApiJsonSchema(ModelResource modelResource)
    {
        Schema<?> schema = buildApiJsonSchema(TypeToken.of(modelResource.type()).getRawType());
        return schema.description(adjustedDescription(modelResource));
    }

    private static Schema<?> buildApiJsonSchema(Class<?> clazz)
    {
        Class<?> jsonType = jacksonJsonType(clazz);
        if (ObjectNode.class.isAssignableFrom(jsonType)) {
            return new MapSchema().additionalProperties(true);
        }
        if (ArrayNode.class.isAssignableFrom(jsonType)) {
            return new ArraySchema().items(new Schema<>());
        }
        if (JsonNode.class.isAssignableFrom(jsonType)) {
            return new Schema<>().nullable(true);
        }
        throw new IllegalArgumentException("Unsupported ApiJson type: " + clazz.getName());
    }

    private void buildPolySchema(Schema<?> schema, ModelPolyResource polyResource, BuildSchemaMode mode)
    {
        if (polyResource.openApiTraits().contains(USE_ONE_OF_DISCRIMINATORS)) {
            buildSimplePolySchema(schema, polyResource, mode);
        }
        else {
            buildAllOfPolySchema(schema, polyResource, mode);
        }
    }

    private void buildAllOfPolySchema(Schema<?> schema, ModelPolyResource polyResource, BuildSchemaMode mode)
    {
        // add the discriminator key property to the main schema
        schema.addProperty(polyResource.key(), new StringSchema());
        schema.addRequiredItem(polyResource.key());

        // add the discriminator itself to the main schema
        Discriminator discriminator = new Discriminator().propertyName(polyResource.key());
        schema.discriminator(discriminator);

        // need to use asRef(schema) because it hasn't been added yet
        Schema<?> mainSchemaAsRef = asRef(schema);

        polyResource.subResources().forEach(subResource -> {
            // build the sub-resource but don't save it
            Schema<?> allOfSchema = buildBasicOrResourceSchema(subResource, ofMode(mode));

            // create the sub-schema which will have allOf refs to the main schema and the contents of the allOf schema
            Schema<?> subSchema = newNamedSchema(schemaName(subResource, mode, Optional.of(schema.getName())));
            subSchema.addAllOfItem(mainSchemaAsRef);
            subSchema.addAllOfItem(allOfSchema);

            // add a mapping in the discriminator - always use the subresource name and not the OpenAPI override
            discriminator.mapping(subResource.name(), asRef(subSchema).get$ref());

            ofSchemas.put(subSchema.getName(), subSchema);

            // save the sub-schema
            schemas.put(new SchemaKey(Optional.of(schema.getName()), subResource.containerType(), subResource.resourceType(), mode), subSchema);
        });
    }

    @SuppressWarnings("rawtypes")
    private void buildSimplePolySchema(Schema<?> schema, ModelPolyResource polyResource, BuildSchemaMode mode)
    {
        // add the discriminator to the main schema
        Discriminator discriminator = new Discriminator().propertyName(polyResource.key());
        schema.discriminator(discriminator);

        polyResource.subResources().forEach(subResource -> {
            Schema<?> ofSchema = buildBasicOrResourceSchema(subResource, ofMode(mode));

            // per OpenApi requirements, the first property of the sub-schema must be the discriminator key property as an enum with a single value of the sub-resource name.
            LinkedHashMap<String, Schema> properties = (ofSchema.getProperties() != null) ? new LinkedHashMap<>(ofSchema.getProperties()) : new LinkedHashMap<>();
            properties.putFirst(polyResource.key(), new StringSchema().addEnumItem(subResource.name()));
            ofSchema.setProperties(properties);
            ofSchema.addRequiredItem(polyResource.key());

            // add a mapping in the discriminator - always use the sub-resource name and not the OpenAPI override
            discriminator.mapping(subResource.name(), asRef(ofSchema).get$ref());
            schema.addOneOfItem(asRef(ofSchema));

            // save the sub-schema
            schemas.put(new SchemaKey(Optional.of(schema.getName()), subResource.containerType(), subResource.resourceType(), mode), ofSchema);
        });
    }

    private Schema<?> newNamedSchema(String name)
    {
        return new Schema<>().name(name).tags(ImmutableList.of(schemaTag));
    }

    private BuildSchemaMode ofMode(BuildSchemaMode currentMode)
    {
        return switch (currentMode) {
            case STANDARD -> BuildSchemaMode.OF;
            case PATCH -> BuildSchemaMode.OF_PATCH;
            case OF, OF_PATCH -> currentMode;
        };
    }

    private String adjustedDescription(ModelResource modelResource)
    {
        String description = modelResource.description();
        if (ModelResourceModifier.hasReadOnly(modelResource.modifiers())) {
            description += " (read only)";    // Swagger UI removes read only fields which is not what we want
        }
        return description + enumValueDescriptions(modelResource).map(enumValueDescriptions -> "\n" + enumValueDescriptions + "\n").orElse("");
    }

    private static Optional<String> enumValueDescriptions(ModelResource modelResource)
    {
        return modelResource.enumDescriptions().map(enumDescriptions ->
                enumDescriptions.entrySet().stream()
                        .map(entry -> "<li><code>\"%s\"</code>: %s</li>".formatted(entry.getKey(), entry.getValue()))
                        .collect(joining("\n", "<ul>", "</ul>")));
    }
}
