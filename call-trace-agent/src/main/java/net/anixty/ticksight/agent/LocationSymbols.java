package net.anixty.ticksight.agent;

import java.util.Map;
import java.util.Set;

import static java.util.Map.entry;

/** Runtime names from the supported Mojang, Intermediary and Forge SRG mappings. */
final class LocationSymbols {
    private LocationSymbols() {}

    // Intermediary erases all Mojang package names. These are the top-level translations
    // of net.minecraft.world.level.block.entity on the supported 1.20.1/1.21.1/1.21.4 lines.
    private static final Set<String> BLOCK_ENTITY_PACKAGE = Set.of(
            "class_2573", "class_2580", "class_2582", "class_2586", "class_2587", "class_2589",
            "class_2591", "class_2593", "class_2595", "class_2597", "class_2599", "class_2601",
            "class_2603", "class_2605", "class_2608", "class_2609", "class_2611", "class_2614",
            "class_2615", "class_2618", "class_2619", "class_2621", "class_2624", "class_2625",
            "class_2627", "class_2631", "class_2633", "class_2636", "class_2640", "class_2643",
            "class_2646", "class_3719", "class_3720", "class_3721", "class_3722", "class_3723",
            "class_3751", "class_3866", "class_3924", "class_4482", "class_5558", "class_5560",
            "class_5561", "class_5562", "class_5704", "class_6090", "class_7132", "class_7133",
            "class_7446", "class_7716", "class_7717", "class_8172", "class_8173", "class_8174",
            "class_8239", "class_8242", "class_8526", "class_8887", "class_8961", "class_8962",
            "class_8963", "class_8965", "class_8966", "class_8967", "class_8971", "class_9199",
            "class_9202", "class_9203", "class_9204", "class_9205", "class_9206", "class_9208",
            "class_9307", "class_9766", "class_9895", "class_10166", "class_10323");

    static boolean blockEntityPackage(String owner) {
        if (owner.startsWith("net/minecraft/world/level/block/entity/")) return true;
        if (!owner.startsWith("net/minecraft/class_")) return false;
        int nested = owner.indexOf('$');
        return BLOCK_ENTITY_PACKAGE.contains(owner.substring("net/minecraft/".length(), nested < 0 ? owner.length() : nested));
    }

    private static final Map<String, String> TYPES = Map.ofEntries(
            entry("net/minecraft/class_2248", "net/minecraft/world/level/block/Block"),
            entry("net/minecraft/class_2680", "net/minecraft/world/level/block/state/BlockState"),
            entry("net/minecraft/class_5558", "net/minecraft/world/level/block/entity/BlockEntityTicker"),
            entry("net/minecraft/class_1297", "net/minecraft/world/entity/Entity"),
            entry("net/minecraft/class_1309", "net/minecraft/world/entity/LivingEntity"),
            entry("net/minecraft/class_2818", "net/minecraft/world/level/chunk/LevelChunk"),
            entry("net/minecraft/class_3215", "net/minecraft/server/level/ServerChunkCache"),
            entry("net/minecraft/class_3193", "net/minecraft/server/level/ChunkHolder"),
            entry("net/minecraft/class_3225", "net/minecraft/server/level/ServerPlayerGameMode"),
            entry("net/minecraft/class_3222", "net/minecraft/server/level/ServerPlayer"),
            entry("net/minecraft/class_4076", "net/minecraft/core/SectionPos"),
            entry("net/minecraft/class_1944", "net/minecraft/world/level/LightLayer"),
            entry("net/minecraft/class_1799", "net/minecraft/world/item/ItemStack"),
            entry("net/minecraft/class_1268", "net/minecraft/world/InteractionHand"),
            entry("net/minecraft/class_3965", "net/minecraft/world/phys/BlockHitResult"),
            entry("net/minecraft/class_2338", "net/minecraft/core/BlockPos"),
            entry("net/minecraft/class_1937", "net/minecraft/world/level/Level"),
            entry("net/minecraft/class_2586", "net/minecraft/world/level/block/entity/BlockEntity"),
            entry("net/minecraft/class_3218", "net/minecraft/server/level/ServerLevel"),
            entry("net/minecraft/class_3738", "net/minecraft/server/TickTask"),
            entry("net/minecraft/class_1255", "net/minecraft/util/thread/BlockableEventLoop"),
            entry("net/minecraft/class_3215$class_4212", "net/minecraft/server/level/ServerChunkCache$MainThreadExecutor"),
            entry("net/minecraft/class_2818$class_5563", "net/minecraft/world/level/chunk/LevelChunk$BoundTickingBlockEntity"),
            entry("net/minecraft/class_4970$class_4971", "net/minecraft/world/level/block/state/BlockBehaviour$BlockStateBase"),
            entry("net/minecraft/class_3610", "net/minecraft/world/level/material/FluidState")
    );

    private static final Map<String, String> MEMBERS = Map.ofEntries(
            entry("method_14226", "doTick"), entry("m_9240_", "doTick"),
            entry("method_9562", "getDrops"), entry("method_9609", "getDrops"),
            entry("method_9548", "entityInside"), entry("m_7892_", "entityInside"),
            entry("m_49869_", "getDrops"), entry("m_49874_", "getDrops"),
            entry("method_30311", "broadcastBlockEntityIfNeeded"), entry("m_288224_", "broadcastBlockEntityIfNeeded"),
            entry("m_155252_", "tick"),
            entry("method_5438", "getItem"), entry("method_5434", "removeItem"),
            entry("method_5447", "setItem"), entry("method_5444", "getMaxStackSize"),
            entry("method_5439", "getContainerSize"), entry("method_5441", "removeItemNoUpdate"),
            entry("method_58350", "getMaxStackSize"), entry("method_5492", "canPlaceItemThroughFace"),
            entry("method_5494", "getSlotsForFace"), entry("method_5493", "canTakeItemThroughFace"),
            entry("method_54869", "getLootTable"), entry("method_11016", "getBlockPos"),
            entry("method_10997", "getLevel"), entry("method_5864", "getType"),
            entry("method_5805", "isAlive"), entry("method_31481", "isRemoved"),
            entry("method_37908", "level"), entry("method_5989", "getLootTable"),
            entry("method_11002", "hasLevel"), entry("method_11010", "getBlockState"),
            entry("method_11015", "isRemoved"), entry("method_11017", "getType"),
            entry("method_31704", "isRemoved"), entry("method_31706", "getType"),
            entry("method_5628", "getId"), entry("method_5667", "getUUID"),
            entry("method_24515", "blockPosition"), entry("m_140036_", "sectionLightChanged"),
            entry("m_7179_", "useItemOn"), entry("m_6836_", "setItem"),
            entry("m_8020_", "getItem"), entry("m_7407_", "removeItem"),
            entry("m_6893_", "getMaxStackSize"), entry("m_6643_", "getContainerSize"),
            entry("m_8016_", "removeItemNoUpdate"), entry("m_7155_", "canPlaceItemThroughFace"),
            entry("m_7071_", "getSlotsForFace"), entry("m_7157_", "canTakeItemThroughFace"),
            entry("m_6469_", "hurt"), entry("m_142687_", "remove"),
            entry("m_6478_", "move"), entry("m_6095_", "getType"),
            entry("m_6074_", "kill"), entry("m_146870_", "discard"),
            entry("m_6084_", "isAlive"), entry("m_213877_", "isRemoved"),
            entry("m_9236_", "level"), entry("m_5743_", "getLootTable"),
            entry("m_5634_", "heal"), entry("m_151523_", "setBlockEntity"),
            entry("m_7260_", "sendBlockUpdated"), entry("m_46747_", "removeBlockEntity"),
            entry("m_151543_", "blockEntityChanged"), entry("m_6289_", "blockUpdated"),
            entry("m_6933_", "setBlock"), entry("m_7471_", "removeBlock"),
            entry("m_46953_", "destroyBlock"), entry("m_7731_", "setBlock"),
            entry("m_7740_", "destroyBlock"), entry("m_46961_", "destroyBlock"),
            entry("m_58904_", "getLevel"), entry("m_58898_", "hasLevel"),
            entry("m_58899_", "getBlockPos"), entry("m_58900_", "getBlockState"),
            entry("m_58901_", "isRemoved"), entry("m_58903_", "getType"),
            entry("m_142220_", "isRemoved"), entry("m_142280_", "getType"),
            entry("m_6978_", "setBlockState"), entry("m_62952_", "runPostLoad"),
            entry("m_62812_", "postProcessGeneration"), entry("m_156369_", "registerAllBlockEntitiesAfterLevelLoad"),
            entry("m_142170_", "addAndRegisterBlockEntity"), entry("m_19879_", "getId"),
            entry("m_20148_", "getUUID"), entry("m_20183_", "blockPosition"),
            entry("method_5784", "move"), entry("method_5643", "hurt"),
            entry("method_6025", "heal"), entry("method_5768", "kill"),
            entry("method_5650", "remove"), entry("method_31472", "discard"),
            entry("method_8652", "setBlock"), entry("method_30092", "setBlock"),
            entry("method_8650", "removeBlock"), entry("method_8651", "destroyBlock"),
            entry("method_30093", "destroyBlock"), entry("method_22352", "destroyBlock"),
            entry("method_8413", "sendBlockUpdated"), entry("method_8408", "blockUpdated"),
            entry("method_8524", "blockEntityChanged"), entry("method_8544", "removeBlockEntity"),
            entry("method_8438", "setBlockEntity"), entry("method_12010", "setBlockState"),
            entry("method_12206", "runPostLoad"), entry("method_12221", "postProcessGeneration"),
            entry("method_31713", "registerAllBlockEntitiesAfterLevelLoad"),
            entry("method_12216", "addAndRegisterBlockEntity"), entry("method_14262", "useItemOn"),
            entry("method_14012", "sectionLightChanged"),
            entry("method_3748", "tickServer"), entry("m_5705_", "tickServer"),
            entry("method_16209", "wrapRunnable"), entry("m_6681_", "wrapRunnable"),
            entry("method_18859", "doRunTask"), entry("m_6367_", "doRunTask"),
            entry("method_18858", "tell"), entry("m_6937_", "tell"),
            entry("method_18765", "tick"), entry("m_8793_", "tick"),
            entry("method_18762", "tickNonPassenger"), entry("m_8647_", "tickNonPassenger"),
            entry("method_18763", "tickPassenger"), entry("m_8662_", "tickPassenger"),
            entry("method_18203", "tickChunk"), entry("m_8714_", "tickChunk"),
            entry("method_14189", "tickBlock"), entry("m_184112_", "tickBlock"),
            entry("method_14171", "tickFluid"), entry("m_184076_", "tickFluid"),
            entry("method_52370", "tickPrecipitation"),
            entry("method_14174", "doBlockEvent"), entry("m_8698_", "doBlockEvent"),
            entry("method_41410", "neighborChanged"), entry("m_213960_", "neighborChanged"),
            entry("method_8492", "neighborChanged"), entry("m_46586_", "neighborChanged"),
            entry("method_26181", "handleNeighborChanged"), entry("m_60690_", "neighborChanged"),
            entry("method_31703", "tick"), entry("m_142224_", "tick"),
            entry("method_26199", "randomTick"), entry("m_222972_", "randomTick"),
            entry("method_15757", "randomTick"), entry("m_230562_", "randomTick")
    );

    static String type(String owner) { return TYPES.getOrDefault(owner, owner); }
    static String method(String name) { return MEMBERS.getOrDefault(name, name); }

    static String descriptor(String descriptor) {
        int start = descriptor.indexOf("Lnet/minecraft/class_");
        if (start < 0) return descriptor;
        var result = new StringBuilder(descriptor.length());
        int previous = 0;
        while (start >= 0) {
            int end = descriptor.indexOf(';', start);
            if (end < 0) return descriptor;
            result.append(descriptor, previous, start + 1).append(type(descriptor.substring(start + 1, end)));
            previous = end;
            start = descriptor.indexOf("Lnet/minecraft/class_", end + 1);
        }
        return result.append(descriptor, previous, descriptor.length()).toString();
    }
}
