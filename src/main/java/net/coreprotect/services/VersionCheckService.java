package net.coreprotect.services;

import org.bukkit.Bukkit;

import net.coreprotect.utility.MinecraftVersion;
import net.coreprotect.config.ConfigHandler;
import net.coreprotect.language.Phrase;
import net.coreprotect.utility.Chat;
import net.coreprotect.utility.Color;
import net.coreprotect.utility.VersionUtils;
import net.coreprotect.utility.ErrorReporter;
import top.minesunshineone.hyperprotect.runtime.BuildMetadata;

/**
 * Service responsible for checking compatibility of Minecraft, Java versions,
 * and plugin branch validation.
 */
public class VersionCheckService {

    private VersionCheckService() {
        throw new IllegalStateException("Utility class");
    }

    /**
     * Performs all necessary version checks during plugin startup
     *
     * @return true if all version checks pass, false otherwise
     */
    public static boolean performVersionChecks() {
        return performVersionChecks(ConfigHandler.isPaper);
    }

    static boolean performVersionChecks(boolean isPaper) {
        try {
            // Check server platform compatibility (Paper/Folia/Purpur/Leaves 1.21+ required)
            if (!isPaper) {
                Chat.console(Phrase.build(Phrase.VERSION_REQUIRED, "Paper/Folia/Purpur/Leaves", ConfigHandler.MINECRAFT_VERSION));
                return false;
            }

            // Check Minecraft version compatibility
            MinecraftVersion version = MinecraftVersion.parse(Bukkit.getServer().getBukkitVersion());
            String currentVersion = version.raw();
            if (version.isUnknown()) {
                Chat.console(Phrase.build(Phrase.VERSION_INCOMPATIBLE, "Minecraft", Bukkit.getServer().getBukkitVersion()));
                return false;
            }
            if (version.compareTo(MinecraftVersion.parse(ConfigHandler.MINECRAFT_VERSION)) < 0) {
                Chat.console(Phrase.build(Phrase.VERSION_REQUIRED, "Minecraft", ConfigHandler.MINECRAFT_VERSION));
                return false;
            }

            if (version.compareTo(MinecraftVersion.parse(ConfigHandler.LATEST_VERSION)) > 0 && VersionUtils.isCommunityEdition()) {
                Chat.console(Phrase.build(Phrase.VERSION_INCOMPATIBLE, "Minecraft", currentVersion));
                return false;
            }

            // Check Java version compatibility
            Runtime.Version runtimeVersion = Runtime.version();
            String currentJavaVersion = runtimeVersion.feature() + "." + runtimeVersion.interim();
            if (VersionUtils.newVersion(currentJavaVersion, ConfigHandler.JAVA_VERSION)) {
                Chat.console(Phrase.build(Phrase.VERSION_REQUIRED, "Java", ConfigHandler.JAVA_VERSION));
                return false;
            }

            // Build metadata validation
            String metadataError = BuildMetadata.validationError();
            if (metadataError != null) {
                Chat.sendConsoleMessage(Color.RED + "[HyperProtect] " + metadataError);
                return false;
            }

            // Patch version validation
            if (VersionUtils.newVersion(ConfigHandler.PATCH_VERSION, VersionUtils.getPluginVersion()) && !VersionUtils.isBranch("dev")) {
                Chat.console(Phrase.build(Phrase.VERSION_INCOMPATIBLE, "HyperProtect", "v" + VersionUtils.getPluginVersion()));
                Chat.sendConsoleMessage(Color.GREY + "[HyperProtect] " + Phrase.build(Phrase.INVALID_BRANCH_2));
                return false;
            }

            // Branch validation
            if (ConfigHandler.EDITION_BRANCH.length() == 0) {
                Chat.sendConsoleMessage(Color.RED + "[HyperProtect] " + Phrase.build(Phrase.INVALID_BRANCH_1));
                Chat.sendConsoleMessage(Color.GREY + "[HyperProtect] " + Phrase.build(Phrase.INVALID_BRANCH_2));
                Chat.sendConsoleMessage(Color.GREY + "[HyperProtect] " + Phrase.build(Phrase.INVALID_BRANCH_3));
                return false;
            }

            // Store Minecraft server version for later use
            ConfigHandler.SERVER_VERSION = version.toAdapterVersion();
        }
        catch (Exception e) {
            ErrorReporter.report(e);
            return false;
        }

        return true;
    }
}
