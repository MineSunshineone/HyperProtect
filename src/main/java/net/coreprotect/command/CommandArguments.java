package net.coreprotect.command;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Set;

import net.coreprotect.command.parser.ActionParser;
import net.coreprotect.command.parser.MessageFilterParser;
import net.coreprotect.command.parser.RollbackStateParser;

public final class CommandArguments {
    private static final Set<String> USER_KEYS = Set.of("u:", "user:", "users:", "p:");
    private static final Set<String> LIST_KEYS = Set.of("i:", "include:", "b:", "block:", "blocks:", "item:", "items:", "type:", "e:", "exclude:");
    private static final Set<String> SINGLE_KEYS = Set.of(
            "a:", "action:", "t:", "time:", "r:", "radius:",
            "c:", "coord:", "coords:", "cord:", "cords:", "coordinate:", "coordinates:", "cordinate:", "cordinates:", "location:", "position:"
    );
    private static final Set<String> FILTER_KEYS = Set.of("f:", "filter:");
    private static final Set<String> PAGINATION_KEYS = Set.of("rows:", "row:", "limit:", "page:");
    private static final List<String> VALUE_KEYS = List.of(
            "a:",
            "action:",
            "b:",
            "block:",
            "blocks:",
            "c:",
            "coord:",
            "coords:",
            "cord:",
            "cords:",
            "coordinate:",
            "coordinates:",
            "cordinate:",
            "cordinates:",
            "e:",
            "exclude:",
            "f:",
            "filter:",
            "i:",
            "include:",
            "item:",
            "items:",
            "limit:",
            "location:",
            "p:",
            "page:",
            "position:",
            "r:",
            "radius:",
            "row:",
            "rows:",
            "t:",
            "time:",
            "type:",
            "u:",
            "user:",
            "users:"
    );

    private CommandArguments() {
    }

    public static List<String> mergeSeparatedValues(List<String> args) {
        if (args == null || args.isEmpty()) {
            return Collections.emptyList();
        }
        List<String> merged = new ArrayList<>(args.size());
        String pendingKey = null;
        for (String raw : args) {
            String token = raw == null ? "" : raw.trim();
            if (token.isEmpty()) {
                if (pendingKey != null) {
                    merged.add(pendingKey);
                    pendingKey = null;
                }
                continue;
            }
            String normalized = normalize(token);
            if (pendingKey != null) {
                if (!isLookupTerminator(normalized) || isSeparatedUserValue(pendingKey, normalized)) {
                    merged.add(pendingKey + token);
                    pendingKey = null;
                    continue;
                }
                merged.add(pendingKey);
                pendingKey = null;
            }
            if (isValueKey(normalized)) {
                pendingKey = token;
                continue;
            }
            merged.add(token);
        }
        if (pendingKey != null) {
            merged.add(pendingKey);
        }
        return merged;
    }

    public static boolean isLookupTerminator(String raw) {
        String normalized = normalize(raw);
        if (!normalized.isEmpty() && isReservedUserToken(normalized)) {
            return true;
        }
        for (String key : VALUE_KEYS) {
            if (normalized.startsWith(key)) {
                return true;
            }
        }
        return false;
    }

    public static List<String> valueKeys() {
        return VALUE_KEYS;
    }

    private static boolean isValueKey(String normalized) {
        return VALUE_KEYS.contains(normalized);
    }

    private static boolean isSeparatedUserValue(String key, String value) {
        return !value.startsWith("#") && USER_KEYS.contains(normalize(key)) && isReservedUserToken(value);
    }

    private static boolean isReservedUserToken(String normalized) {
        if (normalized.contains(":")) {
            return false;
        }
        return "#global".equals(normalized)
                || "#container".equals(normalized)
                || ActionParser.isModifier(normalized)
                || RollbackStateParser.isModifier(normalized)
                || MessageFilterParser.isLookupTerminator(normalized);
    }

    public static boolean isCountFlag(String normalized) {
        return "#count".equals(normalized) || "#sum".equals(normalized) || "count".equals(normalized) || "sum".equals(normalized);
    }

    public static String findUnknownKeyValueArgument(String[] args, boolean allowMessageFilter, boolean allowPaginationKeys) {
        if (args == null || args.length <= 1) {
            return null;
        }
        KeyContinuation continuation = KeyContinuation.NONE;
        for (int index = 1; index < args.length; index++) {
            String raw = args[index];
            String normalized = normalize(raw);
            if (normalized.isEmpty()) {
                continue;
            }
            KeyContinuation consumed = tryConsumeContinuation(continuation, normalized);
            if (consumed != null) {
                continuation = consumed;
                continue;
            }
            continuation = KeyContinuation.NONE;
            if (normalized.indexOf(':') < 0) {
                continue;
            }
            KeyContinuation matched = matchKnownKeyArgument(normalized, allowMessageFilter, allowPaginationKeys);
            if (matched == null) {
                return raw.trim();
            }
            continuation = matched;
        }
        return null;
    }

    private static KeyContinuation tryConsumeContinuation(KeyContinuation continuation, String normalized) {
        switch (continuation) {
            case LIST:
                if (!startsWithKey(normalized, VALUE_KEYS)) {
                    return normalized.endsWith(",") ? KeyContinuation.LIST : KeyContinuation.NONE;
                }
                return null;
            case USER:
                if (!isLookupTerminator(normalized)) {
                    return normalized.endsWith(",") ? KeyContinuation.USER : KeyContinuation.NONE;
                }
                return null;
            case SINGLE_RADIUS:
            case SINGLE_PAGE:
            case SINGLE:
                return consumeSingleValue(continuation, normalized) ? KeyContinuation.NONE : null;
            default:
                return null;
        }
    }

    private static boolean consumeSingleValue(KeyContinuation continuation, String normalized) {
        if (startsWithKey(normalized, VALUE_KEYS)) {
            return false;
        }
        if (normalized.indexOf(':') < 0) {
            return true;
        }
        if (continuation == KeyContinuation.SINGLE_RADIUS) {
            return normalized.startsWith("#");
        }
        return continuation == KeyContinuation.SINGLE_PAGE && isPageRowsPair(normalized);
    }

    private static KeyContinuation matchKnownKeyArgument(String normalized, boolean allowMessageFilter, boolean allowPaginationKeys) {
        KeyContinuation listOrUser = matchListOrUserKey(normalized);
        if (listOrUser != null) {
            return listOrUser;
        }
        String singlePrefix = findMatchingPrefix(normalized, SINGLE_KEYS);
        if (singlePrefix != null) {
            return resolveSingleKeyContinuation(normalized, singlePrefix);
        }
        if (allowMessageFilter && startsWithKey(normalized, FILTER_KEYS)) {
            return KeyContinuation.NONE;
        }
        if (allowPaginationKeys) {
            String pagePrefix = findMatchingPrefix(normalized, PAGINATION_KEYS);
            if (pagePrefix != null) {
                return resolvePaginationContinuation(normalized, pagePrefix);
            }
        }
        return null;
    }

    private static KeyContinuation matchListOrUserKey(String normalized) {
        String userPrefix = findMatchingPrefix(normalized, USER_KEYS);
        if (userPrefix != null) {
            return resolveMultiValueContinuation(normalized, userPrefix, KeyContinuation.USER);
        }
        String listPrefix = findMatchingPrefix(normalized, LIST_KEYS);
        if (listPrefix != null) {
            return resolveMultiValueContinuation(normalized, listPrefix, KeyContinuation.LIST);
        }
        return null;
    }

    private static KeyContinuation resolveMultiValueContinuation(String normalized, String prefix, KeyContinuation continuationType) {
        String value = normalized.substring(prefix.length());
        return (value.isEmpty() || value.endsWith(",")) ? continuationType : KeyContinuation.NONE;
    }

    private static KeyContinuation resolveSingleKeyContinuation(String normalized, String matchedPrefix) {
        if (normalized.length() != matchedPrefix.length()) {
            return KeyContinuation.NONE;
        }
        return ("r:".equals(matchedPrefix) || "radius:".equals(matchedPrefix))
                ? KeyContinuation.SINGLE_RADIUS
                : KeyContinuation.SINGLE;
    }

    private static KeyContinuation resolvePaginationContinuation(String normalized, String matchedPrefix) {
        if (normalized.length() != matchedPrefix.length()) {
            return KeyContinuation.NONE;
        }
        return "page:".equals(matchedPrefix) ? KeyContinuation.SINGLE_PAGE : KeyContinuation.SINGLE;
    }

    private static boolean isPageRowsPair(String normalized) {
        int colon = normalized.indexOf(':');
        if (colon <= 0 || colon >= normalized.length() - 1 || normalized.indexOf(':', colon + 1) >= 0) {
            return false;
        }
        return isAsciiDigits(normalized, 0, colon) && isAsciiDigits(normalized, colon + 1, normalized.length());
    }

    private static boolean isAsciiDigits(String value, int start, int end) {
        for (int i = start; i < end; i++) {
            char c = value.charAt(i);
            if (c < '0' || c > '9') {
                return false;
            }
        }
        return start < end;
    }

    private static boolean startsWithKey(String normalized, Iterable<String> keys) {
        return findMatchingPrefix(normalized, keys) != null;
    }

    private static String findMatchingPrefix(String normalized, Iterable<String> prefixes) {
        for (String prefix : prefixes) {
            if (normalized.startsWith(prefix)) {
                return prefix;
            }
        }
        return null;
    }

    private enum KeyContinuation {
        NONE,
        LIST,
        USER,
        SINGLE,
        SINGLE_PAGE,
        SINGLE_RADIUS
    }

    static String normalize(String raw) {
        return raw == null ? "" : raw.trim().toLowerCase(Locale.ROOT).replace("\\", "").replace("'", "");
    }
}
