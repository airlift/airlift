package io.airlift.opentelemetry;

import com.google.common.base.Splitter;
import com.google.common.collect.ImmutableList;

import java.util.List;
import java.util.Optional;

import static com.google.common.base.Preconditions.checkArgument;
import static com.google.common.collect.ImmutableList.toImmutableList;
import static io.airlift.opentelemetry.SpanFilterRule.ChildrenMode.DROP;
import static io.airlift.opentelemetry.SpanFilterRule.ChildrenMode.REPARENT;
import static java.util.Locale.ENGLISH;
import static java.util.Objects.requireNonNull;

record SpanFilterRule(Optional<Glob> scope, Glob name, ChildrenMode children)
{
    private static final String SCOPE_SEPARATOR = "=>";
    private static final String CHILDREN_OPTION = "children";
    private static final Splitter OPTION_SPLITTER = Splitter.on(';').trimResults();
    private static final Splitter GLOB_SPLITTER = Splitter.on('*');

    enum ChildrenMode
    {
        REPARENT,
        DROP,
    }

    SpanFilterRule
    {
        requireNonNull(scope, "scope is null");
        requireNonNull(name, "name is null");
        requireNonNull(children, "children is null");
    }

    SpanFilterRule(Optional<String> scopeGlob, String nameGlob, ChildrenMode children)
    {
        this(scopeGlob.map(Glob::new), new Glob(nameGlob), children);
    }

    static List<SpanFilterRule> parseAll(List<String> entries)
    {
        return entries.stream()
                .map(SpanFilterRule::parse)
                .collect(toImmutableList());
    }

    static SpanFilterRule parse(String entry)
    {
        List<String> parts = OPTION_SPLITTER.splitToList(entry);
        String target = parts.getFirst();

        Optional<String> scope = Optional.empty();
        String name = target;
        int separator = target.indexOf(SCOPE_SEPARATOR);
        if (separator >= 0) {
            scope = Optional.of(target.substring(0, separator).trim());
            name = target.substring(separator + SCOPE_SEPARATOR.length()).trim();
        }
        checkArgument(!name.isEmpty(), "Empty span name in span filter rule: %s", entry);
        checkArgument(scope.map(value -> !value.isEmpty()).orElse(true), "Empty scope in span filter rule: %s", entry);

        ChildrenMode children = null;
        for (String option : parts.subList(1, parts.size())) {
            int equals = option.indexOf('=');
            checkArgument(equals >= 0 && option.substring(0, equals).trim().equalsIgnoreCase(CHILDREN_OPTION), "Unknown option '%s' in span filter rule: %s", option, entry);
            checkArgument(children == null, "Duplicate option '%s' in span filter rule: %s", CHILDREN_OPTION, entry);
            children = parseChildren(option.substring(equals + 1).trim(), entry);
        }
        return new SpanFilterRule(scope, name, children == null ? REPARENT : children);
    }

    boolean matchesScope(String scope)
    {
        return this.scope.map(glob -> glob.matches(scope)).orElse(true);
    }

    boolean matchesName(String name)
    {
        return this.name.matches(name);
    }

    private static ChildrenMode parseChildren(String value, String entry)
    {
        return switch (value.toLowerCase(ENGLISH)) {
            case "reparent" -> REPARENT;
            case "drop" -> DROP;
            default -> throw new IllegalArgumentException("Invalid children mode '%s' in span filter rule: %s (valid values: reparent, drop)".formatted(value, entry));
        };
    }

    record Glob(String pattern, List<String> parts)
    {
        Glob
        {
            requireNonNull(pattern, "pattern is null");
            parts = ImmutableList.copyOf(parts);
        }

        Glob(String pattern)
        {
            this(pattern, GLOB_SPLITTER.splitToList(pattern));
        }

        boolean matches(String value)
        {
            if (parts.size() == 1) {
                return pattern.equals(value);
            }
            String first = parts.getFirst();
            String last = parts.getLast();
            if (!value.startsWith(first)) {
                return false;
            }
            int position = first.length();
            for (int i = 1; i < parts.size() - 1; i++) {
                String part = parts.get(i);
                int index = value.indexOf(part, position);
                if (index < 0) {
                    return false;
                }
                position = index + part.length();
            }
            return value.length() - last.length() >= position && value.endsWith(last);
        }
    }
}
