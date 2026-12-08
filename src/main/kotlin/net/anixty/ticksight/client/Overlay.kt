package net.anixty.ticksight.client

import net.anixty.ticksight.util.locationId
import net.anixty.ticksight.util.packedChunk

import net.minecraft.client.Minecraft
import net.minecraft.client.gui.Font
import net.minecraft.client.multiplayer.ClientLevel
import net.minecraft.core.BlockPos
import net.minecraft.network.chat.Component
import net.minecraft.world.level.ChunkPos
import net.minecraft.world.phys.Vec3
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap
import kotlin.math.floor
import kotlin.math.pow
import kotlin.math.roundToInt

//? if <26.1 {
import com.mojang.blaze3d.platform.GlStateManager
import com.mojang.blaze3d.systems.RenderSystem
import com.mojang.blaze3d.vertex.*
import net.minecraft.client.Camera
import net.minecraft.client.gui.Font.DisplayMode
import net.minecraft.client.renderer.GameRenderer
import net.minecraft.client.renderer.MultiBufferSource
import net.minecraft.client.renderer.RenderStateShard
import net.minecraft.client.renderer.RenderType
import org.joml.Matrix4f
//?}

//? if >=1.21.4 && <26.1 {
/*import net.minecraft.client.renderer.CoreShaders
import com.mojang.blaze3d.buffers.BufferUsage*/
//?}

//? if >=26.1 {
/*import net.minecraft.gizmos.Gizmos
import net.minecraft.gizmos.GizmoStyle
import net.minecraft.gizmos.TextGizmo*/
//?}
object Overlay {
    data class Color(val r: Int, val g: Int, val b: Int, val a: Int) {
        companion object {
            fun fromNanos(rateNanos: Double): Color {
                val micros = rateNanos / 1000.0
                return Color(micros)
            }
        }

        constructor(
            rateMicros: Double
        ) : this(
            (rateMicros / 100.0 * 255).roundToInt().coerceIn(0, 255),
            ((100.0 - rateMicros) / 100.0 * 255).roundToInt().coerceIn(0, 255),
            0,
            (rateMicros / 100.0 * 255).roundToInt().coerceIn(20, 100)
        )

        val hex: Int =
            with(this) {
                val red = if (r > g) 0xFFu else (255 * r / g).toUInt()
                val green = if (g > r) 0xFFu else (255 * g / r).toUInt()
                (red shl 16) or (green shl 8) or (0xFFu shl 24)
            }
                .toInt()
    }

    sealed class Entry(val color: Color) {
        data class EntityEntry(val entityId: Int, val rate: Double) : Entry(Color.fromNanos(rate)) {
            val entity
                get() = Minecraft.getInstance().level?.getEntity(entityId)
        }

        data class BlockEntry(val pos: BlockPos, val rate: Double, val text: String) : Entry(Color.fromNanos(rate))
    }

    var enabled = true
    var entities: List<Entry.EntityEntry> = ArrayList()
    private val blockMap = Long2ObjectOpenHashMap<MutableList<Entry.BlockEntry>>()
    lateinit var loc: Vec3

//? if <26.1 {
    var vertexBuf: VertexBuffer? = null
//?}

    var vertexBufPosition: Vec3 = Vec3.ZERO
    var dataAvailable = false

    val DIST_FAC = 1.0 / (2 * 16.0.pow(2)).pow(.5)

    val font: Font by lazy { Minecraft.getInstance().font }

//? if <26.1 {
    class OverlayRenderType(name: String, fmt: VertexFormat, mode: VertexFormat.Mode) :
        RenderType(
            name,
            fmt,
            VertexFormat.Mode.QUADS,
            256,
            false,
            true,
            {},
            {}
        ) {
        companion object {
            fun build(): RenderType {
                val boolType = java.lang.Boolean.TYPE

                // So here's the thing: for some reason, Minecraft decided to not allow
                // any kind of external access to  create a custom RenderType outside
                // the class. However, we need to make our own to have the block outlines
                // visible through walls. We can't mixin an invoker either as the
                // CompositeRenderType is private within RenderType.
                // We can get around that using reflection, hence this monstrosity.
                val parameterTypes =
                    arrayOf(
                        String::class.java,
                        VertexFormat::class.java,
                        VertexFormat.Mode::class.java,
                        Integer.TYPE,
                        boolType,
                        boolType,
                        RenderType.CompositeState::class.java
                    )
                val fn =
                    RenderType::class
                        .java
                        .declaredMethods
                        .filter { method -> method.parameterTypes.contentEquals(parameterTypes) }
                        .first()
                fn.isAccessible = true

                return fn.invoke(
                    null,
                    "heat",
                    DefaultVertexFormat.POSITION_COLOR,
                    VertexFormat.Mode.QUADS,
                    256,
                    false,
                    false,
                    buildCompositeState()
                ) as RenderType
            }

            private fun buildCompositeState(): CompositeState {
                return RenderType.CompositeState.builder()
                    .setShaderState(
//? if >=1.21.4 {
/*ShaderStateShard(CoreShaders.POSITION_COLOR)*/
//?} else {
ShaderStateShard { GameRenderer.getPositionColorShader() }
//?}
)
                    //                    .setTextureState(EmptyTextureStateShard({}, {}))
                    .setDepthTestState(DepthTestStateShard("always", 519))
                    .setTransparencyState(
                        RenderStateShard.TransparencyStateShard(
                            "src_to_one",
                            {
                                RenderSystem.enableBlend()
                                RenderSystem.blendFunc(
                                    GlStateManager.SourceFactor.SRC_ALPHA,
                                    GlStateManager.DestFactor.ONE
                                )
                            }
                        ) {
                            RenderSystem.disableBlend()
                            RenderSystem.defaultBlendFunc()
                        }
                    )
                    .createCompositeState(true)
            }
        }
    }

    @Suppress("INACCESSIBLE_TYPE")
    private val renderType: RenderType by lazy { OverlayRenderType.build() }

//? if >=1.21.4 {
/*    private val compiledShader by lazy { Minecraft.getInstance().getShaderManager().getProgram(CoreShaders.POSITION_COLOR) }*/
//?}

//?}
    fun load(lvl: ClientLevel? = null) {
        if (!enabled) return
        val data = TickSightClient.results ?: return
        val level = lvl ?: Minecraft.getInstance().level ?: return
        val levelLocation = level.dimension().locationId()
        val ticks = data.ticks
        val norm = ClientSettings.normalized
        fun rate(entry: net.anixty.ticksight.server.ProfilingData.Entry) =
            if (data.peakMode) entry.peak.toDouble()
            else entry.rate * (if (norm && ticks > 0) entry.ticks.toDouble() / ticks else 1.0)
        val minRate = ClientSettings.minRate
        entities = data.entities[levelLocation].orEmpty().mapNotNull {
            val value = rate(it)
            if (value >= minRate) Entry.EntityEntry(it.entityId!!, value) else null
        }.sortedByDescending { it.rate }
        blockMap.clear()
        for (block in data.blocks[levelLocation].orEmpty()) {
            val value = rate(block)
            if (value >= minRate) {
                val pos = block.position
                val key = packedChunk(pos.x shr 4, pos.z shr 4)
                val timing = "${(value / 1000).roundToInt()} μs/t"
                val label = when {
                    block.locationAttribution == "caller" -> Component.translatable("text.ticksight.overlay_call_source", timing).string
                    block.locationAttribution == "host" -> Component.translatable(when (block.locationKind) {
                        "face_slot_host" -> "text.ticksight.overlay_face_host"
                        "registry_port_host" -> "text.ticksight.overlay_port"
                        "block_member_host" -> "text.ticksight.overlay_device"
                        "dispatched_entity" -> "text.ticksight.overlay_dispatched_entity"
                        "positioned_node" -> "text.ticksight.overlay_positioned_node"
                        "prepared_transfer_source" -> "text.ticksight.overlay_transfer_source"
                        "sided_state_source" -> "text.ticksight.overlay_state_source"
                        else -> "text.ticksight.overlay_context"
                    }, timing).string
                    block.locationKind == "mapped_position_with_host" -> Component.translatable("text.ticksight.overlay_includes_host", timing).string
                    block.locationKind == "mapped_position_with_call_source" -> Component.translatable("text.ticksight.overlay_target_and_caller", timing).string
                    else -> timing
                }
                blockMap.getOrPut(key) { ArrayList() }.add(Entry.BlockEntry(pos, value, label))
            }
        }

        dataAvailable = true
    }

    inline fun loadSync(lvl: ClientLevel? = null) = synchronized(this) { this.load(lvl) }

    @Synchronized
    fun clear() {
        entities = emptyList()
        blockMap.clear()
//? if <26.1 {
        vertexBuf?.close()
        vertexBuf = null
//?}
        dataAvailable = false
    }

    private inline fun nearbyBlocks(x: Double, z: Double, radius: Double, visit: (Entry.BlockEntry) -> Unit) {
        val minX = floor((x - radius) / 16).toInt()
        val maxX = floor((x + radius) / 16).toInt()
        val minZ = floor((z - radius) / 16).toInt()
        val maxZ = floor((z + radius) / 16).toInt()
        if ((maxX.toLong() - minX + 1) * (maxZ.toLong() - minZ + 1) <= blockMap.size) {
            for (cx in minX..maxX) for (cz in minZ..maxZ) {
                blockMap[packedChunk(cx, cz)]?.forEach(visit)
            }
        } else {
            for (bucket in blockMap.long2ObjectEntrySet().fastIterator()) {
                if (ChunkPos.getX(bucket.longKey) in minX..maxX && ChunkPos.getZ(bucket.longKey) in minZ..maxZ)
                    bucket.value.forEach(visit)
            }
        }
    }

//? if <26.1 {
    fun render(poseStack: PoseStack, partialTicks: Float, projection: Matrix4f) {
        if (!enabled || TickSightClient.results == null) return

        val camera = Minecraft.getInstance().gameRenderer.mainCamera
        val bufSrc = Minecraft.getInstance().renderBuffers().bufferSource()

        RenderSystem.disableDepthTest()
        RenderSystem.enableBlend()
        RenderSystem.blendFunc(
            GlStateManager.SourceFactor.SRC_ALPHA,
            GlStateManager.DestFactor.ONE_MINUS_SRC_ALPHA
        )

        poseStack.pushPose()

        synchronized(this) {
            if (dataAvailable || vertexBufPosition.distanceToSqr(camera.position) > 1_000_000) {
                createVBO(camera)
                dataAvailable = false
            }
            val radius = ClientSettings.maxBlockDist.coerceAtLeast(0).toDouble()
            val distanceSquared = radius * radius
            nearbyBlocks(camera.blockPosition.x.toDouble(), camera.blockPosition.z.toDouble(), radius) { entry ->
                if (camera.blockPosition.distSqr(entry.pos) < distanceSquared) drawBlock(entry, poseStack, camera, bufSrc)
            }

            val maxEntityIndex = ClientSettings.maxEntityCount - 1
            for ((i, entry) in entities.withIndex()) {
                if (i > maxEntityIndex) break
                drawEntity(entry, poseStack, partialTicks, camera, bufSrc)
            }

//? if >=1.21 {
            poseStack.mulPose(org.joml.Quaternionf(camera.rotation()).conjugate())
//?}

            vertexBufPosition.subtract(camera.position).apply {
                poseStack.translate(x, y, z)
            }

            vertexBuf?.let {
                it.bind()
                it.drawWithShader(
                    poseStack.last().pose(),
                    projection,

//? if >=1.21.4 {
/*compiledShader*/
//?} else {
GameRenderer.getPositionColorShader()!!
//?}

                )
                VertexBuffer.unbind()
            }
        }

        poseStack.popPose()
        bufSrc.endBatch()

        // Cleanup
        RenderSystem.enableDepthTest()
    }

    private fun createVBO(camera: Camera) {
        vertexBuf?.close()
        vertexBuf = null
        vertexBufPosition = camera.position
        val visible = ArrayList<Entry.BlockEntry>()
        nearbyBlocks(camera.blockPosition.x.toDouble(), camera.blockPosition.z.toDouble(), 1200.0) {
            if (it.pos.distSqr(camera.blockPosition) < 1_440_000) visible.add(it)
        }
        if (visible.isEmpty()) return
        val initialBytes = 24 * renderType.format().vertexSize * visible.size.coerceAtMost(1024)
//? if <1.21 {
/*        val buffer = BufferBuilder(initialBytes).also { it.begin(renderType.mode(), renderType.format()) }
        uploadOutlines(buffer, visible, camera)*/
//?} else {
        ByteBufferBuilder(initialBytes).use { storage ->
            uploadOutlines(BufferBuilder(storage, renderType.mode(), renderType.format()), visible, camera)
        }
//?}
    }

    private fun uploadOutlines(buf: BufferBuilder, visible: List<Entry.BlockEntry>, camera: Camera) {
        val stack = PoseStack()

        for (entry in visible) {
            drawBlockOutline(entry, stack, camera, buf)
        }

        val rendered =
//? if <1.21 {
/*buf.end()*/
//?} else {
buf.build() ?: return
//?}

        val vbuf = VertexBuffer(
//? if >=1.21.4 {
/*BufferUsage.DYNAMIC_WRITE*/
//?} else {
VertexBuffer.Usage.DYNAMIC
//?}
)
        vbuf.bind()
        vbuf.upload(rendered)
        VertexBuffer.unbind()
        vertexBuf = vbuf
    }

    inline fun drawEntity(
        entry: Entry.EntityEntry,
        poseStack: PoseStack,
        partialTicks: Float,
        camera: Camera,
        bufSrc: MultiBufferSource
    ) {
        val rate = entry.rate
        val entity = entry.entity ?: return
        if (entity.isRemoved) return

        val pos = entity.getPosition(partialTicks)
        val radius = ClientSettings.maxEntityDist.toDouble()
        if (radius < 0 || camera.position.distanceToSqr(pos) > radius * radius) return
        var text = "${(rate / 1000).roundToInt()} μs/t"
        poseStack.pushPose()
        if (!entity.isAlive) {
            text += " [X]"
        }

        pos.subtract(camera.position).apply {
            poseStack.translate(x, y + entity.bbHeight + 0.33, z)
            poseStack.mulPose(camera.rotation())
            poseStack.scale(
//? if <1.21 {
/*-0.025F*/
//?} else {
0.025F
//?}
, -0.025F, 0.025F)
            font.drawInBatch(
                text,
                -font.width(text).toFloat() / 2,
                0F,
                entry.color.hex,
                false,
                poseStack.last().pose(),
                bufSrc,
                DisplayMode.SEE_THROUGH,
                0,
                0xF000F0
            )
        }

        poseStack.popPose()
    }

    private fun drawBlockOutline(
        entry: Entry.BlockEntry,
        poseStack: PoseStack,
        camera: Camera,
        buf: VertexConsumer
    ) {
        poseStack.pushPose()

        Vec3.atLowerCornerOf(entry.pos).subtract(camera.position).apply { poseStack.translate(x, y, z) }
        val mat = poseStack.last().pose()
        entry.color.apply {
            fun vertex(x: Float, y: Float, z: Float) {
//? if <1.21 {
/*buf.vertex(mat, x, y, z).color(r, g, b, a).endVertex()*/
//?} else {
buf.addVertex(mat, x, y, z).setColor(r, g, b, a)
//?}
            }
            vertex(0F, 1F, 0F)
            vertex(0F, 1F, 1F)
            vertex(1F, 1F, 1F)
            vertex(1F, 1F, 0F)

            vertex(0F, 1F, 0F)
            vertex(1F, 1F, 0F)
            vertex(1F, 0F, 0F)
            vertex(0F, 0F, 0F)

            vertex(1F, 1F, 1F)
            vertex(0F, 1F, 1F)
            vertex(0F, 0F, 1F)
            vertex(1F, 0F, 1F)

            vertex(0F, 1F, 1F)
            vertex(0F, 1F, 0F)
            vertex(0F, 0F, 0F)
            vertex(0F, 0F, 1F)

            vertex(1F, 0F, 1F)
            vertex(1F, 0F, 0F)
            vertex(1F, 1F, 0F)
            vertex(1F, 1F, 1F)

            vertex(1F, 0F, 0F)
            vertex(1F, 0F, 1F)
            vertex(0F, 0F, 1F)
            vertex(0F, 0F, 0F)
        }

        poseStack.popPose()
    }

    private inline fun drawBlock(
        entry: Entry.BlockEntry,
        poseStack: PoseStack,
        camera: Camera,
        bufSrc: MultiBufferSource
    ) {
        poseStack.pushPose()

        val pos = entry.pos
        val text = entry.text

        val col: Int = -0x1
        Vec3.atCenterOf(pos).subtract(camera.position).apply {
            poseStack.translate(x, y, z)
            poseStack.mulPose(camera.rotation())
            poseStack.scale(
//? if <1.21 {
/*-0.025F*/
//?} else {
0.025F
//?}
, -0.025F, 0.025F)
            font.drawInBatch(
                text,
                -font.width(text).toFloat() / 2,
                0F,
                col,
                false,
                poseStack.last().pose(),
                bufSrc,
                DisplayMode.SEE_THROUGH,
                0,
                0xF000F0
            )
        }

        poseStack.popPose()
    }

//?}

//? if >=26.1 {
/*
    /** Called while vanilla's per-frame GizmoCollector is active. */
    fun renderModern() {
        if (!enabled || TickSightClient.results == null) return
        val client = Minecraft.getInstance()
        val level = client.level ?: return
        val cameraPosition = client.gameRenderer.mainCamera.position()
        val blockDistance = ClientSettings.maxBlockDist.toDouble().pow(2)
        val entityDistance = ClientSettings.maxEntityDist.toDouble().pow(2)
        synchronized(this) {
            nearbyBlocks(cameraPosition.x, cameraPosition.z, ClientSettings.maxBlockDist.coerceAtLeast(0).toDouble()) { entry ->
                val position = Vec3.atCenterOf(entry.pos)
                if (cameraPosition.distanceToSqr(position) > blockDistance) return@nearbyBlocks
                val color = entry.color
                val fill = (color.a shl 24) or (color.r shl 16) or (color.g shl 8) or color.b
                Gizmos.cuboid(entry.pos, GizmoStyle.strokeAndFill(color.hex, 1.0F, fill)).setAlwaysOnTop()
                Gizmos.billboardText(
                    entry.text, position,
                    TextGizmo.Style.forColorAndCentered(-1)
                ).setAlwaysOnTop()
            }
            for (index in 0 until minOf(entities.size, ClientSettings.maxEntityCount)) {
                val entry = entities[index]
                val entity = level.getEntity(entry.entityId) ?: continue
                if (entity.isRemoved || cameraPosition.distanceToSqr(entity.position()) > entityDistance) continue
                Gizmos.billboardText(
                    "${(entry.rate / 1000).roundToInt()} μs/t",
                    entity.position().add(0.0, entity.bbHeight + 0.33, 0.0),
                    TextGizmo.Style.forColorAndCentered(entry.color.hex)
                ).setAlwaysOnTop()
            }
        }
    }
*/
//?}
}
