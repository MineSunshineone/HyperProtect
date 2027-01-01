package net.coreprotect.utility;

import java.net.URI;
import java.net.URISyntaxException;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public final class ChatComponentParser {

    public static final char COLOR_CHAR = '\u00A7';
    public static final Pattern URL_PATTERN = Pattern.compile("(?i)\\b((?:https?://[a-z0-9.-]+|www\\.[a-z0-9-]+(?:\\.[a-z0-9-]+)+)(?::\\d+)?(?:[/?#][^\\s§]*)?)");
    private static final String TRAILING_URL_PUNCTUATION = ".,;:!?]}\"'>";

    private record StyleToken(int advance, LegacyStyle nextStyle, boolean updateStyle) {
    }

    private ChatComponentParser() {
        throw new IllegalStateException("Utility class");
    }

    public static void parseComponentMessage(String string, String bypass, boolean linkUrls, ComponentSink sink) {
        StringBuilder builder = new StringBuilder();
        LegacyStyle currentStyle = LegacyStyle.EMPTY;
        Matcher matcher = Util.tagParser.matcher(string);
        while (matcher.find()) {
            String value = matcher.group(1);
            if (value != null) {
                if (builder.length() > 0) {
                    currentStyle = appendLegacyText(Chat.unescapeComponentTags(builder.toString()), linkUrls, currentStyle, true, sink);
                    builder.setLength(0);
                }
                if (!dispatchComponentTag(value, currentStyle, sink)) {
                    appendLiteralTag(builder, value);
                }
            }
            else {
                builder.append(matcher.group(2));
            }
        }

        if (builder.length() > 0) {
            currentStyle = appendLegacyText(Chat.unescapeComponentTags(builder.toString()), linkUrls, currentStyle, true, sink);
        }

        if (bypass != null) {
            sink.appendBypass(bypass, currentStyle.strikethrough());
        }
    }

    private static void appendLiteralTag(StringBuilder builder, String value) {
        builder.append(Chat.COMPONENT_TAG_OPEN).append(value).append(Chat.COMPONENT_TAG_CLOSE);
    }

    private static boolean dispatchComponentTag(String value, LegacyStyle currentStyle, ComponentSink sink) {
        int firstPipe = value.indexOf('|');
        if (firstPipe <= 0) {
            return false;
        }

        String tagType = value.substring(0, firstPipe);
        String payload = value.substring(firstPipe + 1);
        if (tagType.equals(Chat.COMPONENT_COMMAND) || tagType.equals(Chat.COMPONENT_CLICK)) {
            return dispatchCommandTag(payload, tagType.equals(Chat.COMPONENT_COMMAND), sink);
        }
        if (tagType.equals(Chat.COMPONENT_POPUP)) {
            return dispatchPopupTag(payload, sink);
        }
        if (tagType.equals(Chat.COMPONENT_TRANSLATE)) {
            return dispatchTranslateTag(payload, currentStyle, sink);
        }
        if (tagType.equals(Chat.COMPONENT_SUGGEST)) {
            return dispatchSuggestTag(payload, currentStyle, sink);
        }
        return false;
    }

    private static boolean dispatchCommandTag(String payload, boolean showHover, ComponentSink sink) {
        String[] parts = payload.split("\\|", 2);
        if (parts.length != 2) {
            return false;
        }
        sink.appendCommand(parts[0], parts[1], showHover);
        return true;
    }

    private static boolean dispatchPopupTag(String payload, ComponentSink sink) {
        String[] parts = payload.split("\\|", 2);
        if (parts.length != 2) {
            return false;
        }
        sink.appendPopup(parts[0], parts[1]);
        return true;
    }

    private static boolean dispatchTranslateTag(String payload, LegacyStyle currentStyle, ComponentSink sink) {
        String[] parts = payload.split("\\|", -1);
        if (parts.length < 2) {
            return false;
        }
        String rawHover = parts.length >= 3 ? parts[2] : "";
        String rawSuggest = parts.length >= 4 ? parts[3] : "";
        String rawConsole = parts.length >= 5 ? parts[4] : "";
        sink.appendTranslate(parts[0], parts[1], rawHover, rawSuggest, rawConsole, currentStyle);
        return true;
    }

    private static boolean dispatchSuggestTag(String payload, LegacyStyle currentStyle, ComponentSink sink) {
        String[] parts = payload.split("\\|", -1);
        if (parts.length < 3) {
            return false;
        }
        String rawConsole = parts.length >= 4 ? parts[3] : "";
        sink.appendSuggest(parts[0], parts[1], parts[2], rawConsole, currentStyle);
        return true;
    }

    /**
     * Parses any leading legacy color/format codes on {@code text}, layering them on top of
     * {@code initialStyle}, and returns both the resulting {@link LegacyStyle} and the
     * remaining plain text with formatting codes stripped.
     */
    public static StyledText extractLeadingStyle(String text, LegacyStyle initialStyle, boolean allowObfuscated) {
        LegacyStyle style = normalizeInitialStyle(initialStyle, allowObfuscated);
        if (text == null || text.isEmpty()) {
            return new StyledText("", style);
        }
        StringBuilder plain = new StringBuilder(text.length());
        for (int i = 0; i < text.length(); i++) {
            StyleToken token = parseStyleToken(text, i, style, allowObfuscated);
            if (token != null) {
                if (plain.length() == 0 && token.updateStyle()) {
                    style = token.nextStyle();
                }
                i += token.advance();
                continue;
            }
            plain.append(text.charAt(i));
        }
        return new StyledText(plain.toString(), style);
    }

    public static LegacyStyle appendLegacyText(String text, boolean linkUrls, LegacyStyle initialStyle, boolean allowObfuscated, SegmentSink sink) {
        LegacyStyle style = normalizeInitialStyle(initialStyle, allowObfuscated);
        if (text == null || text.isEmpty()) {
            return style;
        }

        StringBuilder current = new StringBuilder();
        for (int i = 0; i < text.length(); i++) {
            StyleToken token = parseStyleToken(text, i, style, allowObfuscated);
            if (token != null) {
                if (token.updateStyle()) {
                    flushSegment(current, style, linkUrls, sink);
                    style = token.nextStyle();
                }
                i += token.advance();
                continue;
            }
            char ch = text.charAt(i);
            if (stripBlockedObfuscatedPrefix(current, ch, allowObfuscated)) {
                continue;
            }
            current.append(ch);
        }

        flushSegment(current, style, linkUrls, sink);
        return style;
    }

    private static LegacyStyle normalizeInitialStyle(LegacyStyle initialStyle, boolean allowObfuscated) {
        if (initialStyle == null) {
            return LegacyStyle.EMPTY;
        }
        return allowObfuscated ? initialStyle : initialStyle.withoutObfuscated();
    }

    private static StyleToken parseStyleToken(String text, int index, LegacyStyle currentStyle, boolean allowObfuscated) {
        if (text.charAt(index) != COLOR_CHAR || index + 1 >= text.length()) {
            return null;
        }
        if (isHexColor(text, index)) {
            return new StyleToken(13, LegacyStyle.withHexColor(extractHexDigits(text, index)), true);
        }
        char code = Character.toLowerCase(text.charAt(index + 1));
        if (code == 'r') {
            return new StyleToken(1, LegacyStyle.EMPTY, true);
        }
        if (isLegacyColorCode(code)) {
            return new StyleToken(1, LegacyStyle.withLegacyColor(code), true);
        }
        if (code >= 'k' && code <= 'o') {
            if (code == 'k' && !allowObfuscated) {
                return new StyleToken(1, currentStyle, false);
            }
            return new StyleToken(1, currentStyle.withFormat(code), true);
        }
        return null;
    }

    private static boolean isLegacyColorCode(char code) {
        return (code >= '0' && code <= '9') || (code >= 'a' && code <= 'f');
    }

    private static boolean stripBlockedObfuscatedPrefix(StringBuilder current, char ch, boolean allowObfuscated) {
        if (!allowObfuscated && Character.toLowerCase(ch) == 'k'
                && current.length() > 0 && current.charAt(current.length() - 1) == COLOR_CHAR) {
            current.setLength(current.length() - 1);
            return true;
        }
        return false;
    }

    private static void flushSegment(StringBuilder current, LegacyStyle style, boolean linkUrls, SegmentSink sink) {
        if (current.length() == 0) {
            return;
        }
        String segment = current.toString();
        current.setLength(0);

        if (!linkUrls) {
            sink.appendText(segment, style);
            return;
        }

        Matcher matcher = URL_PATTERN.matcher(segment);
        int index = 0;
        while (matcher.find()) {
            int start = matcher.start(1);
            int end = trimUrlEnd(segment, start, matcher.end(1));
            if (end <= start) {
                continue;
            }

            String display = segment.substring(start, end);
            URI uri = parseHttpUri(display);
            if (uri == null) {
                continue;
            }

            if (start > index) {
                sink.appendText(segment.substring(index, start), style);
            }
            sink.appendUrl(display, uri.toString(), style);
            index = end;
        }

        if (index < segment.length()) {
            sink.appendText(segment.substring(index), style);
        }
    }

    private static boolean isHexColor(String text, int start) {
        if (start + 13 >= text.length() || Character.toLowerCase(text.charAt(start + 1)) != 'x') {
            return false;
        }
        for (int i = 0; i < 6; i++) {
            if (text.charAt(start + 2 + (i * 2)) != COLOR_CHAR || Character.digit(text.charAt(start + 3 + (i * 2)), 16) < 0) {
                return false;
            }
        }
        return true;
    }

    private static String extractHexDigits(String text, int start) {
        StringBuilder hex = new StringBuilder(6);
        for (int i = 0; i < 6; i++) {
            hex.append(text.charAt(start + 3 + (i * 2)));
        }
        return hex.toString();
    }

    private static int trimUrlEnd(String text, int start, int end) {
        while (end > start) {
            char ch = text.charAt(end - 1);
            if (TRAILING_URL_PUNCTUATION.indexOf(ch) >= 0) {
                end--;
            }
            else if (ch == ')' && hasUnmatchedClosingParen(text, start, end)) {
                end--;
            }
            else {
                break;
            }
        }
        return end;
    }

    private static boolean hasUnmatchedClosingParen(String text, int start, int end) {
        int balance = 0;
        for (int i = start; i < end; i++) {
            char ch = text.charAt(i);
            if (ch == '(') {
                balance++;
            }
            else if (ch == ')') {
                balance--;
            }
        }
        return balance < 0;
    }

    public static URI parseHttpUri(String display) {
        if (display == null) {
            return null;
        }
        String value = display.trim();
        if (value.isEmpty()) {
            return null;
        }
        boolean wasWww = value.regionMatches(true, 0, "www.", 0, 4);
        if (wasWww) {
            value = "https://" + value;
        }
        try {
            URI uri = new URI(value);
            return isValidHttpTarget(uri.getScheme(), uri.getHost(), wasWww) ? uri : null;
        }
        catch (URISyntaxException e) {
            return null;
        }
    }

    private static boolean isValidHttpTarget(String scheme, String host, boolean wasWww) {
        if (!"http".equalsIgnoreCase(scheme) && !"https".equalsIgnoreCase(scheme)) {
            return false;
        }
        if (host == null || host.isEmpty() || !hasAlphanumeric(host)) {
            return false;
        }
        if (!wasWww) {
            return true;
        }
        int dotAfterWww = host.indexOf('.', 4);
        return dotAfterWww > 4 && dotAfterWww < host.length() - 1;
    }

    private static boolean hasAlphanumeric(String value) {
        for (int i = 0; i < value.length(); i++) {
            char ch = value.charAt(i);
            if ((ch >= 'a' && ch <= 'z') || (ch >= 'A' && ch <= 'Z') || (ch >= '0' && ch <= '9')) {
                return true;
            }
        }
        return false;
    }

    public interface SegmentSink {
        void appendText(String text, LegacyStyle style);

        void appendUrl(String displayText, String url, LegacyStyle style);
    }

    public interface ComponentSink extends SegmentSink {
        void appendCommand(String rawCommand, String rawDisplay);

        default void appendCommand(String rawCommand, String rawDisplay, boolean showHover) {
            appendCommand(rawCommand, rawDisplay);
        }

        void appendPopup(String rawHover, String rawDisplay);

        default void appendTranslate(String rawKey, String rawFallback, String rawHover, String rawSuggestCmd, String rawConsoleFallback, LegacyStyle inheritedStyle) {
            appendText(Chat.unescapeComponent(rawFallback), inheritedStyle);
        }

        default void appendSuggest(String rawCommand, String rawHover, String rawDisplay, String rawConsoleDisplay, LegacyStyle inheritedStyle) {
            appendText(Chat.unescapeComponent(rawDisplay), inheritedStyle);
        }

        void appendBypass(String bypassText);

        default void appendBypass(String bypassText, boolean strike) {
            appendBypass(bypassText);
        }
    }

    public static final class StyledText {
        private final String text;
        private final LegacyStyle style;

        public StyledText(String text, LegacyStyle style) {
            this.text = text;
            this.style = style == null ? LegacyStyle.EMPTY : style;
        }

        public String text() {
            return text;
        }

        public LegacyStyle style() {
            return style;
        }
    }

    public static final class LegacyStyle {

        public static final LegacyStyle EMPTY = new LegacyStyle('\0', null, false, false, false, false, false);

        private final char legacyColorChar;
        private final String hexColor;
        private final boolean bold;
        private final boolean italic;
        private final boolean underlined;
        private final boolean strikethrough;
        private final boolean obfuscated;

        private LegacyStyle(char legacyColorChar, String hexColor, boolean bold, boolean italic, boolean underlined, boolean strikethrough, boolean obfuscated) {
            this.legacyColorChar = legacyColorChar;
            this.hexColor = hexColor;
            this.bold = bold;
            this.italic = italic;
            this.underlined = underlined;
            this.strikethrough = strikethrough;
            this.obfuscated = obfuscated;
        }

        public static LegacyStyle withLegacyColor(char code) {
            return new LegacyStyle(code, null, false, false, false, false, false);
        }

        public static LegacyStyle withHexColor(String hex) {
            return new LegacyStyle('\0', hex, false, false, false, false, false);
        }

        public LegacyStyle withoutObfuscated() {
            return obfuscated ? new LegacyStyle(legacyColorChar, hexColor, bold, italic, underlined, strikethrough, false) : this;
        }

        public LegacyStyle withFormat(char code) {
            switch (code) {
                case 'k':
                    return new LegacyStyle(legacyColorChar, hexColor, bold, italic, underlined, strikethrough, true);
                case 'l':
                    return new LegacyStyle(legacyColorChar, hexColor, true, italic, underlined, strikethrough, obfuscated);
                case 'm':
                    return new LegacyStyle(legacyColorChar, hexColor, bold, italic, underlined, true, obfuscated);
                case 'n':
                    return new LegacyStyle(legacyColorChar, hexColor, bold, italic, true, strikethrough, obfuscated);
                case 'o':
                    return new LegacyStyle(legacyColorChar, hexColor, bold, true, underlined, strikethrough, obfuscated);
                default:
                    return this;
            }
        }

        public char legacyColorChar() {
            return legacyColorChar;
        }

        public String hexColor() {
            return hexColor;
        }

        public boolean bold() {
            return bold;
        }

        public boolean italic() {
            return italic;
        }

        public boolean underlined() {
            return underlined;
        }

        public boolean strikethrough() {
            return strikethrough;
        }

        public boolean obfuscated() {
            return obfuscated;
        }
    }
}
