package io.airlift.http.server;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;

public final class PercentDecoder
{
    private PercentDecoder() {}

    public static String decodePercent(String input)
    {
        if (input == null || input.indexOf('%') < 0) {
            return input;
        }
        int len = input.length();
        ByteArrayOutputStream bytes = new ByteArrayOutputStream(len);
        for (int i = 0; i < len; i++) {
            char c = input.charAt(i);
            if (c == '%' && i + 2 < len) {
                int hi = Character.digit(input.charAt(i + 1), 16);
                int lo = Character.digit(input.charAt(i + 2), 16);
                if (hi >= 0 && lo >= 0) {
                    bytes.write((hi << 4) | lo);
                    i += 2;
                    continue;
                }
            }
            if (c < 0x80) {
                bytes.write(c);
            }
            else {
                byte[] utf8 = String.valueOf(c).getBytes(StandardCharsets.UTF_8);
                bytes.write(utf8, 0, utf8.length);
            }
        }
        return bytes.toString(StandardCharsets.UTF_8);
    }

    public static String decodeQueryComponent(String input)
    {
        if (input == null || (input.indexOf('%') < 0 && input.indexOf('+') < 0)) {
            return input;
        }
        return decodePercent(input.indexOf('+') >= 0 ? input.replace('+', ' ') : input);
    }
}
