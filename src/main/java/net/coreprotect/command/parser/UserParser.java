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
            String argument = ParserUtils.normalize(inputArguments[index]);

            boolean startsParameter = MessageFilterParser.isLookupTerminator(argument);
            if (next == 2 && !startsParameter) {
                next = argument.endsWith(",") ? 2 : 0;
                continue;
            }
            if (startsParameter && (next != 1 || argument.indexOf(':') >= 0)) {
                next = 0;
            }
            if (ParserUtils.equalsAny(argument, USER_PREFIXES)) {
                next = 1;
                continue;
            }

            String stripped = ParserUtils.stripPrefix(argument, USER_PREFIXES);
            if (next == 1 || stripped != null) {
                String userSpec = (stripped != null) ? stripped : argument;
                if (userSpec.contains(",")) {
                    for (String part : userSpec.split(",")) {
                        parseUser(users, seenLower, part, true);
                        if (users.size() >= MAX_USERS) {
                            return users;
                        }
                    }
                    next = userSpec.endsWith(",") ? 1 : 0;
                }
                else {
                    parseUser(users, seenLower, userSpec, true);
                    if (users.size() >= MAX_USERS) {
                        return users;
                    }
                    next = 0;
                }
            }
            else if (argument.endsWith(",") || argument.endsWith(":")) {
                next = 2;
            }
            else if (argument.contains(":")) {
                next = 0;
            }
            else {
                parseUser(users, seenLower, argument, false);
                if (users.size() >= MAX_USERS) {
                    return users;
                }
                next = 0;
            }
        }
        return users;
    }

    public static List<String> parseExcludedUsers(CommandSender player, String[] inputArguments) {
        if (inputArguments == null || inputArguments.length == 0) {
            return new ArrayList<>();
        }
        List<String> excluded = new ArrayList<>();
        Set<String> seenLower = new LinkedHashSet<>();
        int next = 0;

        for (int index = 1; index < inputArguments.length; index++) {
            String argument = ParserUtils.normalize(inputArguments[index]);

            if (ParserUtils.equalsAny(argument, EXCLUDE_PREFIXES)) {
                next = 5;
                continue;
            }

            String stripped = ParserUtils.stripPrefix(argument, EXCLUDE_PREFIXES);
            if (stripped == null && next == 5 && argument.indexOf(':') >= 0 && MessageFilterParser.isLookupTerminator(argument)) {
                next = 0;
                continue;
            }
            if (next == 5 || stripped != null) {
                String excludeSpec = (stripped != null) ? stripped : argument;
                if (excludeSpec.contains(",")) {
                    for (String token : excludeSpec.split(",")) {
                        addExcludedUserIfNotMaterial(excluded, seenLower, token);
                        if (excluded.size() >= MAX_USERS) {
                            return excluded;
                        }
                    }
                    next = excludeSpec.endsWith(",") ? 5 : 0;
                }
                else {
                    addExcludedUserIfNotMaterial(excluded, seenLower, excludeSpec);
                    if (excluded.size() >= MAX_USERS) {
                        return excluded;
                    }
                    next = 0;
                }
            }
            else {
                next = 0;
            }
        }
        return excluded;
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
            String argument = ParserUtils.normalize(inputArguments[index]);
            boolean startsParameter = MessageFilterParser.isLookupTerminator(argument);
            if (ParserUtils.equalsAny(argument, USER_PREFIXES)) {
                next = 1;
                continue;
            }
            if (ParserUtils.equalsAny(argument, EXCLUDE_PREFIXES)) {
                next = 5;
                continue;
            }
            String userStripped = ParserUtils.stripPrefix(argument, USER_PREFIXES);
            String excludeStripped = ParserUtils.stripPrefix(argument, EXCLUDE_PREFIXES);
            if (userStripped != null || (next == 1 && !startsParameter)) {
                String spec = userStripped != null ? userStripped : argument;
                for (String part : spec.split(",")) {
                    String trimmed = LocalizedNames.resolveActorAlias(part.trim());
                    if (!trimmed.isEmpty()) {
                        users.add(trimmed.toLowerCase(Locale.ROOT));
                        if (users.size() > MAX_USERS) {
                            return true;
                        }
                    }
                }
                next = spec.endsWith(",") ? 1 : 0;
            }
            else if (excludeStripped != null || (next == 5 && !startsParameter)) {
                String spec = excludeStripped != null ? excludeStripped : argument;
                for (String part : spec.split(",")) {
                    String trimmed = LocalizedNames.resolveActorAlias(part.trim());
                    if (!trimmed.isEmpty() && trimmed.indexOf(':') < 0 && !MaterialParser.isBlockOrEntity(trimmed)) {
                        excluded.add(trimmed.toLowerCase(Locale.ROOT));
                        if (excluded.size() > MAX_USERS) {
                            return true;
                        }
                    }
                }
                next = spec.endsWith(",") ? 5 : 0;
            }
            else {
                next = 0;
            }
        }
        return false;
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
