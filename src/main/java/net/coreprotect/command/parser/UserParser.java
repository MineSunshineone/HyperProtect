package net.coreprotect.command.parser;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

import org.bukkit.command.CommandSender;

import net.coreprotect.language.LocalizedNames;

/**
 * Parser for user-related command arguments with H5 parameter-bomb ceilings.
 */
public class UserParser {

    /** H5: Hard ceiling on distinct user targets in {@code u:} or {@code e:}. */
    public static final int MAX_USERS = 16;

    private static final String[] USER_PREFIXES = {
            "users:",
            "user:",
            "p:",
            "u:"
    };

    private static final String[] EXCLUDE_PREFIXES = {
            "exclude:",
            "e:"
    };

    public static List<String> parseUsers(String[] inputArguments) {
        if (inputArguments == null || inputArguments.length == 0) {
            return new ArrayList<>();
        }
        List<String> users = new ArrayList<>();
        Set<String> seenLower = new LinkedHashSet<>();
        int next = 0;

        for (int index = 1; index < inputArguments.length; index++) {
            next = processUserArgument(users, seenLower, next, ParserUtils.normalize(inputArguments[index]));
            if (users.size() >= MAX_USERS) {
                return users;
            }
        }
        return users;
    }

    private static int processUserArgument(List<String> users, Set<String> seenLower, int next, String argument) {
        boolean startsParameter = MessageFilterParser.isLookupTerminator(argument);
        if (next == 2 && !startsParameter) {
            return argument.endsWith(",") ? 2 : 0;
        }
        int state = shouldResetUserContinuation(startsParameter, next, argument) ? 0 : next;
        if (ParserUtils.equalsAny(argument, USER_PREFIXES)) {
            return 1;
        }
        String stripped = ParserUtils.stripPrefix(argument, USER_PREFIXES);
        if (state == 1 || stripped != null) {
            return parseExplicitUserSpec(users, seenLower, stripped != null ? stripped : argument);
        }
        return parseImplicitUserArgument(users, seenLower, argument);
    }

    private static boolean shouldResetUserContinuation(boolean startsParameter, int next, String argument) {
        return startsParameter && (next != 1 || argument.indexOf(':') >= 0);
    }

    private static int parseExplicitUserSpec(List<String> users, Set<String> seenLower, String userSpec) {
        for (String part : userSpec.split(",")) {
            parseUser(users, seenLower, part, true);
            if (users.size() >= MAX_USERS) {
                return 0;
            }
        }
        return userSpec.endsWith(",") ? 1 : 0;
    }

    private static int parseImplicitUserArgument(List<String> users, Set<String> seenLower, String argument) {
        if (argument.endsWith(",") || argument.endsWith(":")) {
            return 2;
        }
        if (argument.contains(":")) {
            return 0;
        }
        parseUser(users, seenLower, argument, false);
        return 0;
    }

    public static List<String> parseExcludedUsers(CommandSender player, String[] inputArguments) {
        if (inputArguments == null || inputArguments.length == 0) {
            return new ArrayList<>();
        }
        List<String> excluded = new ArrayList<>();
        Set<String> seenLower = new LinkedHashSet<>();
        int next = 0;

        for (int index = 1; index < inputArguments.length; index++) {
            next = processExcludedUserArgument(excluded, seenLower, next, ParserUtils.normalize(inputArguments[index]));
            if (excluded.size() >= MAX_USERS) {
                return excluded;
            }
        }
        return excluded;
    }

    private static int processExcludedUserArgument(List<String> excluded, Set<String> seenLower, int next, String argument) {
        if (ParserUtils.equalsAny(argument, EXCLUDE_PREFIXES)) {
            return 5;
        }
        String stripped = ParserUtils.stripPrefix(argument, EXCLUDE_PREFIXES);
        if (stripped == null && next == 5 && isColonLookupTerminator(argument)) {
            return 0;
        }
        if (next == 5 || stripped != null) {
            return parseExcludedUserSpec(excluded, seenLower, stripped != null ? stripped : argument);
        }
        return 0;
    }

    private static boolean isColonLookupTerminator(String argument) {
        return argument.indexOf(':') >= 0 && MessageFilterParser.isLookupTerminator(argument);
    }

    private static int parseExcludedUserSpec(List<String> excluded, Set<String> seenLower, String excludeSpec) {
        for (String token : excludeSpec.split(",")) {
            addExcludedUserIfNotMaterial(excluded, seenLower, token);
            if (excluded.size() >= MAX_USERS) {
                return 0;
            }
        }
        return excludeSpec.endsWith(",") ? 5 : 0;
    }

    /**
     * Checks whether the raw command arguments attempt to specify more than {@link #MAX_USERS}
     * distinct user entries in {@code u:} or {@code e:}.
     */
    public static boolean exceedsUserLimit(String[] inputArguments) {
        if (inputArguments == null || inputArguments.length <= 1) {
            return false;
        }
        Set<String> users = new LinkedHashSet<>();
        Set<String> excluded = new LinkedHashSet<>();
        int next = 0;
        for (int index = 1; index < inputArguments.length; index++) {
            next = stepUserLimitState(ParserUtils.normalize(inputArguments[index]), next, users, excluded);
            if (next < 0) {
                return true;
            }
        }
        return false;
    }

    private static int stepUserLimitState(String argument, int next, Set<String> users, Set<String> excluded) {
        if (ParserUtils.equalsAny(argument, USER_PREFIXES)) {
            return 1;
        }
        if (ParserUtils.equalsAny(argument, EXCLUDE_PREFIXES)) {
            return 5;
        }
        boolean startsParameter = MessageFilterParser.isLookupTerminator(argument);
        String userSpec = resolveContinuationSpec(argument, USER_PREFIXES, 1, next, startsParameter);
        if (userSpec != null) {
            return applyLimitSpec(users, userSpec, false, 1);
        }
        String excludeSpec = resolveContinuationSpec(argument, EXCLUDE_PREFIXES, 5, next, startsParameter);
        if (excludeSpec != null) {
            return applyLimitSpec(excluded, excludeSpec, true, 5);
        }
        return 0;
    }

    private static String resolveContinuationSpec(String argument, String[] prefixes, int expectedState, int next, boolean startsParameter) {
        String stripped = ParserUtils.stripPrefix(argument, prefixes);
        if (stripped != null) {
            return stripped;
        }
        return (next == expectedState && !startsParameter) ? argument : null;
    }

    private static int applyLimitSpec(Set<String> target, String spec, boolean excludeMode, int continuationState) {
        if (collectUserLimitTokens(target, spec, excludeMode)) {
            return -1;
        }
        return spec.endsWith(",") ? continuationState : 0;
    }

    private static boolean collectUserLimitTokens(Set<String> target, String spec, boolean excludeMode) {
        for (String part : spec.split(",")) {
            String trimmed = LocalizedNames.resolveActorAlias(part.trim());
            if (isCountableLimitToken(trimmed, excludeMode)) {
                target.add(trimmed.toLowerCase(Locale.ROOT));
                if (target.size() > MAX_USERS) {
                    return true;
                }
            }
        }
        return false;
    }

    private static boolean isCountableLimitToken(String trimmed, boolean excludeMode) {
        if (trimmed.isEmpty()) {
            return false;
        }
        if (!excludeMode) {
            return true;
        }
        return trimmed.indexOf(':') < 0 && !MaterialParser.isBlockOrEntity(trimmed);
    }

    private static void addExcludedUserIfNotMaterial(List<String> excluded, Set<String> seenLower, String token) {
        String trimmed = token.trim();
        String check = trimmed.replaceAll("[\\s'\"]", "");
        if (!check.equals(trimmed) || check.isEmpty()) {
            return;
        }
        String candidate = LocalizedNames.resolveActorAlias(trimmed);
        if (candidate.startsWith("#") && (ActionParser.isModifier(candidate) || RollbackStateParser.isModifier(candidate))) {
            return;
        }
        if (!candidate.isEmpty() && candidate.indexOf(':') < 0 && !MaterialParser.isBlockOrEntity(candidate)) {
            if (seenLower.add(candidate.toLowerCase(Locale.ROOT)) && excluded.size() < MAX_USERS) {
                excluded.add(candidate);
            }
        }
    }

    private static void parseUser(List<String> users, Set<String> seenLower, String user, boolean explicitPrefix) {
        String check = user.replaceAll("[\\s'\"]", "");
        if (!check.equals(user) || check.isEmpty()) {
            return;
        }
        user = LocalizedNames.resolveActorAlias(user);
        if (user.equalsIgnoreCase("#global")) {
            if (seenLower.add("#global") && users.size() < MAX_USERS) {
                users.add("#global");
            }
            return;
        }
        boolean isModifier = ActionParser.isModifier(user) || RollbackStateParser.isModifier(user);
        if (isModifier && (!explicitPrefix || user.startsWith("#"))) {
            return;
        }
        if (seenLower.add(user.toLowerCase(Locale.ROOT)) && users.size() < MAX_USERS) {
            users.add(user);
        }
    }
}
