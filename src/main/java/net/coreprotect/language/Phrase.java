package net.coreprotect.language;

import net.coreprotect.utility.ChatMessage;
import net.coreprotect.utility.Color;
import net.coreprotect.utility.StringUtils;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public enum Phrase {

    ACTION_NOT_SUPPORTED,
    AMOUNT_BLOCK,
    AMOUNT_CHUNK,
    AMOUNT_ENTITY,
    AMOUNT_ITEM,
    API_TEST,
    CACHE_ERROR,
    CACHE_RELOAD,
    CHECK_CONFIG,
    COMMAND_CONSOLE,
    COMMAND_NOT_FOUND,
    COMMAND_PLAYERS,
    COMMAND_THROTTLED,
    COMMAND_TOO_LONG,
    CONSUMER_ERROR,
    CONSUMER_TOGGLED,
    CONTAINER_HEADER,
    CORE_NOT_READY,
    CPU_CORES,
    HELP_DATABASE_COMMAND,
    DB_USAGE,
    DB_SCANNING,
    DB_IDLE,
    DB_FALLBACK,
    DB_HEAP,
    DB_EXTENSION,
    DB_DEFERRED,
    DB_REDUNDANT,
    DB_OPTION,
    DB_NOT_APPLICABLE,
    DB_ACTION,
    DB_NO_WORK,
    DB_NEXT,
    DB_PLANNED,
    DB_TRIM_WARNING,
    DB_REPACK_WARNING,
    DB_CONFIRM,
    DB_EXPIRED,
    DB_PROGRESS,
    DB_PAUSED,
    DB_DONE,
    DB_FAILED,
    DATABASE_BUSY,
    DATABASE_FALLBACK,
    DATABASE_INDEX_ERROR,
    DATABASE_LOCKED_1,
    DATABASE_LOCKED_2,
    DATABASE_LOCKED_3,
    DATABASE_LOCKED_4,
    DATABASE_LOCK_LOST,
    DATABASE_PERSISTENCE_HALTED,
    DATABASE_QUEUE_LOSS,
    DATABASE_RECOVERY_FAILED,
    DATABASE_RECOVERY_STARTED,
    DATABASE_RECOVERY_SUCCESS,
    DATABASE_TYPE_OVERRIDE,
    DATABASE_UNREACHABLE,
    DEBUG_TIMING,
    DEBUG_TIMING_INSPECT,
    DIRT_BLOCK,
    DISABLE_SUCCESS,
    ENABLE_FAILED,
    ENABLE_SUCCESS,
    FARMTOP_EMPTY,
    FARMTOP_HEADER,
    FARMTOP_RESET,
    FARMTOP_SPILLED,
    FARMTOP_STATE,
    FARMTOP_STATUS,
    FILTER_LIMIT_EXCEEDED,
    FINISHING_LOGGING,
    FIRST_VERSION,
    GIVE_SUCCESS,
    GLOBAL_LOOKUP,
    GLOBAL_ROLLBACK,
    HELP_ACTION_1,
    HELP_ACTION_2,
    HELP_AVAILABLE_COMMANDS,
    HELP_CLICK_SUGGEST,
    HELP_COMMAND,
    HELP_CONSUMER_COMMAND,
    HELP_COORDINATES,
    HELP_EXCLUDE_1,
    HELP_EXCLUDE_2,
    HELP_FARMTOP_COMMAND,
    HELP_FILTER_1,
    HELP_FILTER_2,
    HELP_HEADER,
    HELP_INCLUDE_1,
    HELP_INCLUDE_2,
    HELP_INSPECT_1,
    HELP_INSPECT_2,
    HELP_INSPECT_3,
    HELP_INSPECT_4,
    HELP_INSPECT_5,
    HELP_INSPECT_6,
    HELP_INSPECT_7,
    HELP_INSPECT_COMMAND,
    HELP_LIST,
    HELP_LOOKUP_1,
    HELP_LOOKUP_2,
    HELP_LOOKUP_COMMAND,
    HELP_LOOKUP_EXAMPLE,
    HELP_LOOKUP_SHORTCUT,
    HELP_MIGRATE_COMMAND,
    HELP_NEAR_COMMAND,
    HELP_NO_INFO,
    HELP_OVERVIEW_EXAMPLES_BODY,
    HELP_OVERVIEW_EXAMPLES_LABEL,
    HELP_OVERVIEW_FOOTER,
    HELP_OVERVIEW_PARAMS_BUTTON,
    HELP_PARAMETER,
    HELP_PARAM_ACTION,
    HELP_PARAM_ACTION_KILL,
    HELP_PARAM_BLOCK_INCLUDE,
    HELP_PARAM_EXCLUDE,
    HELP_PARAM_FILTER,
    HELP_PARAM_FILTER_USAGE,
    HELP_PARAM_INCLUDE,
    HELP_PARAM_INCLUDE_TARGETS,
    HELP_PARAM_RADIUS,
    HELP_PARAM_TIME,
    HELP_PARAM_USER,
    HELP_PARAM_WORLD_RADIUS,
    HELP_PARAMS_1,
    HELP_PARAMS_2,
    HELP_PARAMS_3,
    HELP_PARAMS_4,
    HELP_PARAMS_5,
    HELP_PARAMS_6,
    HELP_PARAMS_7,
    HELP_PREVIEW_COMMAND,
    HELP_PURGE_1,
    HELP_PURGE_2,
    HELP_PURGE_3,
    HELP_PURGE_4,
    HELP_PURGE_5,
    HELP_PURGE_6,
    HELP_PURGE_7,
    HELP_PURGE_COMMAND,
    HELP_RADIUS_1,
    HELP_RADIUS_2,
    HELP_RELOAD_COMMAND,
    HELP_RESTORE_COMMAND,
    HELP_ROLLBACK_COMMAND,
    HELP_STATUS,
    HELP_STATUS_COMMAND,
    HELP_SYNTAX_COMMAND,
    HELP_SYNTAX_PARAM,
    HELP_SYNTAX_PARAMS,
    HELP_TELEPORT,
    HELP_TIME_1,
    HELP_TIME_2,
    HELP_TIP,
    HELP_UNDO_COMMAND,
    HELP_UNDO_OVERVIEW,
    HELP_USER_1,
    HELP_USER_2,
    INCOMPATIBLE_ACTION,
    INSPECTOR_ERROR,
    INSPECTOR_TOGGLED,
    INTEGRATION_ERROR,
    INTEGRATION_SUCCESS,
    INTEGRATION_VERSION,
    INTERACTIONS_HEADER,
    INVALID_ACTION,
    INVALID_BRANCH_1,
    INVALID_BRANCH_2,
    INVALID_BRANCH_3,
    INVALID_CONTAINER,
    INVALID_INCLUDE,
    INVALID_INCLUDE_COMBO,
    INVALID_PARAMETER,
    INVALID_ITEM_ID,
    INVALID_RADIUS,
    INVALID_SELECTION,
    INVALID_TIME_RANGE,
    INVALID_USERNAME,
    INVALID_WORLD,
    INVENTORY_FULL,
    LATEST_VERSION,
    LOGGING_ITEMS,
    LOGGING_TIME_LIMIT,
    SHUTDOWN_INCOMPLETE_CONTAINERS,
    LOOKUP_BLOCK,
    LOOKUP_CONTAINER,
    LOOKUP_FAILED,
    LOOKUP_HEADER,
    LOOKUP_INTERACTION,
    LOOKUP_ITEM,
    LOOKUP_LOGIN,
    LOOKUP_OFFSET_LIMIT,
    LOOKUP_OLDER_WINDOW_BUTTON,
    LOOKUP_OLDER_WINDOW_HINT,
    LOOKUP_PAGE,
    LOOKUP_PAGE_JUMP_HOVER,
    LOOKUP_PAGE_LOWER_BOUND_HOVER,
    LOOKUP_PREVIOUS_MISSING,
    LOOKUP_PROJECTILE,
    LOOKUP_ROWS_FOUND,
    LOOKUP_SEARCHING,
    LOOKUP_STORAGE,
    LOOKUP_TIME,
    LOOKUP_TOOLTIP_DATA,
    LOOKUP_TOOLTIP_ENTITY_ID,
    LOOKUP_TOOLTIP_ROLLED_BACK,
    LOOKUP_TOOLTIP_SLOT,
    LOOKUP_TOOLTIP_SYSTEM_ACTOR,
    LOOKUP_TOOLTIP_TYPE,
    LOOKUP_TOTAL_EXACT,
    LOOKUP_TOTAL_LOWER_BOUND,
    LOOKUP_TOTAL_LOWER_BOUND_HOVER,
    LOOKUP_UNKNOWN_USER,
    LOOKUP_USERNAME,
    MAXIMUM_PURGE_RADIUS,
    MAXIMUM_RADIUS,
    MESSAGE_FILTER_TOO_SHORT,
    MIGRATE_ALREADY_RUNNING,
    MIGRATE_ALREADY_RUNNING_HINT,
    MIGRATE_CHECKPOINT_CLEARED,
    MIGRATE_CHECKPOINT_MISSING,
    MIGRATE_FILTER_CLEAN,
    MIGRATE_FILTER_NONE,
    MIGRATE_INVALID_FILTER,
    MIGRATE_INVALID_PREFIX,
    MIGRATE_INVALID_TIME,
    MIGRATE_MISSING_MYSQL_CONFIG,
    MIGRATE_NOT_RUNNING,
    MIGRATE_POOL_NOT_READY,
    MIGRATE_PROGRESS_LINE,
    MIGRATE_RANGE_ALL,
    MIGRATE_RANGE_SINCE,
    MIGRATE_REQUIRE_POSTGRES,
    MIGRATE_RESET_RUNNING,
    MIGRATE_STARTED,
    MIGRATE_STARTED_FILTER,
    MIGRATE_STARTED_SOURCE,
    MIGRATE_STATE_COMPLETED,
    MIGRATE_STATE_FAILED,
    MIGRATE_STATE_NOT_STARTED,
    MIGRATE_STATE_PAUSED,
    MIGRATE_STATE_RUNNING,
    MIGRATE_STATE_STOPPING,
    MIGRATE_STATUS_LINE,
    MIGRATE_STATUS_TABLE,
    MIGRATE_STOP_REQUESTED,
    MIGRATE_UNKNOWN_PARAM,
    MIGRATE_USAGE_HEADER,
    MIGRATE_USAGE_RESET_DESC,
    MIGRATE_USAGE_START_DESC,
    MIGRATE_USAGE_STATUS_DESC,
    MIGRATE_USAGE_STOP_DESC,
    MISSING_ACTION_USER,
    MISSING_LOOKUP_TIME,
    MISSING_LOOKUP_USER,
    MISSING_PARAMETERS,
    MISSING_ROLLBACK_RADIUS,
    MISSING_ROLLBACK_USER,
    MYSQL_UNAVAILABLE,
    NETWORK_CONNECTION,
    NETWORK_DEBUG_UNAVAILABLE,
    NETWORK_TEST,
    NO_DATA,
    NO_DATA_LOCATION,
    NO_PERMISSION,
    NO_RESULTS,
    NO_RESULTS_PAGE,
    NO_ROLLBACK,
    PLEASE_SELECT,
    POOL_BUSY,
    PREVIEW_CANCELLED,
    PREVIEW_CANCELLING,
    PREVIEW_IN_GAME,
    PREVIEW_TRANSACTION,
    PRIMARY_THREAD_ERROR,
    PURGE_ABORTED,
    PURGE_COMMIT_UNKNOWN,
    PURGE_ERROR,
    USAGE_PURGE_ENTITY_FILTER,
    PURGE_PREVIEW_EVENTS,
    PURGE_FAILED,
    PURGE_INCOMPLETE,
    PURGE_IN_PROGRESS,
    PURGE_MAINTENANCE_FAILED,
    PURGE_MINIMUM_TIME,
    PURGE_NOTICE_1,
    PURGE_NOTICE_2,
    PURGE_OPTIMIZING,
    PURGE_PROCESSING,
    PURGE_REPAIRING,
    PURGE_ROWS,
    PURGE_STARTED,
    PURGE_SUCCESS,
    PURGE_TABLE_BLOCK,
    PURGE_TABLE_CHAT,
    PURGE_TABLE_COMMAND,
    PURGE_TABLE_CONTAINER,
    PURGE_TABLE_ENTITY,
    PURGE_TABLE_ENTITY_CONTAINER,
    PURGE_TABLE_ENTITY_INTERACTION,
    PURGE_TABLE_ENTITY_SPAWN,
    PURGE_TABLE_ITEM,
    PURGE_TABLE_SESSION,
    PURGE_TABLE_SIGN,
    PURGE_TABLE_SKULL,
    PURGE_TABLE_USERNAME_LOG,
    RAM_STATS,
    RELOAD_FAILED,
    RELOAD_IN_PROGRESS,
    RELOAD_NOTE_DATABASE_TYPE,
    RELOAD_NOTE_POSTGRES_ENDPOINT,
    RELOAD_NOTE_TABLE_PREFIX,
    RELOAD_STARTED,
    RELOAD_SUCCESS,
    ROLLBACK_ABORTED,
    ROLLBACK_ACTION_BLOCK,
    ROLLBACK_ACTION_BLOCK_BREAK,
    ROLLBACK_ACTION_BLOCK_PLACE,
    ROLLBACK_ACTION_CONTAINER,
    ROLLBACK_ACTION_CONTAINER_ADD,
    ROLLBACK_ACTION_CONTAINER_REMOVE,
    ROLLBACK_ACTION_INVENTORY,
    ROLLBACK_ACTION_INVENTORY_ADD,
    ROLLBACK_ACTION_INVENTORY_REMOVE,
    ROLLBACK_ACTION_KILL,
    ROLLBACK_ACTION_KILL_SPAWN,
    ROLLBACK_ACTION_SIGN,
    ROLLBACK_ACTION_SPAWN,
    ROLLBACK_CHUNKS_FOUND,
    ROLLBACK_CHUNKS_MODIFIED,
    ROLLBACK_COMPLETED,
    ROLLBACK_EXCLUDED_USERS,
    ROLLBACK_FAILED,
    ROLLBACK_FINALIZE_FAILED,
    ROLLBACK_INCLUDE,
    ROLLBACK_IN_PROGRESS,
    ROLLBACK_LENGTH,
    ROLLBACK_MARKERS_PENDING,
    ROLLBACK_MODIFIED,
    ROLLBACK_PROCESSED_CHUNKS,
    ROLLBACK_RADIUS,
    ROLLBACK_SELECTION,
    ROLLBACK_SKIPPED_CHUNKS,
    ROLLBACK_SKIPPED_SUFFIX,
    ROLLBACK_SKIPPED_WORLDS,
    ROLLBACK_STARTED,
    ROLLBACK_STARTED_SIMPLE,
    ROLLBACK_SUMMARY,
    ROLLBACK_TIME,
    ROLLBACK_WORLD_ACTION,
    SERVER_NOT_READY,
    SIGN_HEADER,
    STATUS_AUTO_PURGE,
    STATUS_CONSUMER,
    STATUS_DATABASE,
    STATUS_DATABASE_STATE,
    STATUS_DB_NATIVE_TAG,
    STATUS_HEALTH_HALTED,
    STATUS_HEALTH_OK,
    STATUS_HEALTH_UNREACHABLE,
    STATUS_HOOK_DISABLED,
    STATUS_HOOK_NOT_INSTALLED,
    STATUS_INITIALIZED,
    STATUS_INTEGRATION,
    STATUS_LABEL_DB,
    STATUS_LABEL_HEAP,
    STATUS_LABEL_HOOKS,
    STATUS_LABEL_MEMORY,
    STATUS_LABEL_POOLS,
    STATUS_LABEL_QUEUE,
    STATUS_MEMORY_CACHE,
    STATUS_MEMORY_QUEUE,
    STATUS_MEMORY_SPILL,
    STATUS_NOT_INITIALIZED,
    STATUS_NOT_RUNNING,
    STATUS_PG_FALLBACK_MISSING_TS_WARNING,
    STATUS_PG_FALLBACK_WARNING,
    STATUS_PG_TRGM_MISSING_HINT,
    STATUS_POOL_READ,
    STATUS_POOL_WRITE,
    STATUS_QUEUE_DROPPED,
    STATUS_QUEUE_NO_SPILL,
    STATUS_QUEUE_PENDING,
    STATUS_QUEUE_SPILLED,
    STATUS_QUEUE_WATERMARK,
    STATUS_SYSTEM,
    STATUS_VALUE_OFF,
    STATUS_VERSION,
    TELEPORTED,
    TELEPORTED_SAFETY,
    TELEPORT_PLAYERS,
    TELEPORT_UNSAFE,
    TIME_DAYS,
    TIME_HOURS,
    TIME_MINUTES,
    TIME_MONTHS,
    TIME_RANGE_EXAMPLE,
    TIME_SECONDS,
    TIME_SHORT_DAYS,
    TIME_SHORT_HOURS,
    TIME_SHORT_MINUTES,
    TIME_SHORT_MONTHS,
    TIME_SHORT_SECONDS,
    TIME_SHORT_WEEKS,
    TIME_SHORT_YEARS,
    TIME_UNITS,
    TIME_WEEKS,
    TIME_YEARS,
    UPDATE_ERROR,
    UPDATE_HEADER,
    UPDATE_NOTICE,
    UPGRADE_INDEX_COMPLETED,
    UPGRADE_INDEX_STARTED,
    UPGRADE_IN_PROGRESS,
    USAGE_GIVE,
    USAGE_LOOKUP,
    USAGE_LOOKUP_USERNAME,
    USAGE_PAGE,
    USAGE_PAGE_LINES,
    USAGE_PURGE_RADIUS,
    USAGE_PURGE_TIME,
    USAGE_TELEPORT,
    USER_LIMIT_EXCEEDED,
    USER_NOT_FOUND,
    USER_OFFLINE,
    USING_DATABASE,
    USING_MYSQL,
    VERSION_NOTICE,
    VERSION_INCOMPATIBLE,
    VERSION_REQUIRED,
    WORLD_NOT_FOUND,
    LOOKUP_ENTITY_SPAWN,
    LOOKUP_ENTITY_ORIGIN,
    LOOKUP_ENTITY_INTERACTION,
    LOOKUP_ENTITY_INTERACTION_ORIGIN,
    ROLLBACK_MEMORY_LIMIT,
    STATUS_MEMORY_ROLLBACK,
    RELOAD_NOTE_QUEUE_CAPACITY,
    ROLLBACK_HEAP_PRESSURE,
    STATUS_MEMORY_AVAILABLE,
    STATUS_MEMORY_DEDUP,
    STATUS_QUEUE_BUFFERED,
    STATUS_ROLLBACK_ELASTIC,
    STATUS_ROLLBACK_FIXED,
    STATUS_STORAGE_HEADER,
    STATUS_STORAGE_LINK,
    STATUS_STORAGE_BACK,
    STATUS_BRIEF_SUMMARY,
    STATUS_STORAGE_AGE,
    STATUS_STORAGE_DATABASE,
    STATUS_STORAGE_PREVIOUS,
    STATUS_STORAGE_WINDOW,
    STATUS_STORAGE_IDLE_WINDOW,
    STATUS_STORAGE_FORECAST,
    STATUS_STORAGE_INPUT,
    STATUS_STORAGE_PAUSED,
    STATUS_STORAGE_FAILED,
    STATUS_STORAGE_NO_POLICY,
    STATUS_STORAGE_NOT_TS,
    STATUS_STORAGE_NO_STATS,
    STATUS_HP_MEMORY_ESTIMATE,
    STATUS_CPU,
    STATUS_LABEL_SYSTEM,
    STATUS_UPDATE_AVAILABLE,
    STATUS_UPDATE_CACHED,
    STATUS_UPDATE_DISABLED,
    STATUS_UPDATE_PENDING,
    STATUS_UPDATE_UNAVAILABLE;

    final private static Set<Phrase> HEADERS = new HashSet<>(Arrays.asList(Phrase.CONTAINER_HEADER, Phrase.FARMTOP_HEADER, Phrase.HELP_HEADER, Phrase.INTERACTIONS_HEADER, Phrase.LOOKUP_HEADER, Phrase.SIGN_HEADER, Phrase.UPDATE_HEADER));
    final private static Set<String> COLORS = new HashSet<>(Arrays.asList(Color.WHITE, Color.DARK_AQUA));
    final private static String SPLIT = ":";
    final private static String FULL_WIDTH_SPLIT = "：";
    private static final Pattern PHRASE_SELECTOR_PATTERN = Pattern.compile("(\\{[^{}]*\\|[^{}]*\\})");

    public String getPhrase() {
        return Language.getPhrase(this);
    }

    public String getUserPhrase() {
        return Language.getUserPhrase(this);
    }

    public String getTranslatedPhrase() {
        return Language.getTranslatedPhrase(this);
    }

    public static String build(Phrase phrase, String... params) {
        String template = phrase.getTranslatedPhrase();
        if (template == null) {
            template = phrase.getPhrase();
        }

        String color = "";
        List<String> selectors = new ArrayList<>();
        List<String> args = new ArrayList<>();
        if (params != null) {
            for (int i = 0; i < params.length; i++) {
                String param = params[i];
                if (i == 0 && COLORS.contains(param)) {
                    color = param;
                    continue;
                }
                if (Selector.SELECTORS.contains(param)) {
                    selectors.add(param);
                    continue;
                }
                args.add(param == null ? "" : param);
            }
        }

        boolean capitalizeHeader = HEADERS.contains(phrase);
        String output = formatTemplate(template, args, selectors, color, capitalizeHeader, true);
        if (output == null) {
            output = formatTemplate(phrase.getPhrase(), args, selectors, color, capitalizeHeader, false);
        }

        if (!color.isEmpty()) {
            output = replaceFirstLiteral(output, SPLIT, SPLIT + color);
            output = replaceFirstLiteral(output, FULL_WIDTH_SPLIT, FULL_WIDTH_SPLIT + color);
            output = ChatMessage.parseQuotes(output, color);
        }

        return output;
    }

    private static String formatTemplate(String template, List<String> args, List<String> selectors, String color, boolean capitalizeHeader, boolean requireAllArgs) {
        if (template == null) {
            return "";
        }

        String output = capitalizeHeader ? StringUtils.capitalize(template, true) : template;
        for (String selector : selectors) {
            output = Selector.processSelection(output, selector, color);
        }

        if (args.isEmpty()) {
            return output;
        }

        boolean[] usedArgs = new boolean[args.size()];
        StringBuilder result = new StringBuilder(output.length());
        int i = 0;
        while (i < output.length()) {
            char c = output.charAt(i);
            if (c == '{') {
                int close = output.indexOf('}', i + 1);
                if (close > i + 1) {
                    int argIndex = parseNonNegativeInt(output, i + 1, close);
                    if (argIndex >= 0 && argIndex < args.size()) {
                        result.append(args.get(argIndex));
                        usedArgs[argIndex] = true;
                        i = close + 1;
                        continue;
                    }
                }
            }
            result.append(c);
            i++;
        }

        if (requireAllArgs) {
            for (boolean used : usedArgs) {
                if (!used) {
                    return null;
                }
            }
        }

        return result.toString();
    }

    private static int parseNonNegativeInt(String value, int start, int end) {
        int result = 0;
        for (int i = start; i < end; i++) {
            char c = value.charAt(i);
            if (c < '0' || c > '9') {
                return -1;
            }
            int digit = c - '0';
            if (result > (Integer.MAX_VALUE - digit) / 10) {
                return -1;
            }
            result = result * 10 + digit;
        }
        return result;
    }

    private static String replaceFirstLiteral(String text, String target, String replacement) {
        int index = text.indexOf(target);
        if (index < 0) {
            return text;
        }
        return new StringBuilder(text.length() - target.length() + replacement.length())
                .append(text, 0, index)
                .append(replacement)
                .append(text, index + target.length(), text.length())
                .toString();
    }

    public static String getPhraseSelector(Phrase phrase, String selector) {
        if (phrase == null || selector == null) {
            return "";
        }
        String translatedPhrase = phrase.getTranslatedPhrase();
        if (translatedPhrase == null) {
            translatedPhrase = phrase.getPhrase();
        }
        if (translatedPhrase == null) {
            return "";
        }

        Matcher patternMatch = PHRASE_SELECTOR_PATTERN.matcher(translatedPhrase);
        String match = "";
        if (patternMatch.find()) {
            String rawMatch = patternMatch.group(1);
            String selected = Selector.processSelection(rawMatch, selector, "");
            if (!rawMatch.equals(selected)) {
                match = selected;
            }
        }

        return match;
    }
}
