package net.anixty.ticksight.util

import net.minecraft.resources.ResourceKey
import net.minecraft.world.level.ChunkPos
//? if >=26.1 {
/*import net.minecraft.resources.Identifier as ResourceLocation*/
//?} else {
import net.minecraft.resources.ResourceLocation
//?}

fun ResourceKey<*>.locationId(): ResourceLocation =
    //? if >=26.1 {
    /*identifier()*/
    //?} else {
    location()
    //?}

internal fun packedChunk(x: Int, z: Int): Long =
    //? if >=26.1 {
    /*ChunkPos.pack(x, z)*/
    //?} else {
    ChunkPos.asLong(x, z)
    //?}
