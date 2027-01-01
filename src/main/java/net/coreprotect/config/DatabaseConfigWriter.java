package net.coreprotect.config;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.FileSystemException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.AclFileAttributeView;
import java.nio.file.attribute.DosFileAttributeView;
import java.nio.file.attribute.DosFileAttributes;
import java.nio.file.attribute.FileOwnerAttributeView;
import java.nio.file.attribute.PosixFileAttributeView;
import java.nio.file.attribute.PosixFileAttributes;
import java.util.Arrays;
import java.util.Locale;

import net.coreprotect.database.DatabaseType;

public final class DatabaseConfigWriter {

    private DatabaseConfigWriter() {
        throw new IllegalStateException("Utility class");
    }

    public static synchronized void persistDatabaseType(DatabaseType type) throws IOException {
        Path configFile = Paths.get(ConfigHandler.path).resolve(ConfigFile.CONFIG);
        persistDatabaseType(configFile, type);
    }

    static synchronized void persistDatabaseType(Path configFile, DatabaseType type) throws IOException {
        if (!Files.isRegularFile(configFile, LinkOption.NOFOLLOW_LINKS)) {
            throw new IOException("HyperProtect config is not a regular file: " + configFile);
        }

        byte[] original = Files.readAllBytes(configFile);
        byte[] updated = updateDatabaseType(original, type);
        if (Arrays.equals(original, updated)) {
            return;
        }

        writeAtomically(configFile, updated);
    }

    public static void writeAtomically(Path target, byte[] content) throws IOException {
        Path normalized = target.toAbsolutePath();
        if (Files.isSymbolicLink(normalized)) {
            normalized = normalized.toRealPath();
            if (!Files.isRegularFile(normalized, LinkOption.NOFOLLOW_LINKS)) {
                throw new IOException("Target symlink does not resolve to a regular file: " + target);
            }
        }
        Path directory = normalized.getParent();
        if (directory == null) {
            throw new IOException("Target file has no parent directory: " + target);
        }
        Files.createDirectories(directory);

        Path fileName = normalized.getFileName();
        String prefix = "." + (fileName != null ? fileName.toString() : "hyperprotect") + ".";
        Path temporary = Files.createTempFile(directory, prefix, ".tmp");
        boolean moved = false;
        try {
            Files.write(temporary, content, StandardOpenOption.TRUNCATE_EXISTING);
            try (FileChannel channel = FileChannel.open(temporary, StandardOpenOption.WRITE)) {
                channel.force(true);
            }
            if (Files.exists(normalized, LinkOption.NOFOLLOW_LINKS)) {
                copyAttributes(normalized, temporary);
            }
            moveWithFallback(temporary, normalized);
            moved = true;
            forceDirectory(directory);
        }
        finally {
            if (!moved) {
                Files.deleteIfExists(temporary);
            }
        }
    }

    private static void moveWithFallback(Path source, Path target) throws IOException {
        try {
            Files.move(source, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        }
        catch (AtomicMoveNotSupportedException ignored) {
            Files.move(source, target, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    private static byte[] updateDatabaseType(byte[] data, DatabaseType type) {
        String content = new String(data, StandardCharsets.UTF_8);
        String databaseType = type.getConfigKey();
        String lineSeparator = detectLineSeparator(content);
        boolean terminalLineSeparator = content.endsWith("\n") || content.endsWith("\r");
        boolean foundDatabaseType = false;
        int firstLineStart = content.startsWith("\uFEFF") ? 1 : 0;
        StringBuilder updated = new StringBuilder(content.length() + 32).append(content, 0, firstLineStart);

        int offset = firstLineStart;
        while (offset < content.length()) {
            int lineEnd = findLineEnd(content, offset);
            int nextOffset = advancePastLineBreak(content, lineEnd);

            String line = content.substring(offset, lineEnd);
            if (appendUpdatedConfigLine(updated, line, databaseType, type.isMySQL())) {
                foundDatabaseType = true;
            }
            updated.append(content, lineEnd, nextOffset);
            offset = nextOffset;
        }

        if (!foundDatabaseType) {
            appendMissingDatabaseTypeLine(updated, firstLineStart, databaseType, lineSeparator, terminalLineSeparator);
        }
        return updated.toString().getBytes(StandardCharsets.UTF_8);
    }

    private static int findLineEnd(String content, int offset) {
        int lineEnd = offset;
        while (lineEnd < content.length() && content.charAt(lineEnd) != '\r' && content.charAt(lineEnd) != '\n') {
            lineEnd++;
        }
        return lineEnd;
    }

    private static int advancePastLineBreak(String content, int lineEnd) {
        int nextOffset = lineEnd;
        if (nextOffset < content.length()) {
            char separator = content.charAt(nextOffset++);
            if (separator == '\r' && nextOffset < content.length() && content.charAt(nextOffset) == '\n') {
                nextOffset++;
            }
        }
        return nextOffset;
    }

    private static boolean appendUpdatedConfigLine(StringBuilder updated, String line, String databaseType, boolean useMysql) {
        String replaced = replaceScalar(line, "database-type", databaseType);
        if (replaced != null) {
            updated.append(replaced);
            return true;
        }
        String mysqlReplaced = replaceScalar(line, "use-mysql", Boolean.toString(useMysql));
        updated.append(mysqlReplaced == null ? line : mysqlReplaced);
        return false;
    }

    private static void appendMissingDatabaseTypeLine(
            StringBuilder updated,
            int firstLineStart,
            String databaseType,
            String lineSeparator,
            boolean terminalLineSeparator) {
        if (needsLeadingLineSeparator(updated, firstLineStart)) {
            updated.append(lineSeparator);
        }
        updated.append("database-type: ").append(databaseType);
        if (terminalLineSeparator) {
            updated.append(lineSeparator);
        }
    }

    private static boolean needsLeadingLineSeparator(StringBuilder updated, int firstLineStart) {
        if (updated.length() <= firstLineStart) {
            return false;
        }
        char lastChar = updated.charAt(updated.length() - 1);
        return lastChar != '\n' && lastChar != '\r';
    }

    private static String replaceScalar(String line, String expectedKey, String value) {
        int colon = findMatchingKeyColon(line, expectedKey);
        if (colon < 0) {
            return null;
        }

        int valueStart = skipWhitespaceForward(line, colon + 1);
        int comment = findComment(line, valueStart);
        int valueEnd = trimWhitespaceBackward(line, valueStart, comment < 0 ? line.length() : comment);

        String replacement = formatScalarReplacement(line, valueStart, valueEnd, value);
        String whitespace = line.substring(colon + 1, valueStart);
        if (whitespace.isEmpty()) {
            whitespace = " ";
        }
        String suffix = line.substring(valueEnd);
        if (comment == valueStart && suffix.startsWith("#")) {
            suffix = " " + suffix;
        }
        return line.substring(0, colon + 1) + whitespace + replacement + suffix;
    }

    private static int findMatchingKeyColon(String line, String expectedKey) {
        int first = skipWhitespaceForward(line, 0);
        if (first == line.length() || line.charAt(first) == '#') {
            return -1;
        }
        int colon = line.indexOf(':', first);
        if (colon < 0 || !line.substring(first, colon).trim().equalsIgnoreCase(expectedKey)) {
            return -1;
        }
        return colon;
    }

    private static int skipWhitespaceForward(String line, int start) {
        int index = start;
        while (index < line.length() && Character.isWhitespace(line.charAt(index))) {
            index++;
        }
        return index;
    }

    private static int trimWhitespaceBackward(String line, int start, int end) {
        int index = end;
        while (index > start && Character.isWhitespace(line.charAt(index - 1))) {
            index--;
        }
        return index;
    }

    private static String formatScalarReplacement(String line, int valueStart, int valueEnd, String value) {
        if (valueStart < valueEnd) {
            char firstChar = line.charAt(valueStart);
            if (firstChar == '\'' || firstChar == '"') {
                return firstChar + value + firstChar;
            }
        }
        return value;
    }

    static int findComment(String line, int start) {
        char first = start < line.length() ? line.charAt(start) : '\0';
        int scanStart = (first == '\'' || first == '"')
                ? scanPastQuotedPrefix(line, start, first)
                : start;
        for (int index = scanStart; index < line.length(); index++) {
            if (isCommentStart(line, start, index)) {
                return index;
            }
        }
        return -1;
    }

    private static int scanPastQuotedPrefix(String line, int start, char quote) {
        for (int index = start + 1; index < line.length(); index++) {
            char character = line.charAt(index);
            if (quote == '"' && character == '\\') {
                index++;
            }
            else if (character == quote) {
                if (quote == '\'' && index + 1 < line.length() && line.charAt(index + 1) == quote) {
                    index++;
                }
                else {
                    return index + 1;
                }
            }
        }
        return line.length();
    }

    private static boolean isCommentStart(String line, int valueStart, int index) {
        return line.charAt(index) == '#'
                && (index == valueStart || Character.isWhitespace(line.charAt(index - 1)));
    }

    private static String detectLineSeparator(String content) {
        int newline = content.indexOf('\n');
        if (newline >= 0) {
            return newline > 0 && content.charAt(newline - 1) == '\r' ? "\r\n" : "\n";
        }
        return content.indexOf('\r') >= 0 ? "\r" : System.lineSeparator();
    }

    private static void copyAttributes(Path source, Path target) throws IOException {
        boolean posixOwnerCopied = copyPosixAttributes(source, target);
        boolean aclOwnerCopied = copyAclAttributes(source, target);
        if (!posixOwnerCopied && !aclOwnerCopied) {
            copyOwnerAttribute(source, target);
        }
        copyDosAttributes(source, target);
    }

    private static boolean copyPosixAttributes(Path source, Path target) throws IOException {
        PosixFileAttributeView sourcePosix = Files.getFileAttributeView(source, PosixFileAttributeView.class, LinkOption.NOFOLLOW_LINKS);
        PosixFileAttributeView targetPosix = Files.getFileAttributeView(target, PosixFileAttributeView.class, LinkOption.NOFOLLOW_LINKS);
        if (sourcePosix == null || targetPosix == null) {
            return false;
        }
        boolean ownerCopied = false;
        PosixFileAttributes attributes = sourcePosix.readAttributes();
        try {
            targetPosix.setOwner(attributes.owner());
            ownerCopied = true;
        }
        catch (FileSystemException | UnsupportedOperationException ignored) {
            // Owner modification unsupported or unprivileged on target filesystem.
        }
        try {
            targetPosix.setGroup(attributes.group());
        }
        catch (FileSystemException | UnsupportedOperationException ignored) {
            // Group modification unsupported or unprivileged on target filesystem.
        }
        targetPosix.setPermissions(attributes.permissions());
        return ownerCopied;
    }

    private static boolean copyAclAttributes(Path source, Path target) throws IOException {
        AclFileAttributeView sourceAcl = Files.getFileAttributeView(source, AclFileAttributeView.class, LinkOption.NOFOLLOW_LINKS);
        AclFileAttributeView targetAcl = Files.getFileAttributeView(target, AclFileAttributeView.class, LinkOption.NOFOLLOW_LINKS);
        if (sourceAcl == null || targetAcl == null) {
            return false;
        }
        boolean ownerCopied = false;
        try {
            targetAcl.setOwner(sourceAcl.getOwner());
            ownerCopied = true;
        }
        catch (FileSystemException | UnsupportedOperationException ignored) {
            // ACL owner modification unsupported on target filesystem.
        }
        try {
            targetAcl.setAcl(sourceAcl.getAcl());
        }
        catch (FileSystemException | UnsupportedOperationException ignored) {
            // ACL entries unsupported on target filesystem.
        }
        return ownerCopied;
    }

    private static void copyOwnerAttribute(Path source, Path target) throws IOException {
        FileOwnerAttributeView sourceOwner = Files.getFileAttributeView(source, FileOwnerAttributeView.class, LinkOption.NOFOLLOW_LINKS);
        FileOwnerAttributeView targetOwner = Files.getFileAttributeView(target, FileOwnerAttributeView.class, LinkOption.NOFOLLOW_LINKS);
        if (sourceOwner != null && targetOwner != null) {
            try {
                targetOwner.setOwner(sourceOwner.getOwner());
            }
            catch (FileSystemException | UnsupportedOperationException ignored) {
                // Owner preservation unsupported on target filesystem.
            }
        }
    }

    private static void copyDosAttributes(Path source, Path target) throws IOException {
        DosFileAttributeView sourceDos = Files.getFileAttributeView(source, DosFileAttributeView.class, LinkOption.NOFOLLOW_LINKS);
        DosFileAttributeView targetDos = Files.getFileAttributeView(target, DosFileAttributeView.class, LinkOption.NOFOLLOW_LINKS);
        if (sourceDos != null && targetDos != null) {
            DosFileAttributes attributes = sourceDos.readAttributes();
            targetDos.setArchive(attributes.isArchive());
            targetDos.setHidden(attributes.isHidden());
            targetDos.setSystem(attributes.isSystem());
            targetDos.setReadOnly(attributes.isReadOnly());
        }
    }

    private static void forceDirectory(Path directory) {
        try (FileChannel channel = FileChannel.open(directory, StandardOpenOption.READ)) {
            channel.force(true);
        }
        catch (IOException | UnsupportedOperationException ignored) {
        }
    }
}
