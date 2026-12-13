package top.minesunshineone.hyperprotect.lookup;

/** Attached to the published session, never a global cursor keyed by player alone. */
public record PageTail(String target, int page, int limit, long time, long rowId, long expiresAt) {}
