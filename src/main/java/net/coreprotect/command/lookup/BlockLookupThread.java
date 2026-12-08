package net.coreprotect.command.lookup;

import java.sql.Statement;
import java.util.List;

import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.World;
import org.bukkit.block.Block;
import org.bukkit.block.BlockState;
import org.bukkit.command.Command;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Player;

import net.coreprotect.command.ui.UiContext;
import net.coreprotect.command.ui.UiFlag;
import net.coreprotect.config.ConfigHandler;
import net.coreprotect.database.lookup.BlockLookup;
import net.coreprotect.database.lookup.InteractionLookup;
import net.coreprotect.database.lookup.SignMessageLookup;
import net.coreprotect.listener.player.inspector.InspectorUiSupport;
import net.coreprotect.utility.WorldUtils;

public class BlockLookupThread extends LookupWorker {
    private final Command command;
    private final Block block;
    private final BlockState blockState;
    private final int worldId;
    private final int x;
    private final int y;
    private final int z;
    private final boolean coordinateOnly;
    private final int page;
    private final int limit;
    private final int type;
    private final Integer entitySpawnRowId;
    private final long inspectGeneration;

    public BlockLookupThread(CommandSender player, Command command, Block block, BlockState blockState, int page, int limit, int type, Integer entitySpawnRowId) {
        this(player, command, block, blockState, page, limit, type, entitySpawnRowId, ConfigHandler.inspectSessionStore().generation(), UiContext.current());
    }

    public BlockLookupThread(CommandSender player, Command command, Block block, BlockState blockState, int page, int limit, int type, Integer entitySpawnRowId, long inspectGeneration) {
        this(player, command, block, blockState, page, limit, type, entitySpawnRowId, inspectGeneration, UiContext.current());
    }

    public BlockLookupThread(CommandSender player, Command command, Block block, BlockState blockState, int page, int limit, int type, Integer entitySpawnRowId, long inspectGeneration, UiFlag uiFlag) {
        super(player, uiFlag);
        this.command = command;
        this.block = block;
        this.blockState = blockState;
        this.worldId = 0;
        this.x = 0;
        this.y = 0;
        this.z = 0;
        this.coordinateOnly = false;
        this.page = page;
        this.limit = limit;
        this.type = type;
        this.entitySpawnRowId = entitySpawnRowId;
        this.inspectGeneration = inspectGeneration;
    }

    /**
     * Folia-safe coordinate-only constructor (C3): avoids cross-Region {@code world.getBlockAt().getState()}.
     */
    public BlockLookupThread(CommandSender player, Command command, int worldId, int x, int y, int z, int page, int limit, int type, Integer entitySpawnRowId) {
        this(player, command, worldId, x, y, z, page, limit, type, entitySpawnRowId, ConfigHandler.inspectSessionStore().generation());
    }

    public BlockLookupThread(CommandSender player, Command command, int worldId, int x, int y, int z, int page, int limit, int type, Integer entitySpawnRowId, long inspectGeneration) {
        this(player, command, worldId, x, y, z, page, limit, type, entitySpawnRowId, inspectGeneration, UiContext.current());
    }

    public BlockLookupThread(CommandSender player, Command command, int worldId, int x, int y, int z, int page, int limit, int type, Integer entitySpawnRowId, long inspectGeneration, UiFlag uiFlag) {
        super(player, uiFlag);
        this.command = command;
        this.block = null;
        this.blockState = null;
        this.worldId = worldId;
        this.x = x;
        this.y = y;
        this.z = z;
        this.coordinateOnly = true;
        this.page = page;
        this.limit = limit;
        this.type = type;
        this.entitySpawnRowId = entitySpawnRowId;
        this.inspectGeneration = inspectGeneration;
    }

    @Override
    protected void query(Statement statement) {
        String cmdName = command != null ? command.getName() : null;
        try (UiContext.Scope ignored = UiContext.push(uiFlag)) {
            if (type == 8) {
                Location signLocation;
                if (coordinateOnly) {
                    World world = Bukkit.getServer() != null ? Bukkit.getServer().getWorld(WorldUtils.getWorldName(worldId)) : null;
                    signLocation = world != null ? new Location(world, x, y, z) : null;
                }
                else {
                    signLocation = blockState != null ? blockState.getLocation() : null;
                }
                List<String> results = SignMessageLookup.performLookup(cmdName, statement, signLocation, player, page, limit, inspectGeneration);
                if (isSenderConnected()) {
                    if (dialogMode) {
                        InspectorUiSupport.deliverThreadListResult((Player) player, cmdName, results, true, page, limit, inspectGeneration, requestSeq);
                    }
                    else {
                        InspectorUiSupport.sendChatListResult(player, results, true, cmdName);
                    }
                }
            }
            else if (coordinateOnly) {
                String result = type == 7
                        ? InteractionLookup.performCoordinateLookup(cmdName, statement, worldId, x, y, z, player, 0, page, limit, inspectGeneration)
                        : BlockLookup.performCoordinateLookup(cmdName, statement, worldId, x, y, z, null, player, 0, page, limit, entitySpawnRowId, inspectGeneration);
                if (isSenderConnected()) {
                    if (dialogMode) {
                        InspectorUiSupport.deliverThreadBlockResult((Player) player, cmdName, result, page, limit, inspectGeneration, requestSeq);
                    }
                    else {
                        InspectorUiSupport.sendChatBlockResult(player, result, cmdName);
                    }
                }
            }
            else {
                String result = type == 7
                        ? InteractionLookup.performLookup(cmdName, statement, block, player, 0, page, limit, inspectGeneration)
                        : BlockLookup.performLookup(cmdName, statement, blockState, player, 0, page, limit, entitySpawnRowId, inspectGeneration);
                if (isSenderConnected()) {
                    if (dialogMode) {
                        InspectorUiSupport.deliverThreadBlockResult((Player) player, cmdName, result, page, limit, inspectGeneration, requestSeq);
                    }
                    else {
                        InspectorUiSupport.sendChatBlockResult(player, result, cmdName);
                    }
                }
            }
        }
    }
}
