package top.minesunshineone.hyperprotect.lookup;

import static net.coreprotect.database.LookupRaw.*;
import static top.minesunshineone.hyperprotect.lookup.LookupPlanner.*;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.UUID;

import org.bukkit.Location;

import net.coreprotect.database.DatabaseType;
import net.coreprotect.database.TablePrefix;
import net.coreprotect.model.action.EntityActionFilter;
import net.coreprotect.model.lookup.LookupCursor;
import net.coreprotect.model.lookup.LookupRollbackState;

final class FilterContext {
    boolean needsCandidateCte;
    boolean summaryMultipleArms;
    final List<NamedCte> materializedCtes = new ArrayList<>(4);

    void addMaterializedCte(String name, BoundSql query) {
        materializedCtes.add(new NamedCte(name, query));
    }
    final TablePrefix prefix;
    final DatabaseType type;
    final boolean lookup;
    final boolean count;
    final int countLimit;
    final boolean summary;
    final boolean restrictWorld;
    final int locationWorldId;
    final Integer[] radius;
    final Integer[] sourceBounds;
    final Location location;
    final List<Integer> actionList;
    final EntityActionFilter entityActionFilter;
    final boolean standardActionLookup;
    final boolean inventoryQuery;
    final boolean validAction;
    final int[] resolvedActions;
    final int[] itemExcludeActions;
    final boolean usernameLookup;
    final boolean messageLookup;
    final boolean sessionLookup;
    final boolean signLookup;
    final boolean unsupportedLocation;
    final List<String> checkUuids;
    final boolean usernameCheckNonGlobal;
    final Set<String> includedUsernameUuids;
    final Set<String> excludedUsernameUuids;
    final int[] includedUserIds;
    final int[] excludedUserIds;
    final boolean hasExcludeUsersFilter;
    final boolean restrictTypes;
    final int[] includeBlockArr;
    final int[] includeEntityArr;
    final int[] excludeBlockArr;
    final int[] excludeEntityArr;
    final boolean hasExcludeMaterial;
    final boolean hasExcludeEntity;
    final long startTime;
    final long endTime;
    final LookupRollbackState rollbackState;
    final Bounds rolledBackBounds;
    final Integer entityContainerId;
    final boolean entitySpawnLocation;
    final boolean entityContainerLocation;
    final boolean entityInteractionLocation;
    final boolean currentEntityRadius;
    final boolean crossWorldOnly;
    final UUID[] loadedCandidatesArr;
    final UUID[] loadedUuidsArr;
    final ResolvedEntitySpawns resolvedEntitySpawns;
    net.coreprotect.model.lookup.RowAmountRange amountRange;
    final List<String> messageFilters;
    final LookupCursor cursor;
    LookupCursor windowTail;
    final boolean multiArmSplitBlock;
    final String blockIndexHint;

    FilterContext(TablePrefix prefix, DatabaseType type, boolean lookup, boolean count, int countLimit, boolean summary,
            boolean restrictWorld, int locationWorldId, Integer[] radius, Integer[] sourceBounds, Location location,
            List<Integer> actionList, EntityActionFilter entityActionFilter, boolean standardActionLookup,
            boolean inventoryQuery, boolean validAction, int[] resolvedActions, int[] itemExcludeActions,
            boolean usernameLookup, boolean messageLookup, boolean sessionLookup, boolean signLookup,
            boolean unsupportedLocation, List<String> checkUuids, boolean usernameCheckNonGlobal,
            Set<String> includedUsernameUuids, Set<String> excludedUsernameUuids,
            int[] includedUserIds, int[] excludedUserIds, boolean hasExcludeUsersFilter,
            boolean restrictTypes, int[] includeBlockArr, int[] includeEntityArr,
            int[] excludeBlockArr, int[] excludeEntityArr, boolean hasExcludeMaterial, boolean hasExcludeEntity,
            long startTime, long endTime, LookupRollbackState rollbackState, Bounds rolledBackBounds,
            Integer entityContainerId, boolean entitySpawnLocation, boolean entityContainerLocation,
            boolean entityInteractionLocation, boolean currentEntityRadius, boolean crossWorldOnly,
            UUID[] loadedCandidatesArr, UUID[] loadedUuidsArr, ResolvedEntitySpawns resolvedEntitySpawns,
            List<String> messageFilters, LookupCursor cursor, boolean multiArmSplitBlock, String blockIndexHint) {
        this.prefix = prefix;
        this.type = type;
        this.lookup = lookup;
        this.count = count;
        this.countLimit = countLimit;
        this.summary = summary;
        this.restrictWorld = restrictWorld;
        this.locationWorldId = locationWorldId;
        this.radius = radius;
        this.sourceBounds = sourceBounds;
        this.location = location;
        this.actionList = actionList;
        this.entityActionFilter = entityActionFilter;
        this.standardActionLookup = standardActionLookup;
        this.inventoryQuery = inventoryQuery;
        this.validAction = validAction;
        this.resolvedActions = resolvedActions;
        this.itemExcludeActions = itemExcludeActions;
        this.usernameLookup = usernameLookup;
        this.messageLookup = messageLookup;
        this.sessionLookup = sessionLookup;
        this.signLookup = signLookup;
        this.unsupportedLocation = unsupportedLocation;
        this.checkUuids = checkUuids;
        this.usernameCheckNonGlobal = usernameCheckNonGlobal;
        this.includedUsernameUuids = includedUsernameUuids;
        this.excludedUsernameUuids = excludedUsernameUuids;
        this.includedUserIds = includedUserIds;
        this.excludedUserIds = excludedUserIds;
        this.hasExcludeUsersFilter = hasExcludeUsersFilter;
        this.restrictTypes = restrictTypes;
        this.includeBlockArr = includeBlockArr;
        this.includeEntityArr = includeEntityArr;
        this.excludeBlockArr = excludeBlockArr;
        this.excludeEntityArr = excludeEntityArr;
        this.hasExcludeMaterial = hasExcludeMaterial;
        this.hasExcludeEntity = hasExcludeEntity;
        this.startTime = startTime;
        this.endTime = endTime;
        this.rollbackState = rollbackState;
        this.rolledBackBounds = rolledBackBounds;
        this.entityContainerId = entityContainerId;
        this.entitySpawnLocation = entitySpawnLocation;
        this.entityContainerLocation = entityContainerLocation;
        this.entityInteractionLocation = entityInteractionLocation;
        this.currentEntityRadius = currentEntityRadius;
        this.crossWorldOnly = crossWorldOnly;
        this.loadedCandidatesArr = loadedCandidatesArr;
        this.loadedUuidsArr = loadedUuidsArr;
        this.resolvedEntitySpawns = resolvedEntitySpawns;
        this.messageFilters = messageFilters;
        this.cursor = cursor;
        this.multiArmSplitBlock = multiArmSplitBlock;
        this.blockIndexHint = blockIndexHint;
    }
}
