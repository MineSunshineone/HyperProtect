package top.minesunshineone.hyperprotect.runtime;

import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.regex.Pattern;

import org.bukkit.configuration.InvalidConfigurationException;
import org.bukkit.configuration.file.YamlConfiguration;

/** The same Maven-filtered descriptor is used by the server and by HP's startup checks. */
public final class BuildMetadata {
    private static final Pattern VERSION = Pattern.compile("^\\d+(?:\\.\\d+)*(?:-[0-9A-Za-z.-]+)?(?:\\+[0-9A-Za-z.-]+)?$");
    private static final Descriptor BUILD = readDescriptor();

    private record Descriptor(String version, String branch, String error) {}

    private BuildMetadata() {}

    public static String pluginVersion() { return BUILD.version(); }
    public static String editionBranch() { return BUILD.branch(); }
    public static String validationError() { return BUILD.error(); }

    private static Descriptor readDescriptor() {
        try (var stream = BuildMetadata.class.getResourceAsStream("/plugin.yml")) {
            if (stream == null) return invalid("Missing HyperProtect plugin.yml");
            var yaml = new YamlConfiguration();
            yaml.load(new InputStreamReader(stream, StandardCharsets.UTF_8));
            if (!"HyperProtect".equals(yaml.getString("name"))) return invalid("Unexpected plugin.yml identity");
            String version = yaml.getString("version", "").trim();
            if (!VERSION.matcher(version).matches() || !version.split("[-+]", 2)[0].matches(".*[1-9].*")) {
                return invalid("Invalid HyperProtect version in plugin.yml: " + version);
            }
            String branch = yaml.getString("branch", "").trim().replaceFirst("^-+", "").trim();
            if (branch.isBlank() || branch.startsWith("${")) return invalid("Invalid HyperProtect branch in plugin.yml");
            return new Descriptor(version, "-" + branch, null);
        }
        catch (IOException | InvalidConfigurationException failure) {
            return invalid("Cannot read HyperProtect plugin.yml: " + failure.getMessage());
        }
    }

    private static Descriptor invalid(String error) {
        return new Descriptor("", "", error);
    }
}
