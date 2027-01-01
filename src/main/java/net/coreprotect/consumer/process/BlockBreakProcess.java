package net.coreprotect.consumer.process;

import net.coreprotect.database.ConsumerWriteBatch;
import java.util.List;
import java.util.Map;

import org.bukkit.Material;
import org.bukkit.block.BlockState;
import org.bukkit.block.CreatureSpawner;
import org.bukkit.block.Skull;

import net.coreprotect.consumer.Consumer;
import net.coreprotect.consumer.QueuePayload;
import net.coreprotect.database.logger.BlockBreakLogger;
import net.coreprotect.database.logger.SkullBreakLogger;
import net.coreprotect.utility.BlockUtils;
import net.coreprotect.utility.EntityUtils;
import net.coreprotect.utility.MaterialUtils;
import net.coreprotect.worldedit.WorldEditBlockState;

class BlockBreakProcess {

    static void process(ConsumerWriteBatch preparedStmt, ConsumerWriteBatch preparedStmtSkulls, int batchCount, int processId, int id, Material blockType, int blockDataId, Material replaceType, int forceData, String user, Object object, String blockData) {
        if (!(object instanceof BlockState)) {
            return;
        }
        BlockState block = (BlockState) object;
        int resolvedDataId = resolveBlockDataId(block, blockType, blockDataId, processId, id);
        boolean matchingMaterial = blockType == null || blockType == block.getType();
        List<Object> meta = matchingMaterial ? BlockUtils.processMeta(block) : null;
        if (isSkullBlock(block, blockType, matchingMaterial)) {
            SkullBreakLogger.log(preparedStmt, preparedStmtSkulls, batchCount, user, block, meta, blockData);
        }
        else {
            BlockBreakLogger.log(preparedStmt, batchCount, user, block.getLocation(), blockType, resolvedDataId, meta, blockData, blockData);
        }
    }

    private static int resolveBlockDataId(BlockState block, Material blockType, int blockDataId, int processId, int id) {
        if (blockDataId >= 0) {
            return blockDataId;
        }
        if (blockType == Material.SPAWNER && block instanceof CreatureSpawner) {
            return EntityUtils.getSpawnerType(((CreatureSpawner) block).getSpawnedType());
        }
        if (blockType == Material.PAINTING) {
            return resolvePaintingArtId(processId, id);
        }
        return blockDataId;
    }

    private static int resolvePaintingArtId(int processId, int id) {
        Map<Integer, Object> consumerObjects = Consumer.buffers().objects.get(processId);
        Object detail = consumerObjects != null ? QueuePayload.detail(consumerObjects.get(id)) : null;
        if (detail instanceof String && !((String) detail).isEmpty()) {
            int resolvedArtId = MaterialUtils.getArtId((String) detail, true);
            return resolvedArtId > 0 ? resolvedArtId : 0;
        }
        return 0;
    }

    private static boolean isSkullBlock(BlockState block, Material blockType, boolean matchingMaterial) {
        if (blockType == null || !matchingMaterial) {
            return false;
        }
        return block instanceof Skull || (block instanceof WorldEditBlockState && BlockUtils.isSkull(blockType));
    }
}
