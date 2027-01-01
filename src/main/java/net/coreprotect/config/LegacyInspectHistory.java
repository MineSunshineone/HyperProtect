package net.coreprotect.config;

import net.coreprotect.model.lookup.InspectSessionStore;

/** Decodes the historical dot-delimited inspector format without consulting live session maps. */
record LegacyInspectHistory(int x, int y, int z, int worldId, int x2, int y2, int z2, int rowsPerPage, Integer entityId) {
    static InspectSessionStore.InspectSession toSession(String history, int legacyType, int page, Integer entityId, long updatedAt) {
        LegacyInspectHistory parsed = parse(history, legacyType, entityId);
        return new InspectSessionStore.InspectSession(legacyType, parsed.x, parsed.y, parsed.z, parsed.worldId,
                parsed.x2, parsed.y2, parsed.z2, page, parsed.rowsPerPage, parsed.entityId, history, updatedAt);
    }

    private static LegacyInspectHistory parse(String history, int legacyType, Integer initialEntityId) {
        if (history == null) {
            return new LegacyInspectHistory(0, 0, 0, 0, 0, 0, 0, 0, initialEntityId);
        }
        String[] parts = history.split("\\.", -1);
        if (parts.length < 4) {
            return new LegacyInspectHistory(0, 0, 0, 0, 0, 0, 0, 0, initialEntityId);
        }
        int x = parseLegacyInt(parts[0], 0);
        int y = parseLegacyInt(parts[1], 0);
        int z = parseLegacyInt(parts[2], 0);
        int worldId = parseLegacyInt(parts[3], 0);
        if (legacyType == 1 && parts.length >= 8) {
            return new LegacyInspectHistory(
                    x, y, z, worldId,
                    parseLegacyInt(parts[4], x),
                    parseLegacyInt(parts[5], y),
                    parseLegacyInt(parts[6], z),
                    parseLegacyInt(parts[7], 0),
                    initialEntityId);
        }
        if (parts.length >= 6) {
            int rowsPerPage = parseLegacyInt(parts[5], 0);
            Integer entityId = resolveHistoryFallbackEntityId(parts, legacyType, initialEntityId);
            return new LegacyInspectHistory(x, y, z, worldId, x, y, z, rowsPerPage, entityId);
        }
        return new LegacyInspectHistory(x, y, z, worldId, 0, 0, 0, 0, initialEntityId);
    }

    private static Integer resolveHistoryFallbackEntityId(String[] parts, int legacyType, Integer entityId) {
        if (legacyType == 2 && entityId == null && parts.length > 6) {
            int parsedEntity = parseLegacyInt(parts[6], -1);
            if (parsedEntity >= 0) {
                return parsedEntity;
            }
        }
        return entityId;
    }

    private static int parseLegacyInt(String value, int fallback) {
        if (value == null || value.isEmpty()) {
            return fallback;
        }
        try {
            return Integer.parseInt(value);
        }
        catch (NumberFormatException e) {
            return fallback;
        }
    }
}
