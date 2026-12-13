package top.minesunshineone.hyperprotect.status;

import net.coreprotect.language.Phrase;
import net.coreprotect.utility.Color;

/** Additional status fields without changing the public StatusSnapshot constructor. */
public final class StatusDetails {
    private StatusDetails() {}

    public static String versions(ReleaseStatus release, String initialDbVersion) {
        String latest = switch (release.state()) {
            case DISABLED -> Color.GREY + Phrase.build(Phrase.STATUS_UPDATE_DISABLED);
            case PENDING -> Color.GREY + Phrase.build(Phrase.STATUS_UPDATE_PENDING);
            case UNAVAILABLE -> Color.YELLOW + Phrase.build(Phrase.STATUS_UPDATE_UNAVAILABLE);
            case CACHED -> Color.GREY + Phrase.build(Phrase.STATUS_UPDATE_CACHED, tag(release.version()));
            case CHECKED -> release.updateAvailable()
                    ? Color.YELLOW + Phrase.build(Phrase.STATUS_UPDATE_AVAILABLE, tag(release.version()))
                    : Color.WHITE + tag(release.version());
        };
        String line = Color.AQUA + Phrase.build(Phrase.LATEST_VERSION, latest);
        if (initialDbVersion != null && !initialDbVersion.isBlank()) {
            line += Color.DARK_GREY + "  |  " + Color.GREY + Phrase.build(Phrase.FIRST_VERSION, Color.WHITE + tag(initialDbVersion));
        }
        return line;
    }

    private static String tag(String version) {
        return version.startsWith("v") || version.startsWith("V") ? version : "v" + version;
    }
}
