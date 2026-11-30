package net.anixty.ticksight.server

import kotlinx.serialization.Serializable
import net.anixty.ticksight.util.locationId
import net.minecraft.core.BlockPos
import net.minecraft.resources.ResourceKey
import net.minecraft.world.level.Level
import net.minecraft.world.phys.Vec3

/** Integer block bounds, with the upper X/Z edges excluded. */
@Serializable
data class XzRect(val minX: Int, val minZ: Int, val maxX: Int, val maxZ: Int) {
    fun contains(x: Double, z: Double) = x >= minX && x < maxX && z >= minZ && z < maxZ
    fun intersects(minX: Double, minZ: Double, maxX: Double, maxZ: Double) =
        this.minX < maxX && this.maxX > minX && this.minZ < maxZ && this.maxZ > minZ
}

internal fun parseXzRects(value: String): List<XzRect>? {
    if (value.isEmpty()) return null
    return value.split(';').map { part ->
        val bounds = part.split(',').map { it.toIntOrNull() ?: return null }
        if (bounds.size != 4 || bounds.any { it !in -60_000_000..60_000_000 } || bounds[0] >= bounds[2] || bounds[1] >= bounds[3]) return null
        XzRect(bounds[0], bounds[1], bounds[2], bounds[3])
    }
}

internal sealed interface ProfileArea {
    val dimension: ResourceKey<Level>
    fun contains(x: Double, y: Double, z: Double): Boolean
    fun label(): String

    data class Dimension(override val dimension: ResourceKey<Level>) : ProfileArea {
        override fun contains(x: Double, y: Double, z: Double): Boolean = true
        override fun label(): String = dimension.locationId().toString()
    }

    data class Radius(
        override val dimension: ResourceKey<Level>,
        val center: Vec3,
        val radius: Double,
        val shape: Shape,
        val worldFloor: Int
    ) : ProfileArea {
        enum class Shape { CIRCLE, SPHERE }

        private val radiusSquared = radius * radius

        override fun contains(x: Double, y: Double, z: Double): Boolean {
            val dx = x - center.x
            val dz = z - center.z
            val horizontalSquared = dx * dx + dz * dz
            if (shape == Shape.CIRCLE) return y >= worldFloor && y <= center.y && horizontalSquared <= radiusSquared
            val dy = y - center.y
            return horizontalSquared + dy * dy <= radiusSquared
        }

        override fun label(): String =
            "${dimension.locationId()} · ${shape.name.lowercase()} radius $radius at (${center.x}, ${center.y}, ${center.z})"
    }

    data class Box(
        override val dimension: ResourceKey<Level>,
        val first: BlockPos,
        val second: BlockPos
    ) : ProfileArea {
        private val minX = minOf(first.x, second.x)
        private val minY = minOf(first.y, second.y)
        private val minZ = minOf(first.z, second.z)
        private val maxX = maxOf(first.x, second.x)
        private val maxY = maxOf(first.y, second.y)
        private val maxZ = maxOf(first.z, second.z)

        override fun contains(x: Double, y: Double, z: Double): Boolean =
            x >= minX && x < maxX.toDouble() + 1 &&
                y >= minY && y < maxY.toDouble() + 1 &&
                z >= minZ && z < maxZ.toDouble() + 1

        override fun label(): String =
            "${dimension.locationId()} · box ($minX, $minY, $minZ) to ($maxX, $maxY, $maxZ)"
    }

    data class Chunks(
        override val dimension: ResourceKey<Level>,
        val firstX: Int, val firstZ: Int,
        val secondX: Int, val secondZ: Int
    ) : ProfileArea {
        private val minX = minOf(firstX, secondX).toLong() * 16
        private val minZ = minOf(firstZ, secondZ).toLong() * 16
        private val endX = (maxOf(firstX, secondX).toLong() + 1) * 16
        private val endZ = (maxOf(firstZ, secondZ).toLong() + 1) * 16

        override fun contains(x: Double, y: Double, z: Double): Boolean =
            x >= minX && x < endX && z >= minZ && z < endZ

        override fun label(): String =
            "${dimension.locationId()} · chunks (${minOf(firstX, secondX)}, ${minOf(firstZ, secondZ)}) " +
                "to (${maxOf(firstX, secondX)}, ${maxOf(firstZ, secondZ)})"
    }

    data class Xz(override val dimension: ResourceKey<Level>, val rects: List<XzRect>) : ProfileArea {
        override fun contains(x: Double, y: Double, z: Double) = rects.any { it.contains(x, z) }
        override fun label() = "${dimension.locationId()} · XZ " +
            rects.joinToString(";") { "${it.minX},${it.minZ},${it.maxX},${it.maxZ}" }
    }
}

internal enum class ChunkMembership { INSIDE, OUTSIDE, OVERLAP }

/** Classifies a whole chunk column. A Y-limited selection cannot prove membership from X/Z alone. */
internal fun ProfileArea?.chunkMembership(level: ResourceKey<Level>, x: Int, z: Int): ChunkMembership {
    if (this == null) return ChunkMembership.INSIDE
    if (dimension != level) return ChunkMembership.OUTSIDE
    val left = x * 16L
    val top = z * 16L
    return when (this) {
        is ProfileArea.Dimension -> ChunkMembership.INSIDE
        is ProfileArea.Chunks -> if (contains(left.toDouble(), 0.0, top.toDouble())) ChunkMembership.INSIDE else ChunkMembership.OUTSIDE
        is ProfileArea.Box -> {
            if (left > maxOf(first.x, second.x) || left + 16 <= minOf(first.x, second.x) ||
                top > maxOf(first.z, second.z) || top + 16 <= minOf(first.z, second.z)) ChunkMembership.OUTSIDE
            else ChunkMembership.OVERLAP
        }
        is ProfileArea.Radius -> {
            if (shape == ProfileArea.Radius.Shape.CIRCLE && center.y < worldFloor) return ChunkMembership.OUTSIDE
            val dx = center.x - center.x.coerceIn(left.toDouble(), left + 16.0)
            val dz = center.z - center.z.coerceIn(top.toDouble(), top + 16.0)
            val dist = dx * dx + dz * dz
            if (dist > radius * radius || dist == radius * radius && (center.x >= left + 16 || center.z >= top + 16))
                ChunkMembership.OUTSIDE else ChunkMembership.OVERLAP
        }
        is ProfileArea.Xz -> {
            var rows: IntArray? = null
            for (rect in rects) {
                val x0 = (rect.minX - left).coerceIn(0L, 16L).toInt()
                val x1 = (rect.maxX - left).coerceIn(0L, 16L).toInt()
                val z0 = (rect.minZ - top).coerceIn(0L, 16L).toInt()
                val z1 = (rect.maxZ - top).coerceIn(0L, 16L).toInt()
                if (x0 >= x1 || z0 >= z1) continue
                if (x0 == 0 && x1 == 16 && z0 == 0 && z1 == 16) return ChunkMembership.INSIDE
                if (rects.size == 1) return ChunkMembership.OVERLAP
                if (rows == null) rows = IntArray(16)
                val mask = (1 shl x1) - (1 shl x0)
                for (row in z0 until z1) rows[row] = rows[row] or mask
            }
            if (rows == null) ChunkMembership.OUTSIDE else if (rows.all { it == 0xffff }) ChunkMembership.INSIDE else ChunkMembership.OVERLAP
        }
    }
}
