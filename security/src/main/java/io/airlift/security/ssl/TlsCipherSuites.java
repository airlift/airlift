package io.airlift.security.ssl;

import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;

public final class TlsCipherSuites
{
    private TlsCipherSuites() {}

    public static boolean anyIncludeMatchesNone(Collection<String> available, List<String> included)
    {
        for (String includePattern : included) {
            Pattern pattern = Pattern.compile(includePattern);
            boolean matched = false;
            for (String cipher : available) {
                if (pattern.matcher(cipher).matches()) {
                    matched = true;
                    break;
                }
            }
            if (!matched) {
                return true;
            }
        }
        return false;
    }

    public static List<String> expandAndFilter(
            Collection<String> available,
            List<String> included,
            List<String> excluded,
            String preferredTls13Cipher,
            String providerName)
    {
        List<Pattern> excludedPatterns = new ArrayList<>(excluded.size());
        for (String pattern : excluded) {
            excludedPatterns.add(Pattern.compile(pattern));
        }

        Collection<String> candidates;
        if (!included.isEmpty()) {
            Set<String> expanded = new LinkedHashSet<>();
            for (String includePattern : included) {
                Pattern pattern = Pattern.compile(includePattern);
                for (String cipher : available) {
                    if (pattern.matcher(cipher).matches()) {
                        expanded.add(cipher);
                    }
                }
            }
            candidates = expanded;
        }
        else {
            candidates = available;
        }

        List<String> filtered = new ArrayList<>(candidates.size());
        for (String cipher : candidates) {
            if (!matchesAny(cipher, excludedPatterns)) {
                filtered.add(cipher);
            }
        }
        if (filtered.isEmpty()) {
            throw new IllegalArgumentException(
                    "No supported TLS cipher suites remain after applying included=" + included + " and excluded=" + excluded + " for provider " + providerName);
        }
        if (included.isEmpty() && preferredTls13Cipher != null && filtered.remove(preferredTls13Cipher)) {
            filtered.addFirst(preferredTls13Cipher);
        }
        return filtered;
    }

    private static boolean matchesAny(String cipher, List<Pattern> patterns)
    {
        for (Pattern pattern : patterns) {
            if (pattern.matcher(cipher).matches()) {
                return true;
            }
        }
        return false;
    }
}
