package top.minesunshineone.hyperprotect.status;

import java.util.Objects;

/** Last stable release observed by the updater. An available release is not necessarily an upgrade. */
public record ReleaseStatus(State state, String version, boolean updateAvailable) {
    public enum State { DISABLED, PENDING, CHECKED, UNAVAILABLE, CACHED }

    public static final ReleaseStatus DISABLED = new ReleaseStatus(State.DISABLED, null, false);
    public static final ReleaseStatus PENDING = new ReleaseStatus(State.PENDING, null, false);

    public static ReleaseStatus checked(String version, boolean updateAvailable) {
        return new ReleaseStatus(State.CHECKED, Objects.requireNonNull(version), updateAvailable);
    }

    public ReleaseStatus failed() {
        return new ReleaseStatus(version == null ? State.UNAVAILABLE : State.CACHED, version, updateAvailable);
    }

    /** Existing notification callers must never announce an equal or older release. */
    public String upgradeVersion() {
        return updateAvailable ? version : null;
    }
}
