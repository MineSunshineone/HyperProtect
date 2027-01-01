package net.coreprotect.model.lookup;

import java.util.List;
import java.util.Locale;

import net.coreprotect.command.CommandArguments;
import net.coreprotect.command.parser.TimeParser;

public final class PageRequest {
    public static final PageRequest INVALID = new PageRequest(false, 0, 0, false);

    public final boolean pageOnly;
    public final int page;
    public final int rows;
    public final boolean older;

    private PageRequest(boolean pageOnly, int page, int rows) {
        this(pageOnly, page, rows, false);
    }

    private PageRequest(boolean pageOnly, int page, int rows, boolean older) {
        this.pageOnly = pageOnly;
        this.page = page;
        this.rows = rows;
        this.older = older;
    }

    public static PageRequest fromArgs(List<String> args) {
        if (args == null || args.isEmpty()) {
            return INVALID;
        }

        List<String> merged = CommandArguments.mergeSeparatedValues(args);
        if (merged.isEmpty()) {
            return INVALID;
        }

        PageAccumulator state = new PageAccumulator();
        int index = 0;
        for (String raw : merged) {
            if (!applyPageOnlyToken(state, raw, index)) {
                return INVALID;
            }
            index++;
        }

        return state.toPageOnlyRequest();
    }

    public static PageRequest extractFilteredPage(List<String> args) {
        if (args == null || args.isEmpty()) {
            return new PageRequest(false, 1, 0);
        }

        PageAccumulator state = new PageAccumulator();
        for (String raw : CommandArguments.mergeSeparatedValues(args)) {
            if (!applyFilteredToken(state, raw)) {
                return null;
            }
        }

        return new PageRequest(false, state.page > 0 ? state.page : 1, state.rows);
    }

    private static boolean applyPageOnlyToken(PageAccumulator state, String raw, int index) {
        String trimmed = raw == null ? "" : raw.trim();
        String lower = trimmed.toLowerCase(Locale.ROOT);
        if (lower.isEmpty()) {
            return true;
        }
        if (top.minesunshineone.hyperprotect.lookup.LookupPaginationGuidance.isOlderContinuationToken(lower)) {
            return state.applyOlderToken();
        }
        if (isPageKey(lower)) {
            return state.applyPageKey(trimmed);
        }
        if (isRowsKey(lower)) {
            return state.applyRowsKey(trimmed);
        }
        return index == 0 && state.applyInitialShorthand(trimmed, lower);
    }

    private static boolean applyFilteredToken(PageAccumulator state, String raw) {
        String trimmed = raw == null ? "" : raw.trim();
        String lower = trimmed.toLowerCase(Locale.ROOT);
        if (isPageKey(lower)) {
            return state.applyPageKey(trimmed);
        }
        if (isRowsKey(lower)) {
            return state.applyRowsKey(trimmed);
        }
        return true;
    }

    private static final class PageAccumulator {
        private int page;
        private int rows;
        private boolean older;

        private boolean applyOlderToken() {
            if (older || page > 0) {
                return false;
            }
            older = true;
            return true;
        }

        private boolean applyPageKey(String trimmed) {
            if (older) {
                return false;
            }
            String value = trimmed.substring("page:".length()).trim();
            if (value.contains(":")) {
                return applyColonPageAndRows(value);
            }
            int requested = TimeParser.parseRows(value);
            if (page > 0 || requested <= 0) {
                return false;
            }
            page = requested;
            return true;
        }

        private boolean applyColonPageAndRows(String value) {
            String[] parts = value.split(":", -1);
            if (parts.length != 2) {
                return false;
            }
            int parsedPage = TimeParser.parseRows(parts[0]);
            int parsedRows = TimeParser.parseRows(parts[1]);
            if (page > 0 || rows > 0 || parsedPage <= 0 || parsedRows <= 0) {
                return false;
            }
            page = parsedPage;
            rows = parsedRows;
            return true;
        }

        private boolean applyRowsKey(String trimmed) {
            int requested = TimeParser.parseRows(stripKey(trimmed, "rows:", "row:", "limit:"));
            if (rows > 0 || requested <= 0) {
                return false;
            }
            rows = requested;
            return true;
        }

        private boolean applyInitialShorthand(String trimmed, String lower) {
            if (lower.contains(":") && applyColonPageAndRows(trimmed)) {
                return true;
            }
            int parsedPage = TimeParser.parseRows(trimmed);
            if (parsedPage <= 0) {
                return false;
            }
            page = parsedPage;
            return true;
        }

        private PageRequest toPageOnlyRequest() {
            if (!older && page <= 0 && rows <= 0) {
                return INVALID;
            }
            return new PageRequest(true, page, rows, older);
        }
    }

    private static boolean isPageKey(String lower) {
        return lower.equals("page:") || lower.startsWith("page:");
    }

    private static boolean isRowsKey(String lower) {
        return lower.equals("rows:") || lower.startsWith("rows:")
                || lower.equals("row:") || lower.startsWith("row:")
                || lower.equals("limit:") || lower.startsWith("limit:");
    }

    private static String stripKey(String raw, String... keys) {
        String value = raw == null ? "" : raw.trim();
        String lower = value.toLowerCase(Locale.ROOT);
        for (String key : keys) {
            if (lower.startsWith(key)) {
                return value.substring(key.length()).trim();
            }
        }
        return value;
    }
}
