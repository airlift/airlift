package io.airlift.jaxrs.netty.routing;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;

import static java.util.Objects.requireNonNull;

public final class PathTemplate
        implements Comparable<PathTemplate>
{
    public record ParamGroup(String name, int groupIndex) {}

    public sealed interface Segment
            permits CatchAllSegment,
                    LiteralSegment,
                    ParamSegment,
                    RegexSegment
    {
        int priority();
    }

    public record LiteralSegment(String value)
            implements Segment
    {
        @Override
        public int priority()
        {
            return 4;
        }
    }

    public record ParamSegment(String paramName, Pattern regex)
            implements Segment
    {
        public boolean matches(String segment)
        {
            return regex == null || regex.matcher(segment).matches();
        }

        @Override
        public int priority()
        {
            return regex != null ? 2 : 1;
        }

        @Override
        public boolean equals(Object o)
        {
            if (this == o) {
                return true;
            }
            if (!(o instanceof ParamSegment other)) {
                return false;
            }
            String thisPattern = regex == null ? null : regex.pattern();
            String otherPattern = other.regex == null ? null : other.regex.pattern();
            return paramName.equals(other.paramName) && java.util.Objects.equals(thisPattern, otherPattern);
        }

        @Override
        public int hashCode()
        {
            return java.util.Objects.hash(paramName, regex == null ? null : regex.pattern());
        }
    }

    public record RegexSegment(Pattern pattern, List<ParamGroup> paramGroups)
            implements Segment
    {
        public List<String> paramNames()
        {
            return paramGroups.stream().map(ParamGroup::name).toList();
        }

        @Override
        public int priority()
        {
            return 3;
        }

        @Override
        public boolean equals(Object o)
        {
            if (this == o) {
                return true;
            }
            if (!(o instanceof RegexSegment other)) {
                return false;
            }
            return pattern.pattern().equals(other.pattern.pattern()) && paramGroups.equals(other.paramGroups);
        }

        @Override
        public int hashCode()
        {
            return java.util.Objects.hash(pattern.pattern(), paramGroups);
        }
    }

    public record CatchAllSegment(String paramName, Pattern regex)
            implements Segment
    {
        @Override
        public int priority()
        {
            return 0;
        }

        @Override
        public boolean equals(Object o)
        {
            if (this == o) {
                return true;
            }
            if (!(o instanceof CatchAllSegment other)) {
                return false;
            }
            return paramName.equals(other.paramName) && regex.pattern().equals(other.regex.pattern());
        }

        @Override
        public int hashCode()
        {
            return java.util.Objects.hash(paramName, regex.pattern());
        }
    }

    private record TemplateToken(int start, int end, String name, String regex) {}

    private final String template;
    private final List<Segment> segments;
    private final int literalChars;
    private final int customRegexCount;
    private final int paramCount;

    private PathTemplate(String template, List<Segment> segments, int literalChars, int customRegexCount, int paramCount)
    {
        this.template = template;
        this.segments = List.copyOf(segments);
        this.literalChars = literalChars;
        this.customRegexCount = customRegexCount;
        this.paramCount = paramCount;
    }

    public static PathTemplate parse(String classPath, String methodPath)
    {
        String combined = combinePaths(classPath, methodPath);
        List<String> rawSegments = splitSegments(combined);
        List<Segment> parsed = new ArrayList<>(rawSegments.size());
        int literalChars = 0;
        int customRegexCount = 0;
        int paramCount = 0;

        for (String raw : rawSegments) {
            List<TemplateToken> tokens = parseTokens(raw);
            if (tokens.isEmpty()) {
                parsed.add(new LiteralSegment(raw));
                literalChars += raw.length();
                continue;
            }
            // Entire segment is a single {name} or {name: regex}
            if (tokens.size() == 1 && tokens.getFirst().start() == 0 && tokens.getFirst().end() == raw.length()) {
                TemplateToken token = tokens.getFirst();
                paramCount++;
                if (token.regex() != null) {
                    customRegexCount++;
                    Pattern pattern = Pattern.compile(token.regex());
                    if (canMatchSlash(token.regex())) {
                        parsed.add(new CatchAllSegment(token.name(), pattern));
                    }
                    else {
                        parsed.add(new ParamSegment(token.name(), pattern));
                    }
                }
                else {
                    parsed.add(new ParamSegment(token.name(), null));
                }
            }
            else {
                // Composite segment like "prefix-{id:[0-9]{2}}.json"
                StringBuilder regexBuilder = new StringBuilder();
                List<ParamGroup> groups = new ArrayList<>();
                int lastEnd = 0;
                int nextGroupIndex = 1;
                for (TemplateToken token : tokens) {
                    if (token.start() > lastEnd) {
                        String lit = raw.substring(lastEnd, token.start());
                        literalChars += lit.length();
                        regexBuilder.append(Pattern.quote(lit));
                    }
                    String regexStr = token.regex() == null ? "[^/]+" : token.regex();
                    groups.add(new ParamGroup(token.name(), nextGroupIndex));
                    paramCount++;
                    if (token.regex() != null) {
                        customRegexCount++;
                    }
                    regexBuilder.append('(').append(regexStr).append(')');
                    nextGroupIndex += 1 + countCapturingGroups(regexStr);
                    lastEnd = token.end();
                }
                if (lastEnd < raw.length()) {
                    String lit = raw.substring(lastEnd);
                    literalChars += lit.length();
                    regexBuilder.append(Pattern.quote(lit));
                }
                parsed.add(new RegexSegment(Pattern.compile(regexBuilder.toString()), List.copyOf(groups)));
            }
        }
        return new PathTemplate(combined, parsed, literalChars, customRegexCount, paramCount);
    }

    private static List<TemplateToken> parseTokens(String raw)
    {
        List<TemplateToken> tokens = new ArrayList<>();
        int i = 0;
        int len = raw.length();
        while (i < len) {
            int open = raw.indexOf('{', i);
            if (open < 0) {
                break;
            }
            int close = findMatchingBrace(raw, open);
            if (close < 0) {
                throw new IllegalArgumentException("Unclosed URI template parameter in segment: " + raw);
            }
            String inner = raw.substring(open + 1, close);
            int colon = inner.indexOf(':');
            String name;
            String regex;
            if (colon >= 0) {
                name = inner.substring(0, colon).trim();
                regex = inner.substring(colon + 1).trim();
                if (regex.isEmpty()) {
                    throw new IllegalArgumentException("Empty regex in URI template parameter: " + raw);
                }
            }
            else {
                name = inner.trim();
                regex = null;
            }
            if (name.isEmpty()) {
                throw new IllegalArgumentException("Empty parameter name in URI template: " + raw);
            }
            for (int c = 0; c < name.length(); c++) {
                if (Character.isWhitespace(name.charAt(c))) {
                    throw new IllegalArgumentException("Invalid whitespace in URI template parameter name: " + raw);
                }
            }
            tokens.add(new TemplateToken(open, close + 1, name, regex));
            i = close + 1;
        }
        return tokens;
    }

    private static int findMatchingBrace(String s, int openIndex)
    {
        int depth = 0;
        boolean escaped = false;
        boolean inCharClass = false;
        for (int i = openIndex; i < s.length(); i++) {
            char c = s.charAt(i);
            if (escaped) {
                escaped = false;
                continue;
            }
            if (c == '\\') {
                escaped = true;
                continue;
            }
            if (c == '[' && depth > 0) {
                inCharClass = true;
                continue;
            }
            if (c == ']' && inCharClass) {
                inCharClass = false;
                continue;
            }
            if (!inCharClass) {
                if (c == '{') {
                    depth++;
                }
                else if (c == '}') {
                    depth--;
                    if (depth == 0) {
                        return i;
                    }
                }
            }
        }
        return -1;
    }

    private static int countCapturingGroups(String regex)
    {
        int count = 0;
        boolean escaped = false;
        boolean inCharClass = false;
        for (int i = 0; i < regex.length(); i++) {
            char c = regex.charAt(i);
            if (escaped) {
                escaped = false;
                continue;
            }
            if (c == '\\') {
                escaped = true;
                continue;
            }
            if (c == '[') {
                inCharClass = true;
                continue;
            }
            if (c == ']' && inCharClass) {
                inCharClass = false;
                continue;
            }
            if (!inCharClass && c == '(') {
                if (i + 1 < regex.length() && regex.charAt(i + 1) == '?') {
                    // Named group (?<name>...) is capturing; (?:...), (?=...), (?!...), (?<=...), (?<!...), (?i...) are non-capturing
                    if (i + 2 < regex.length() && regex.charAt(i + 2) == '<'
                            && i + 3 < regex.length()
                            && regex.charAt(i + 3) != '='
                            && regex.charAt(i + 3) != '!') {
                        count++;
                    }
                }
                else {
                    count++;
                }
            }
        }
        return count;
    }

    public String getTemplate()
    {
        return template;
    }

    public List<Segment> getSegments()
    {
        return segments;
    }

    public int getParamCount()
    {
        return paramCount;
    }

    public int getLiteralChars()
    {
        return literalChars;
    }

    @Override
    public int compareTo(PathTemplate other)
    {
        // Higher literalChars, higher paramCount, higher customRegexCount win first (JAX-RS §3.7.2)
        int cmp = Integer.compare(other.literalChars, this.literalChars);
        if (cmp != 0) {
            return cmp;
        }
        cmp = Integer.compare(other.customRegexCount, this.customRegexCount);
        if (cmp != 0) {
            return cmp;
        }
        return Integer.compare(other.paramCount, this.paramCount);
    }

    public static List<String> splitSegments(String path)
    {
        requireNonNull(path, "path is null");
        List<String> result = new ArrayList<>(4);
        int len = path.length();
        int i = 0;
        while (i < len) {
            while (i < len && path.charAt(i) == '/') {
                i++;
            }
            if (i >= len) {
                break;
            }
            int start = i;
            int braceDepth = 0;
            while (i < len && (path.charAt(i) != '/' || braceDepth > 0)) {
                char c = path.charAt(i);
                if (c == '{') {
                    braceDepth++;
                }
                else if (c == '}' && braceDepth > 0) {
                    braceDepth--;
                }
                i++;
            }
            result.add(path.substring(start, i));
        }
        return result;
    }

    private static String combinePaths(String classPath, String methodPath)
    {
        String c = normalize(classPath);
        String m = normalize(methodPath);
        if (c.isEmpty() && m.isEmpty()) {
            return "/";
        }
        if (c.isEmpty()) {
            return "/" + m;
        }
        if (m.isEmpty()) {
            return "/" + c;
        }
        return "/" + c + "/" + m;
    }

    private static String normalize(String path)
    {
        if (path == null) {
            return "";
        }
        String trimmed = path.trim();
        int start = 0;
        int end = trimmed.length();
        while (start < end && trimmed.charAt(start) == '/') {
            start++;
        }
        while (end > start && trimmed.charAt(end - 1) == '/') {
            end--;
        }
        return trimmed.substring(start, end);
    }

    private static boolean canMatchSlash(String regex)
    {
        return regex.contains(".*") || regex.contains(".+") || regex.contains("/");
    }

    @Override
    public String toString()
    {
        return template;
    }
}
