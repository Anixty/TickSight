package net.anixty.ticksight.server

import net.minecraft.server.level.ServerLevel
import kotlin.reflect.KClass

val SERVER_LEVEL_CLASS = ServerLevel::class.java.name

class TraceMap(
    var className: String = "null",
    var methodName: String = "null",
    val children: MutableMap<MapKey, TraceMap> = mutableMapOf(),
    var count: Int = 0
) {
    constructor(target: KClass<*>) : this(target.java.name)

    data class MapKey(val className: String, val classMethod: String)

    internal fun addBudgeted(stack: List<StackTraceElement>, baseBytes: Long, reserve: (Long) -> Boolean): Boolean {
        if (stack.isEmpty()) return false
        var parent = this
        var bytes = baseBytes
        for (i in stack.lastIndex - 1 downTo 0) {
            val el = stack[i]
            val child = parent.children[MapKey(el.className, el.methodName)]
            if (child == null) {
                bytes += (i + 1L) * 384L
                break
            }
            parent = child
        }
        if (!reserve(bytes)) return false
        add(stack.asReversed().iterator())
        return true
    }

    internal fun merge(other: TraceMap) {
        if (count == 0) {
            className = other.className
            methodName = other.methodName
        }
        count += other.count
        for ((key, child) in other.children) {
            children.getOrPut(key) { TraceMap(child.className, child.methodName) }.merge(child)
        }
    }

    fun add(stackTrace: List<StackTraceElement>) {
        val traces = stackTrace.asReversed().iterator()
        while (traces.hasNext()) {
            val name = traces.next().className
            if (SERVER_LEVEL_CLASS == name) {
                add(traces)
                return
            }
        }
    }

    inline fun add(traces: Iterator<StackTraceElement>) {
        if (!traces.hasNext()) return
        count += 1
        val tr = traces.next()
        className = tr.className
        methodName = tr.methodName
        var target = this
        while (traces.hasNext()) {
            val el = traces.next()
            val key = MapKey(el.className, el.methodName)
            val traceMap = target.children.getOrPut(key) { TraceMap(el.className, el.methodName) }
            traceMap.count += 1
            target = traceMap
        }
    }
}
