package net.coreprotect.config;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.StringReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;

public final class ConfigCleanup {

    private ConfigCleanup() {
    }

    public static void cleanup(Path configPath, Set<String> allowedKeys) throws IOException {
        Objects.requireNonNull(configPath, "configPath");
        Objects.requireNonNull(allowedKeys, "allowedKeys");
        if (Files.isSymbolicLink(configPath) || !Files.isRegularFile(configPath, LinkOption.NOFOLLOW_LINKS)) {
            return;
        }

        String rawContent = new String(Files.readAllBytes(configPath), StandardCharsets.UTF_8);
        boolean hasBom = rawContent.startsWith("\uFEFF");
        String content = hasBom ? rawContent.substring(1) : rawContent;
        if (content.isEmpty()) {
            return;
        }

        String lineSeparator = detectLineSeparator(content);
        List<String> lines = readLines(content);
        CleanupState state = new CleanupState(normalizeAllowedKeys(allowedKeys), lines.size());
        for (String line : lines) {
            state.processLine(line);
        }
        state.finish();

        if (!state.changed && state.output.size() == lines.size()) {
            return;
        }

        DatabaseConfigWriter.writeAtomically(
                configPath,
                formatRewrittenContent(state.output, hasBom, lineSeparator, content.length()));
    }

    private static byte[] formatRewrittenContent(List<String> output, boolean hasBom, String lineSeparator, int capacity) {
        StringBuilder rewritten = new StringBuilder(capacity);
        if (hasBom && !output.isEmpty()) {
            rewritten.append('\uFEFF');
        }
        for (String line : output) {
            rewritten.append(line).append(lineSeparator);
        }
        return rewritten.toString().getBytes(StandardCharsets.UTF_8);
    }

    private static final class CleanupState {

        private final Set<String> normalizedAllowed;
        private final List<String> output;
        private final List<String> pendingComments = new ArrayList<>();
        private boolean lastBlank = false;
        private boolean changed = false;
        private boolean keepingParentBlock = true;

        private CleanupState(Set<String> normalizedAllowed, int initialCapacity) {
            this.normalizedAllowed = normalizedAllowed;
            this.output = new ArrayList<>(initialCapacity);
        }

        private void processLine(String line) {
            String trimmed = line.trim();
            if (trimmed.isEmpty()) {
                handleBlankLine(line);
                return;
            }
            if (trimmed.startsWith("#")) {
                pendingComments.add(line);
                return;
            }
            int indent = leadingIndent(line);
            String key = parseKey(line);
            if (key == null) {
                handleNonKeyLine(line, indent);
                return;
            }
            handleKeyLine(line, indent, key);
        }

        private void handleBlankLine(String line) {
            lastBlank = flushComments(pendingComments, output, lastBlank);
            if (lastBlank) {
                changed = true;
            }
            else {
                output.add(line);
                lastBlank = true;
            }
        }

        private void handleNonKeyLine(String line, int indent) {
            if (indent > 0 && !keepingParentBlock) {
                pendingComments.clear();
                changed = true;
                return;
            }
            flushComments(pendingComments, output, lastBlank);
            output.add(line);
            lastBlank = false;
        }

        private void handleKeyLine(String line, int indent, String key) {
            boolean keep;
            if (indent == 0) {
                keep = normalizedAllowed.contains(key);
                keepingParentBlock = keep;
            }
            else {
                keep = keepingParentBlock || normalizedAllowed.contains(key);
            }

            if (keep) {
                flushComments(pendingComments, output, lastBlank);
                output.add(line);
                lastBlank = false;
            }
            else {
                pendingComments.clear();
                changed = true;
            }
        }

        private void finish() {
            flushComments(pendingComments, output, lastBlank);
            while (!output.isEmpty() && isBlankLine(output.get(output.size() - 1))) {
                output.remove(output.size() - 1);
                changed = true;
            }
        }
    }

    private static Set<String> normalizeAllowedKeys(Set<String> allowedKeys) {
        Set<String> normalized = new HashSet<>(allowedKeys.size());
        for (String key : allowedKeys) {
            if (key != null) {
                String trimmed = key.trim().toLowerCase(Locale.ROOT);
                if (!trimmed.isEmpty()) {
                    normalized.add(trimmed);
                }
            }
        }
        return normalized;
    }

    private static List<String> readLines(String content) throws IOException {
        List<String> lines = new ArrayList<>();
        try (BufferedReader reader = new BufferedReader(new StringReader(content))) {
            for (String line = reader.readLine(); line != null; line = reader.readLine()) {
                lines.add(line);
            }
        }
        return lines;
    }

    private static boolean flushComments(List<String> pendingComments, List<String> output, boolean lastBlank) {
        if (pendingComments.isEmpty()) {
            return lastBlank;
        }
        output.addAll(pendingComments);
        pendingComments.clear();
        return false;
    }

    private static int leadingIndent(String line) {
        int i = 0;
        while (i < line.length() && Character.isWhitespace(line.charAt(i))) {
            i++;
        }
        return i;
    }

    private static String parseKey(String line) {
        int split = line.indexOf(':');
        if (split < 0) {
            return null;
        }
        String key = line.substring(0, split).trim();
        if (key.isEmpty()) {
            return null;
        }
        return key.toLowerCase(Locale.ROOT);
    }

    private static boolean isBlankLine(String line) {
        return line.trim().isEmpty();
    }

    private static String detectLineSeparator(String content) {
        int newline = content.indexOf('\n');
        if (newline >= 0) {
            return newline > 0 && content.charAt(newline - 1) == '\r' ? "\r\n" : "\n";
        }
        return content.indexOf('\r') >= 0 ? "\r" : Config.LINE_SEPARATOR;
    }
}
