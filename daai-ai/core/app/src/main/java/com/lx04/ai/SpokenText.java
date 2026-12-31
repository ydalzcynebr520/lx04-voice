package com.lx04.ai;

/** String limits use the same UTF-16 units as the stock TTS entry point. */
final class SpokenText {
    static final int MAX_LENGTH = 1800;
    private static final String ENDINGS = "。！？!?；;\n…";

    private SpokenText() {}

    static String fit(String text) {
        return fit(text, MAX_LENGTH);
    }

    static String fit(String text, int limit) {
        if (text == null || limit <= 0) return "";
        if (text.length() <= limit) return text;
        int cut = limit - 1;
        for (int i = cut - 1; i >= 0; i--) {
            char c = text.charAt(i);
            if (ENDINGS.indexOf(c) >= 0 || (c == '.' && Character.isWhitespace(text.charAt(i + 1)))) {
                cut = i + 1;
                break;
            }
        }
        return prefix(text, cut) + "…";
    }

    static String prefix(String text, int limit) {
        if (text.length() <= limit) return text;
        int cut = limit;
        if (cut > 0 && Character.isHighSurrogate(text.charAt(cut - 1))) cut--;
        return text.substring(0, cut);
    }
}
