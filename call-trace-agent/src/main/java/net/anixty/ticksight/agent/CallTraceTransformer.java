package net.anixty.ticksight.agent;

import java.lang.instrument.ClassFileTransformer;
import java.security.ProtectionDomain;
import java.util.Arrays;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentSkipListSet;
import java.util.concurrent.atomic.AtomicInteger;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassVisitor;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.Handle;
import org.objectweb.asm.Label;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;
import org.objectweb.asm.commons.AdviceAdapter;
import org.objectweb.asm.commons.AnalyzerAdapter;
import org.objectweb.asm.tree.AnnotationNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.FieldInsnNode;
import org.objectweb.asm.tree.InvokeDynamicInsnNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;

import static net.anixty.ticksight.agent.LocationRecorder.*;

final class CallTraceTransformer implements ClassFileTransformer {
    private static final Handle GATE = new Handle(Opcodes.H_INVOKESTATIC, "net/anixty/ticksight/agent/CaptureGate",
            "bootstrap", "(Ljava/lang/invoke/MethodHandles$Lookup;Ljava/lang/String;Ljava/lang/invoke/MethodType;)Ljava/lang/invoke/CallSite;", false);
    private static final Handle DISPATCH = new Handle(Opcodes.H_INVOKESTATIC, "net/anixty/ticksight/agent/DispatchGate",
            "bootstrap", "(Ljava/lang/invoke/MethodHandles$Lookup;Ljava/lang/String;Ljava/lang/invoke/MethodType;J)Ljava/lang/invoke/CallSite;", false);
    private static final Handle RELAY = new Handle(Opcodes.H_INVOKESTATIC, "net/anixty/ticksight/agent/DispatchGate",
            "bootstrapRelay", "(Ljava/lang/invoke/MethodHandles$Lookup;Ljava/lang/String;Ljava/lang/invoke/MethodType;JLjava/lang/Class;Ljava/lang/String;)Ljava/lang/invoke/CallSite;", false);
    private static final String SERVER = "net/minecraft/server/MinecraftServer";
    private static final String SERVER_LEVEL = "net/minecraft/server/level/ServerLevel";
    private static final String LEVEL = "net/minecraft/world/level/Level";
    private static final String EVENT_LOOP = "net/minecraft/util/thread/BlockableEventLoop";
    private static final String CHUNK_EXECUTOR = "net/minecraft/server/level/ServerChunkCache$MainThreadExecutor";
    private static final String TICK_TASK = "net/minecraft/server/TickTask";
    private static final String LEVEL_CHUNK = "net/minecraft/world/level/chunk/LevelChunk";
    private static final String CHUNK_CACHE = "net/minecraft/server/level/ServerChunkCache";
    private static final String GAME_MODE = "net/minecraft/server/level/ServerPlayerGameMode";
    private static final String ENTITY_BASE = "net/minecraft/world/entity/Entity";
    private static final String LIVING = "net/minecraft/world/entity/LivingEntity";
    private static final String TICKING_BLOCK = "net/minecraft/world/level/chunk/LevelChunk$BoundTickingBlockEntity";
    private static final String BLOCK_STATE = "net/minecraft/world/level/block/state/BlockBehaviour$BlockStateBase";
    private static final String FLUID = "net/minecraft/world/level/material/FluidState";
    private static final String POS = "Lnet/minecraft/core/BlockPos;";
    private static final String BOOLEAN_SUPPLIER = "(Ljava/util/function/BooleanSupplier;)V";
    private static final Set<String> STORAGE = Set.of(
            "getSlots", "getStackInSlot", "insertItem", "extractItem", "getSlotLimit", "isItemValid", "setStackInSlot",
            "getTanks", "getFluidInTank", "getTankCapacity", "isFluidValid", "fill", "drain", "getFluid", "getFluidAmount",
            "receiveEnergy", "extractEnergy", "getEnergyStored", "getMaxEnergyStored", "insert", "extract", "iterator",
            "getResource", "getAmount", "getCapacity", "setItem", "removeItem", "removeItemNoUpdate", "getItem",
            "getContainerSize", "getMaxStackSize", "getSlotsForFace", "canPlaceItemThroughFace", "canTakeItemThroughFace");
    private static final Set<String> POSITION_METADATA = Set.of("getLevel", "level", "getBlockPos", "blockPosition",
            "getBlockState", "getType", "getUUID", "getId", "isRemoved", "isAlive", "getLootTable", "hasLevel");
    private static final String[] INFRASTRUCTURE = {
            "net/anixty/ticksight/", "cpw/mods/", "net/neoforged/fml/", "net/minecraftforge/fml/",
            "net/fabricmc/loader/", "net/fabricmc/tinyremapper/", "org/objectweb/asm/", "org/spongepowered/asm/",
            "java/", "jdk/", "sun/"
    };

    private final AgentSession session;
    final AgentLinkage linkage = new AgentLinkage();
    private final ClassValue<java.util.concurrent.atomic.AtomicBoolean> inaccessible = new ClassValue<>() {
        @Override protected java.util.concurrent.atomic.AtomicBoolean computeValue(Class<?> type) {
            return new java.util.concurrent.atomic.AtomicBoolean();
        }
    };
    private final AtomicInteger skipped = new AtomicInteger();
    private final AtomicInteger schemaRejections = new AtomicInteger();
    private final AtomicInteger schemaHintHits = new AtomicInteger();
    private final AtomicInteger schemaHintsLearned = new AtomicInteger();
    private RetryHints schemaFailures;
    private final Set<String> hooks = new ConcurrentSkipListSet<>();
    private ClassLoader gameLoader;
    private ModuleLayer gameLayer;
    private boolean limited;
    private boolean dedicatedServer;
    private LocationsCache.Index index = LocationsCache.Index.read(null);
    private LocationsCache.Checkpoint checkpoint;
    private LocationsCache.Index persisted = LocationsCache.Index.read(null);

    CallTraceTransformer(AgentSession session) { this.session = session; }

    void limitTo(Class<?> anchor) {
        if (anchor == null || !session.instrumentLocations) return;
        gameLoader = anchor.getClassLoader();
        gameLayer = anchor.getModule().getLayer();
        limited = true;
    }

    void readIndexes(java.nio.file.Path directory) {
        if (directory == null) return;
        if (dedicatedServer) schemaFailures = RetryHints.schemaFailures(directory);
        index = LocationsCache.Index.read(directory.resolve("ticksight-locations.index"));
        var destination = directory.resolve("ticksight-locations.cache");
        checkpoint = new LocationsCache.Checkpoint(destination);
        persisted = LocationsCache.Index.read(destination);
    }

    void flushCache() {
        if (checkpoint != null) checkpoint.flush();
        if (schemaFailures != null) schemaFailures.save();
    }

    void dedicatedServer() { dedicatedServer = true; }

    boolean hasHook(int kind) { return hooks.stream().anyMatch(hook -> hook.startsWith(kind + " ")); }
    boolean essential(Class<?> type) { return session.instrumentLocations && type.getName().replace('.', '/').equals(SERVER); }
    List<String> hooks() { return List.copyOf(hooks); }
    int skippedClasses() { return skipped.get(); }
    int schemaHintHits() { return schemaHintHits.get(); }
    int schemaHintsLearned() { return schemaHintsLearned.get(); }

    void skippedClass(String name, Throwable error) {
        int count = skipped.incrementAndGet();
        if (count <= 20)
            System.err.println("[TickSight] Could not instrument " + name + ": " + error);
    }

    boolean inaccessible(Class<?> type) { return inaccessible.get(type).get(); }

    void skipLinkage(Class<?> type) {
        if (inaccessible.get(type).compareAndSet(false, true))
            skippedClass(type.getName(), new IllegalStateException("agent hooks are inaccessible from the defining module/loader"));
    }

    boolean eligible(Class<?> type) {
        return !type.isArray() && !type.isHidden() && receiverInScope(type);
    }

    boolean receiverInScope(Class<?> type) {
        return eligible(type.getModule(), type.getClassLoader(), type.getName().replace('.', '/'));
    }

    private boolean eligible(Module module, ClassLoader loader, String name) {
        if (loader == null || loader == ClassLoader.getPlatformClassLoader() || name == null) return false;
        if (!session.instrumentCalls && !locationLoader(module, loader) && !isEventDispatcher(name)) return false;
        boolean onlyLocations = session.instrumentLocations && !session.instrumentCalls;
        return eligibleName(name, onlyLocations);
    }

    private static boolean eligibleName(String name, boolean onlyLocations) {
        for (String prefix : INFRASTRUCTURE) {
            if (name.startsWith(prefix)) return false;
        }
        if (onlyLocations && name.startsWith("net/minecraft/")) {
            name = LocationSymbols.type(name);
            return name.equals(SERVER) || name.equals(SERVER_LEVEL) || name.equals(LEVEL) || name.equals(EVENT_LOOP)
                    || name.equals(CHUNK_EXECUTOR) || name.equals(TICK_TASK) || name.equals(TICKING_BLOCK) || name.equals(BLOCK_STATE)
                    || name.equals(LEVEL_CHUNK) || name.equals(CHUNK_CACHE) || name.equals(GAME_MODE)
                    || name.equals(ENTITY_BASE) || name.equals(LIVING)
                    || name.equals(FLUID) || LocationSymbols.blockEntityPackage(name);
        }
        return true;
    }

    int priority(Class<?> type, boolean typedReceiver) {
        String owner = type.getName().replace('.', '/');
        if (essential(type)) return 0;
        // Install lookup boundaries early enough to see which receiver classes are in use.
        if (owner.equals("net/neoforged/neoforge/capabilities/BlockCapability")
                || owner.equals("net/neoforged/neoforge/capabilities/BlockCapabilityCache")
                || owner.equals("net/fabricmc/fabric/impl/lookup/block/BlockApiLookupImpl")) return 0;
        if (owner.startsWith("net/minecraft/") || isEventDispatcher(owner)) return 1;
        return typedReceiver ? 2 : 3;
    }

    private boolean locationLoader(Module module, ClassLoader loader) {
        return !limited || loader == gameLoader || gameLayer != null && module != null && module.getLayer() == gameLayer;
    }

    private static boolean isEventDispatcher(String owner) {
        return owner.equals("net/neoforged/bus/EventBus") || owner.equals("net/minecraftforge/eventbus/EventBus")
                || owner.startsWith("net/neoforged/bus/ConsumerEventHandler")
                || owner.startsWith("net/minecraftforge/eventbus/ConsumerEventHandler");
    }

    private record DispatchRule(boolean task, boolean bus, boolean consumer, boolean relay) {
        boolean matches(MethodInsnNode call) {
            return task && call.owner.equals("java/lang/Runnable") && call.name.equals("run") && call.desc.equals("()V")
                    || bus && (call.owner.equals("net/neoforged/bus/api/EventListener")
                        || call.owner.equals("net/minecraftforge/eventbus/api/IEventListener"))
                        && call.name.equals("invoke") && Type.getReturnType(call.desc).equals(Type.VOID_TYPE)
                        && Type.getArgumentTypes(call.desc).length == 1
                    || consumer && call.owner.equals("java/util/function/Consumer") && call.name.equals("accept")
                        && call.desc.equals("(Ljava/lang/Object;)V");
        }
    }

    private static DispatchRule dispatchRule(String owner, MethodNode method, LocationHook hook) {
        String canonicalOwner = LocationSymbols.type(owner);
        boolean task = canonicalOwner.equals(TICK_TASK) && method.name.equals("run")
                || canonicalOwner.equals(EVENT_LOOP) && LocationSymbols.method(method.name).equals("doRunTask");
        boolean bus = (owner.equals("net/neoforged/bus/EventBus") || owner.equals("net/minecraftforge/eventbus/EventBus"))
                && method.name.equals("post");
        boolean consumer = owner.startsWith("net/neoforged/bus/ConsumerEventHandler")
                || owner.startsWith("net/minecraftforge/eventbus/ConsumerEventHandler");
        boolean relay = hook != null && hook.kind == HANDLER_BODY;
        return task || bus || consumer || relay ? new DispatchRule(task, bus, consumer, relay) : null;
    }

    private static void wrapDispatch(MethodNode method, DispatchRule rule, long generation) {
        for (var instruction = method.instructions.getFirst(); instruction != null; ) {
            var next = instruction.getNext();
            if (instruction instanceof MethodInsnNode call) {
                var provider = rule.relay ? ListenerRelay.provider(call) : null;
                if (provider != null || rule.matches(call)) {
                    String descriptor = "(L" + call.owner + ";" + call.desc.substring(1);
                    var site = provider == null ? new InvokeDynamicInsnNode(call.name, descriptor, DISPATCH, generation)
                            : new InvokeDynamicInsnNode(call.name, descriptor, RELAY, generation,
                                    Type.getObjectType(provider.owner), provider.name);
                    method.instructions.set(instruction, site);
                }
            }
            instruction = next;
        }
    }

    private static boolean clientOnly(List<AnnotationNode> annotations) {
        if (annotations == null) return false;
        for (var annotation : annotations) {
            String enumType = switch (annotation.desc) {
                case "Lnet/fabricmc/api/Environment;" -> "Lnet/fabricmc/api/EnvType;";
                case "Lnet/minecraftforge/api/distmarker/OnlyIn;" -> "Lnet/minecraftforge/api/distmarker/Dist;";
                case "Lnet/neoforged/api/distmarker/OnlyIn;" -> "Lnet/neoforged/api/distmarker/Dist;";
                default -> null;
            };
            if (enumType == null || annotation.values == null) continue;
            boolean client = false;
            boolean interfaceOnly = false;
            for (int index = 0; index < annotation.values.size(); index += 2) {
                Object value = annotation.values.get(index + 1);
                switch (annotation.values.get(index).toString()) {
                    case "value" -> client = value instanceof String[] side && side.length == 2
                            && enumType.equals(side[0]) && side[1].equals("CLIENT");
                    case "_interface" -> interfaceOnly = value instanceof Type type
                            && !type.getDescriptor().equals("Ljava/lang/Object;");
                }
            }
            if (client && !interfaceOnly) return true;
        }
        return false;
    }

    enum Match { USEFUL, RECEIVER_ONLY, EMPTY, UNKNOWN }

    private record MethodPlan(LocationHook hook, DispatchRule dispatch) {
        static final MethodPlan EMPTY = new MethodPlan(null, null);

        boolean useful() { return hook != null || dispatch != null; }
    }

    private static MethodPlan matchMethod(String name, MethodNode method, boolean locationLoader, boolean legacy, boolean receiver) {
        if (method.instructions.size() == 0) return MethodPlan.EMPTY;
        LocationHook hook = locationLoader ? locationHook(name, method.access, method.name, method.desc, method) : null;
        if (hook != null && hook.kind == RECEIVER && !receiver) hook = null;
        if (!legacy && (locationLoader || isEventDispatcher(name))) {
            DispatchRule dispatch = dispatchRule(name, method, hook);
            if (dispatch != null) {
                for (var instruction : method.instructions) {
                    if (instruction instanceof MethodInsnNode call && (dispatch.matches(call)
                            || dispatch.relay && ListenerRelay.provider(call) != null))
                        return new MethodPlan(hook, dispatch);
                }
            }
        }
        return hook == null ? MethodPlan.EMPTY : new MethodPlan(hook, null);
    }

    private static boolean hasInstructionRules(String owner) {
        String canonical = LocationSymbols.type(owner);
        return canonical.equals(CHUNK_CACHE) || canonical.equals(TICK_TASK) || canonical.equals(EVENT_LOOP)
                || isEventDispatcher(owner);
    }

    private static boolean concrete(int access) {
        return (access & (Opcodes.ACC_ABSTRACT | Opcodes.ACC_NATIVE)) == 0;
    }

    private static LocationHook declaration(String owner, int access, String name, String descriptor) {
        return concrete(access) ? locationHook(owner, access, name, descriptor, null) : null;
    }

    private static final class PublishedSchema {
        volatile Match match;
    }
    private static final ClassValue<PublishedSchema> PUBLISHED_LOCATIONS = new ClassValue<>() {
        @Override protected PublishedSchema computeValue(Class<?> type) { return new PublishedSchema(); }
    };

    private Match inspectSchema(Class<?> type) {
        String owner = type.getName().replace('.', '/');
        if (hasInstructionRules(owner)) return Match.UNKNOWN;
        if (schemaFailures != null && schemaFailures.contains(type)) {
            schemaHintHits.incrementAndGet();
            return Match.UNKNOWN;
        }
        try {
            boolean receiver = false;
            for (var method : type.getDeclaredMethods()) {
                int access = method.getModifiers();
                if (!concrete(access) || (access & Opcodes.ACC_BRIDGE) != 0) continue;
                LocationHook hook = locationHook(owner, access, method.getName(), Type.getMethodDescriptor(method), null);
                if (hook == null) continue;
                if (hook.kind != RECEIVER) return Match.USEFUL;
                receiver = true;
            }
            return receiver ? Match.RECEIVER_ONLY : Match.EMPTY;
        } catch (RuntimeException | LinkageError unavailable) {
            // The JVM bytecode fallback can still instrument the server methods in this owner.
        } catch (Error error) {
            AgentSession.propagateUnlessClassLoadRejection(error);
            if (schemaRejections.incrementAndGet() <= 5)
                System.err.println("[TickSight] Published method signatures unavailable for " + type.getName()
                        + "; checking JVM bytecode: " + error);
        }
        if (schemaFailures != null && schemaFailures.rejected(type)) schemaHintsLearned.incrementAndGet();
        return Match.UNKNOWN;
    }

    Match publishedLocations(Class<?> type) {
        if (!session.instrumentLocations || session.instrumentCalls) return Match.UNKNOWN;
        if (!locationLoader(type.getModule(), type.getClassLoader()))
            return Match.UNKNOWN;
        var schema = PUBLISHED_LOCATIONS.get(type);
        Match match = schema.match;
        if (match == null) schema.match = match = inspectSchema(type);
        return match;
    }

    // First bind runs on the server thread. Never resolve a new class's method signatures here.
    boolean knownEmpty(Class<?> type) { return PUBLISHED_LOCATIONS.get(type).match == Match.EMPTY; }

    void forgetPublishedSchema(Class<?> type) { PUBLISHED_LOCATIONS.remove(type); }

    private static Match scanLocations(ClassReader reader, boolean locationLoader, boolean dedicatedServer, boolean receiver) {
        String owner = reader.getClassName();
        int flags = ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES;
        if (!hasInstructionRules(owner) && !dedicatedServer) {
            if (!locationLoader) return Match.EMPTY;
            var declarations = new ClassVisitor(Opcodes.ASM9) {
                boolean useful;

                @Override public MethodVisitor visitMethod(int access, String name, String desc, String signature,
                                                           String[] exceptions) {
                    LocationHook hook = declaration(owner, access, name, desc);
                    useful |= hook != null && (receiver || hook.kind != RECEIVER);
                    return null;
                }
            };
            reader.accept(declarations, flags | ClassReader.SKIP_CODE);
            return declarations.useful ? Match.USEFUL : Match.EMPTY;
        }
        var klass = new ClassNode();
        if (!hasInstructionRules(owner)) flags |= ClassReader.SKIP_CODE;
        reader.accept(klass, flags);
        if (dedicatedServer && (clientOnly(klass.visibleAnnotations) || clientOnly(klass.invisibleAnnotations)))
            return Match.EMPTY;
        boolean legacy = (klass.version & 0xffff) < Opcodes.V1_7;
        for (MethodNode method : klass.methods) {
            if (dedicatedServer && (clientOnly(method.visibleAnnotations) || clientOnly(method.invisibleAnnotations)))
                continue;
            LocationHook hook = declaration(owner, method.access, method.name, method.desc);
            boolean useful = (flags & ClassReader.SKIP_CODE) != 0
                    ? locationLoader && hook != null && (receiver || hook.kind != RECEIVER)
                    : matchMethod(owner, method, locationLoader, legacy, receiver).useful();
            if (useful) return Match.USEFUL;
        }
        return Match.EMPTY;
    }

    /** A match describes only these input bytes. Callers establish their provenance. */
    static Match matchLocations(byte[] bytes) {
        try {
            var reader = new ClassReader(bytes);
            if (!eligibleName(reader.getClassName(), true)) return Match.EMPTY;
            return scanLocations(reader, true, false, true);
        } catch (RuntimeException | LinkageError invalid) {
            return Match.UNKNOWN;
        }
    }

    @Override
    public byte[] transform(Module module, ClassLoader loader, String name, Class<?> redefining,
                            ProtectionDomain domain, byte[] bytes) {
        if (!session.accepting() || loader == null || loader == ClassLoader.getPlatformClassLoader()) return null;
        if (name == null) {
            // ClassLoader.defineClass accepts an omitted name. The VM may still reject these bytes.
            try { name = new ClassReader(bytes).getClassName(); }
            catch (RuntimeException invalid) { return null; }
        }
        if (!eligible(module, loader, name)) return null;
        // Verification can reject a first definition after this callback. Wait
        // for the actual Class identity before returning any changed bytecode.
        if (redefining == null) {
            session.observeDefinition(loader, name);
            return null;
        }
        if (session.deferUnhookedRedefinition(redefining)) return null;
        boolean onlyLocations = session.instrumentLocations && !session.instrumentCalls;
        if (onlyLocations && LocationsCache.matchesEmpty(redefining, name, bytes, index, persisted)) {
            session.checked(redefining, true);
            return null;
        }
        try {
            var reader = new ClassReader(bytes);
            boolean gameInput = locationLoader(module, loader);
            boolean receiver = !onlyLocations || session.receiverEnabled(redefining);
            if (onlyLocations && scanLocations(reader, gameInput, dedicatedServer, receiver) == Match.EMPTY) {
                // A side-specific negative cannot populate a portable, side-independent index.
                boolean empty = gameInput && ((receiver && !dedicatedServer) || scanLocations(reader, true, false, true) == Match.EMPTY);
                session.checked(redefining, receiver || empty);
                if (empty)
                    rememberEmpty(redefining, bytes);
                return null;
            }
            var klass = new ClassNode();
            reader.accept(klass, ClassReader.EXPAND_FRAMES);
            if (onlyLocations && dedicatedServer && (clientOnly(klass.visibleAnnotations)
                    || clientOnly(klass.invisibleAnnotations))) {
                session.checked(redefining, true);
                return null;
            }
            var rewrite = new Rewrite(name, name.replace('/', '.'), gameInput, receiver, dedicatedServer,
                    session.instrumentCalls, session.instrumentLocations, onlyLocations, (klass.version & 0xffff) < Opcodes.V1_7,
                    session.generation, session.instrumentCalls ? session.callOwner(redefining) : 0);
            var methodWorkers = planning.get();
            Summary summary = null;
            if (methodWorkers != null && methodWorkers.eligible(klass.methods.size(), bytes.length)) {
                summary = methodWorkers.process(klass.methods, rewrite, bytes.length);
                if (summary == null) {
                    // A worker may be waiting for a loader lock held by the JVM callback.
                    // Its original method trees remain private until it leaves the operation.
                    klass = new ClassNode();
                    reader.accept(klass, ClassReader.EXPAND_FRAMES);
                }
            }
            if (summary == null) summary = rewrite.apply(klass.methods, 0, 1);
            session.skippedMethods(summary.skipped);
            boolean changed = summary.changed;
            boolean matched = summary.matched;
            boolean receiverOnly = onlyLocations && summary.receiverOnly;
            boolean receiverComplete = summary.receiverComplete;
            int requiredLinks = summary.requiredLinks;
            var classHooks = summary.hooks;
            if (!changed) {
                if (onlyLocations && !matched) {
                    session.checked(redefining, receiverComplete);
                    if (gameInput) rememberEmpty(redefining, bytes);
                }
                return null;
            }
            // Preserve the existing frames and avoid loader lookups in the transform callback.
            if (!linkage.permits(module, requiredLinks)) {
                skipLinkage(redefining);
                return null;
            }
            var writer = new ClassWriter(reader, ClassWriter.COMPUTE_MAXS);
            klass.accept(writer);
            byte[] transformed = session.changed(redefining, writer.toByteArray(), receiverOnly);
            if (transformed != null) {
                session.acceptHooks(redefining, classHooks);
                if (onlyLocations) session.checked(redefining, receiverComplete);
            }
            return transformed;
        } catch (RuntimeException | LinkageError exception) {
            skippedClass(name, exception);
            return null;
        }
    }

    private void rememberEmpty(Class<?> type, byte[] bytes) {
        if (LocationsCache.rememberEmpty(type, bytes) && checkpoint != null) checkpoint.dirty();
    }

    static final class Summary {
        boolean changed, matched;
        boolean receiverOnly = true, receiverComplete = true;
        int requiredLinks, skipped, changedMethods;
        final List<String> hooks = new ArrayList<>();

        void merge(Summary other) {
            changed |= other.changed;
            matched |= other.matched;
            receiverOnly &= other.receiverOnly;
            receiverComplete &= other.receiverComplete;
            requiredLinks |= other.requiredLinks;
            skipped += other.skipped;
            changedMethods += other.changedMethods;
            hooks.addAll(other.hooks);
        }
    }

    record Rewrite(String name, String className, boolean gameInput, boolean receiver, boolean dedicatedServer,
                   boolean callsEnabled, boolean locationsEnabled, boolean onlyLocations, boolean legacy,
                   long generation, long callOwner) {
        Summary apply(List<MethodNode> methods, int lane, int lanes) {
            var summary = new Summary();
            for (int index = lane; index < methods.size(); index += lanes) {
                MethodNode original = methods.get(index);
                if (original.instructions.size() == 0) continue;
                if (onlyLocations && dedicatedServer && (clientOnly(original.visibleAnnotations)
                        || clientOnly(original.invisibleAnnotations))) {
                    summary.matched = true; // This decision is specific to dedicated server mode.
                    continue;
                }
                MethodNode result = original;
                if (callsEnabled) {
                    MethodNode calls = instrument(original, callOwner, null, legacy, className, generation);
                    if (calls != null) {
                        result = calls;
                        summary.requiredLinks |= legacy ? AgentLinkage.CALLS : AgentLinkage.GATE;
                    }
                    else summary.skipped++;
                }
                MethodPlan plan = locationsEnabled ? matchMethod(name, original, gameInput, legacy, true)
                        : MethodPlan.EMPTY;
                summary.matched |= plan.useful();
                LocationHook hook = plan.hook();
                if (!receiver && hook != null && hook.kind == RECEIVER) {
                    summary.receiverComplete = false;
                    hook = null;
                }
                boolean dispatch = plan.dispatch() != null;
                if (dispatch) {
                    wrapDispatch(result, plan.dispatch(), generation);
                    summary.requiredLinks |= AgentLinkage.DISPATCH;
                    summary.receiverOnly = false;
                }
                if (dispatch) summary.hooks.add("dispatch " + className + "." + original.name);
                if (hook != null) {
                    MethodNode locations = instrument(result, -1, hook, legacy, className, generation);
                    if (locations != null) {
                        result = locations;
                        summary.requiredLinks |= legacy ? AgentLinkage.LOCATIONS : AgentLinkage.GATE;
                        if (hook.kind != RECEIVER) summary.receiverOnly = false;
                        if (hook.kind != RECEIVER && hook.kind != HANDLER_BODY) summary.hooks.add(hook.kind + " " + className + "." + original.name);
                    } else if (hook.kind == RECEIVER) {
                        summary.receiverComplete = false;
                    }
                }
                if (result == original && !dispatch) continue;
                methods.set(index, result);
                summary.changed = true;
                summary.changedMethods++;
            }
            return summary;
        }
    }

    private final ThreadLocal<MethodWorkers> planning = new ThreadLocal<>();

    void withMethodWorkers(MethodWorkers workers, Runnable nativeBatch) {
        planning.set(workers);
        try {
            nativeBatch.run();
        } finally {
            planning.remove();
        }
    }

    private static MethodNode instrument(MethodNode original, long callOwner, LocationHook hook, boolean legacy, String className, long generation) {
        MethodNode result = new MethodNode(original.access, original.name, original.desc,
                original.signature, original.exceptions.toArray(String[]::new));
        var visitor = new InstrumentedMethod(original, result, generation, callOwner, hook, legacy, className);
        try {
            // At ARETURN the verifier can consider a parameter slot an int, TOP, or an
            // uninitialized object. Follow the original frames before our own locals are added.
            if (visitor.lookupContext) {
                visitor.frames = new AnalyzerAdapter(className.replace('.', '/'), original.access,
                        original.name, original.desc, visitor);
                original.accept(visitor.frames);
            } else {
                original.accept(visitor);
            }
        } catch (IndexOutOfBoundsException | IllegalArgumentException unsupported) {
            // AdviceAdapter's constructor simulation cannot follow every legal pre-super CFG.
            // The output MethodNode is private to this attempt, so retain the original method.
            if (!original.name.equals("<init>")) throw unsupported;
            return null;
        }
        return visitor.entries == 1 ? result : null;
    }

    void commitHooks(List<String> entries) { hooks.addAll(entries); }

    private record LocationHook(int kind, int first, int second, boolean onReturn) {
        LocationHook(int kind) { this(kind, -1, -1, false); }
        LocationHook(int kind, int first) { this(kind, first, -1, false); }
        LocationHook(int kind, int first, int second) { this(kind, first, second, false); }
    }

    private static LocationHook locationHook(String owner, int access, String methodName, String descriptor, MethodNode body) {
        owner = LocationSymbols.type(owner);
        String name = owner.startsWith("net/minecraft/") ? LocationSymbols.method(methodName) : methodName;
        String desc = LocationSymbols.descriptor(descriptor);
        if (name.charAt(0) == '<' || (access & Opcodes.ACC_BRIDGE) != 0) return null;
        if (desc.contains("Ljava/lang/reflect/Method;")) {
            var forwarder = ListenerRelay.forwarder(access, desc, body);
            if (forwarder != null) return new LocationHook(REFLECTED_LISTENER, forwarder.receiver(), forwarder.method());
        }
        if (owner.equals(CHUNK_CACHE) && (access & Opcodes.ACC_STATIC) == 0
                && desc.equals("(Lnet/minecraft/core/SectionPos;Lnet/minecraft/world/level/LightLayer;)V")
                && (body == null || changesSectionLight(body))) return new LocationHook(LEVEL_SECTION_OPERATION, 0);
        if (owner.equals(SpatialContracts.SMOKE_LOCATIONS) && name.equals("updateSmokeSourceAt")
                && desc.equals("(" + POS + ")V") && (access & Opcodes.ACC_STATIC) == 0)
            return new LocationHook(EXPLICIT_BLOCK_TARGET, 0);
        if (owner.equals(SpatialContracts.SUMMONED_ENTITY_TRACKER)
                && name.equals("processEntitiesInLevel") && desc.equals("(L" + SERVER_LEVEL + ";)V")
                && (access & Opcodes.ACC_STATIC) != 0) return new LocationHook(EXPLICIT_WORLD, 0);
        if ((access & Opcodes.ACC_SYNTHETIC) != 0) {
            return name.startsWith("lambda$") && (desc.contains("/event/tick/") || desc.contains("/event/TickEvent$")
                    || desc.contains("L" + SERVER + ";") || desc.contains("L" + SERVER_LEVEL + ";")
                    || desc.contains("L" + LEVEL + ";"))
                    ? new LocationHook(HANDLER_BODY) : null;
        }
        if (owner.equals(SERVER)) {
            if (name.equals("tickServer") && desc.equals(BOOLEAN_SUPPLIER)) return new LocationHook(SERVER_TICK);
            if (name.equals("wrapRunnable") && desc.equals("(Ljava/lang/Runnable;)Lnet/minecraft/server/TickTask;"))
                return new LocationHook(WRAP_TASK, 0, -1, true);
        }
        if ((owner.equals(EVENT_LOOP) || owner.equals(CHUNK_EXECUTOR))
                && name.equals("doRunTask") && desc.equals("(Ljava/lang/Runnable;)V")) return new LocationHook(TASK, 0);
        if (owner.equals(EVENT_LOOP) && name.equals("tell") && desc.equals("(Ljava/lang/Runnable;)V"))
            return new LocationHook(ADMIT_TASK, 0);
        if (owner.equals(SERVER_LEVEL)) {
            if (name.equals("tick") && desc.equals(BOOLEAN_SUPPLIER)) return new LocationHook(WORLD);
            if (name.equals("tickNonPassenger")) return new LocationHook(ENTITY, 0);
            if (name.equals("tickPassenger")) return new LocationHook(ENTITY, 1);
            if (name.equals("tickChunk")) return new LocationHook(CHUNK, 0);
            if (name.equals("tickBlock") || name.equals("tickPrecipitation")) return new LocationHook(BLOCK, 0, name.equals("tickBlock") ? 1 : -1);
            if (name.equals("tickFluid")) return new LocationHook(LocationRecorder.FLUID, 0, 1);
            if (name.equals("doBlockEvent")) return new LocationHook(BLOCK_EVENT, 0);
        }
        if (owner.equals(SERVER_LEVEL) || owner.equals(LEVEL)) {
            if (name.equals("neighborChanged")) return new LocationHook(NEIGHBOR, desc.startsWith("(" + POS) ? 0 : 1);
            if (desc.startsWith("(" + POS) && Set.of("setBlock", "removeBlock", "destroyBlock", "sendBlockUpdated",
                    "blockUpdated", "blockEntityChanged", "removeBlockEntity").contains(name))
                return new LocationHook(LEVEL_BLOCK_OPERATION, 0, name.equals("setBlock") ? 1 : -1);
            if (name.equals("setBlockEntity") && desc.equals("(Lnet/minecraft/world/level/block/entity/BlockEntity;)V"))
                return new LocationHook(LEVEL_BLOCK_ENTITY, 0);
        }
        if (owner.equals(LEVEL_CHUNK)) {
            if (name.equals("setBlockState") && desc.startsWith("(" + POS))
                return new LocationHook(CHUNK_BLOCK_OPERATION, 0, 1);
            if (desc.equals("()V") && Set.of("runPostLoad", "postProcessGeneration", "registerAllBlockEntitiesAfterLevelLoad").contains(name))
                return new LocationHook(CHUNK_OPERATION);
            if (name.equals("addAndRegisterBlockEntity") && desc.equals("(Lnet/minecraft/world/level/block/entity/BlockEntity;)V"))
                return new LocationHook(LEVEL_BLOCK_ENTITY, 0);
        }
        if (owner.equals(GAME_MODE) && name.equals("useItemOn") && desc.startsWith("(Lnet/minecraft/server/level/ServerPlayer;L"
                + LEVEL + ";Lnet/minecraft/world/item/ItemStack;Lnet/minecraft/world/InteractionHand;"
                + "Lnet/minecraft/world/phys/BlockHitResult;)"))
            return new LocationHook(BLOCK_INTERACTION, 1, 4);
        if ((owner.equals(ENTITY_BASE) || owner.equals(LIVING))
                && Set.of("move", "hurt", "heal", "kill", "remove", "discard").contains(name)
                && (access & Opcodes.ACC_STATIC) == 0)
            return new LocationHook(ENTITY_OPERATION);
        if (owner.equals(TICKING_BLOCK)
                && name.equals("tick") && desc.equals("()V")) return new LocationHook(BLOCK_ENTITY);
        if (owner.equals(BLOCK_STATE) && name.equals("randomTick"))
            return new LocationHook(RANDOM, 0, 1);
        if (owner.equals(BLOCK_STATE) && (name.equals("handleNeighborChanged") || name.equals("neighborChanged"))
                && desc.startsWith("(L" + LEVEL + ";" + POS))
            return new LocationHook(NEIGHBOR_STATE, 0, 1);
        if (owner.equals(FLUID) && name.equals("randomTick"))
            return new LocationHook(RANDOM_FLUID, 0, 1);
        if (owner.equals("net/neoforged/neoforge/capabilities/BlockCapability")
                && name.equals("getCapability") && desc.startsWith("(Lnet/minecraft/world/level/Level;" + POS))
            return new LocationHook(CAPABILITY, 0, 1, true);
        if (owner.equals("net/neoforged/neoforge/capabilities/BlockCapabilityCache")
                && name.equals("getCapability") && desc.equals("()Ljava/lang/Object;"))
            return new LocationHook(CACHED_CAPABILITY, -1, -1, true);
        if (owner.equals("net/neoforged/neoforge/event/EventHooks")
                || owner.equals("net/minecraftforge/event/ForgeEventFactory")) {
            if (desc.startsWith("(L" + LEVEL + ";")) {
                if (name.equals("fireLevelTickPre") || name.equals("onPreLevelTick")) return new LocationHook(LEVEL_PRE, 0);
                if (name.equals("fireLevelTickPost") || name.equals("onPostLevelTick")) return new LocationHook(LEVEL_POST, 0);
            }
            if (desc.contains("L" + SERVER + ";")) {
                if (name.equals("fireServerTickPre") || name.equals("onPreServerTick")) return new LocationHook(SERVER_PRE);
                if (name.equals("fireServerTickPost") || name.equals("onPostServerTick")) return new LocationHook(SERVER_POST);
            }
        }
        if (owner.equals("net/fabricmc/fabric/impl/lookup/block/BlockApiLookupImpl") && name.equals("find")
                && desc.startsWith("(Lnet/minecraft/world/level/Level;" + POS) && Type.getReturnType(desc).getSort() == Type.OBJECT)
            return new LocationHook(CAPABILITY, 0, 1, true);
        if (name.equals("getCapability") && desc.startsWith("(Lnet/minecraftforge/common/capabilities/Capability;")
                && desc.endsWith("Lnet/minecraftforge/common/util/LazyOptional;"))
            return new LocationHook(CAPABILITY_OWNER, 0, Type.getArgumentTypes(desc).length == 2
                    && desc.contains("Lnet/minecraft/core/Direction;") ? 1 : -1, true);
        // The result of orElse/orElseGet can be the caller's fallback, not the capability.
        if (owner.equals("net/minecraftforge/common/util/LazyOptional")
                && name.equals("getValue") && desc.equals("()Ljava/lang/Object;"))
            return new LocationHook(OPTIONAL_HANDLER, -1, -1, true);
        if ((access & Opcodes.ACC_STATIC) != 0) {
            if (STORAGE.contains(name) || name.equals("insertItemStacked") || name.equals("insertStacking")) {
                Type[] arguments = Type.getArgumentTypes(desc);
                int endpoint = -1;
                for (int i = 0; i < arguments.length; i++) {
                    String type = arguments[i].getDescriptor();
                    if (!isStorageEndpoint(type)) continue;
                    if (endpoint >= 0) return null; // Transfers with two endpoints have no unique target.
                    endpoint = i;
                }
                if (endpoint >= 0) return new LocationHook(ENDPOINT_ARGUMENT, endpoint);
            }
            return desc.contains("/event/tick/") || desc.contains("/event/TickEvent$")
                    ? new LocationHook(HANDLER_BODY) : null;
        }
        if (desc.startsWith("()") && POSITION_METADATA.contains(name)) return null;
        if (STORAGE.contains(name) || LocationSymbols.blockEntityPackage(owner)
                || !owner.startsWith("net/minecraft/") && !owner.startsWith("net/neoforged/")
                    && !owner.startsWith("net/minecraftforge/") && !owner.startsWith("net/fabricmc/"))
            return new LocationHook(STORAGE.contains(name) || !desc.contains("/event/tick/") && !desc.contains("/event/TickEvent$")
                    ? RECEIVER : HANDLER_BODY);
        return null;
    }

    private static boolean changesSectionLight(MethodNode method) {
        for (var instruction : method.instructions) {
            if (instruction instanceof MethodInsnNode call
                    && LocationSymbols.type(call.owner).equals("net/minecraft/server/level/ChunkHolder")
                    && LocationSymbols.method(call.name).equals("sectionLightChanged")) return true;
        }
        return false;
    }

    private static boolean isStorageEndpoint(String type) {
        return type.equals("Lnet/fabricmc/fabric/api/transfer/v1/storage/Storage;")
                || (type.startsWith("Lnet/neoforged/neoforge/") || type.startsWith("Lnet/minecraftforge/"))
                && (type.endsWith("/IItemHandler;") || type.endsWith("/IItemHandlerModifiable;")
                    || type.endsWith("/IFluidHandler;") || type.endsWith("/IEnergyStorage;"));
    }

    private static final class InstrumentedMethod extends AdviceAdapter {
        private final Label start = new Label();
        private final long generation;
        private final long callOwner;
        private final String callClassName;
        private final String callName;
        private final String callDescriptor;
        private final LocationHook hook;
        private final boolean legacy;
        private final boolean isStatic;
        private final boolean lookupContext;
        private final String operation;
        private final boolean namedOperation;
        private final FieldInsnNode tickingTarget;
        private final int[] savedInputs;
        private AnalyzerAdapter frames;
        private int tokenSlot;
        private int entries;

        InstrumentedMethod(MethodNode original, MethodNode result, long generation, long callOwner, LocationHook hook, boolean legacy,
                           String className) {
            super(Opcodes.ASM9, result, original.access, original.name, original.desc);
            this.generation = generation;
            this.callOwner = callOwner;
            this.callClassName = className;
            this.callName = original.name;
            this.callDescriptor = original.desc;
            this.hook = hook;
            this.legacy = legacy;
            this.isStatic = (original.access & Opcodes.ACC_STATIC) != 0;
            this.namedOperation = hook != null && hook.kind != REFLECTED_LISTENER && (hook.kind == RECEIVER || hook.kind >= LEVEL_BLOCK_OPERATION);
            this.operation = namedOperation ? className + "#" + original.name : null;
            this.lookupContext = hook != null && hook.kind == CAPABILITY && hasLookupContext(original.desc);
            this.tickingTarget = hook != null && hook.kind == BLOCK_ENTITY ? tickingTarget(original, className) : null;
            this.savedInputs = hook != null && hook.onReturn ? returnInputs(original) : new int[0];
        }

        // A stack-map frame may discard an argument even without a store instruction.
        // Snapshot exactly the references this return hook consumes.
        private int[] returnInputs(MethodNode original) {
            Type[] args = Type.getArgumentTypes(original.desc);
            int size = isStatic ? 0 : 1;
            for (Type arg : args) size += arg.getSize();
            int[] saved = new int[size];
            Arrays.fill(saved, -1);
            if (!isStatic) saved[0] = -2;
            int slot = isStatic ? 0 : 1;
            for (int i = 0; i < args.length; i++) {
                if (i == hook.first || i == hook.second || lookupContext && i >= 2) saved[slot] = -2;
                slot += args[i].getSize();
            }
            return saved;
        }

        // Read the exact field used by the vanilla ticker, including remapped names.
        private static FieldInsnNode tickingTarget(MethodNode method, String className) {
            String owner = className.replace('.', '/');
            FieldInsnNode target = null;
            for (var insn : method.instructions) {
                if (!(insn instanceof FieldInsnNode field) || field.getOpcode() != GETFIELD || !field.owner.equals(owner)
                        || !LocationSymbols.descriptor(field.desc).equals("Lnet/minecraft/world/level/block/entity/BlockEntity;")) continue;
                if (target != null && !target.name.equals(field.name)) return null;
                target = field;
            }
            return target;
        }

        private static boolean hasLookupContext(String descriptor) {
            Type[] arguments = Type.getArgumentTypes(descriptor);
            return arguments.length == 5 && arguments[2].getSort() == Type.OBJECT
                    && arguments[3].getSort() == Type.OBJECT && arguments[4].getSort() == Type.OBJECT;
        }

        private void receiverAndArguments() {
            if (isStatic) visitInsn(ACONST_NULL);
            else reference(0, -1);
            if (tickingTarget != null) {
                loadThis();
                visitFieldInsn(GETFIELD, tickingTarget.owner, tickingTarget.name, tickingTarget.desc);
            } else argument(hook.first);
            argument(hook.second);
        }

        private void argument(int index) {
            if (index < 0) visitInsn(ACONST_NULL);
            else if (savedInputs.length == 0) loadArg(index);
            else {
                int slot = isStatic ? 0 : 1;
                Type[] args = Type.getArgumentTypes(callDescriptor);
                for (int i = 0; i < index; i++) slot += args[i].getSize();
                reference(slot, index);
            }
        }

        private void reference(int slot, int arg) {
            if (savedInputs.length != 0 && savedInputs[slot] >= 0) {
                // NeoForge can resolve state and block entity in place. Keep these
                // typed values when the verifier still proves the original slot usable.
                boolean detail = lookupContext && (arg == 2 || arg == 3);
                Object actual = !detail || frames.locals == null || slot >= frames.locals.size() ? null : frames.locals.get(slot);
                if (!detail || !Type.getArgumentTypes(callDescriptor)[arg].getInternalName().equals(actual)
                        && !Opcodes.NULL.equals(actual)) {
                    loadLocal(savedInputs[slot], Type.getType(Object.class));
                    return;
                }
            }
            if (arg < 0) loadThis();
            else loadArg(arg);
        }

        private void probe(String site, String method, String descriptor) {
            if (legacy) {
                // Old class files lack invokedynamic. The recorder immediately
                // returns on its null active token before doing any other work.
                String recorder = hook == null ? "CallRecorder" : "LocationRecorder";
                visitMethodInsn(INVOKESTATIC, "net/anixty/ticksight/agent/" + recorder, method, descriptor, false);
            } else {
                invokeDynamic(site, descriptor, GATE);
            }
        }

        @Override
        protected void onMethodEnter() {
            if (++entries != 1) return;
            for (int slot = 0; slot < savedInputs.length; slot++) {
                if (savedInputs[slot] != -2) continue;
                visitVarInsn(ALOAD, slot);
                savedInputs[slot] = newLocal(Type.getType(Object.class));
                storeLocal(savedInputs[slot], Type.getType(Object.class));
            }
            push(generation);
            if (hook == null) {
                push(callOwner);
                push(callClassName);
                push(callName);
                push(callDescriptor);
                probe("callEnter", "enter", "(JJLjava/lang/String;Ljava/lang/String;Ljava/lang/String;)J");
            } else if (hook.onReturn) {
                probe("locationToken", "token", "(J)J");
            } else {
                push(hook.kind);
                // Forward existing object references only. All lookup, clocks and
                // allocations are behind the joined call site's recording target.
                receiverAndArguments();
                if (namedOperation) {
                    push(operation);
                    probe("locationOperation", "enterOperation", "(JILjava/lang/Object;Ljava/lang/Object;Ljava/lang/Object;Ljava/lang/String;)J");
                } else {
                    probe("locationEnter", "enter", "(JILjava/lang/Object;Ljava/lang/Object;Ljava/lang/Object;)J");
                }
            }
            tokenSlot = newLocal(Type.LONG_TYPE);
            storeLocal(tokenSlot, Type.LONG_TYPE);
            mark(start);
        }

        @Override
        protected void onMethodExit(int opcode) {
            if (hook != null && hook.onReturn) {
                if (opcode != ARETURN) return;
                dup();
                push(generation);
                loadLocal(tokenSlot, Type.LONG_TYPE);
                push(hook.kind);
                receiverAndArguments();
                if (lookupContext) {
                    // Existing argument slots can contain state already resolved by the lookup.
                    argument(2);
                    argument(3);
                    argument(4);
                    probe("locationLookupReturn", "returnedLookup", "(Ljava/lang/Object;JJILjava/lang/Object;Ljava/lang/Object;Ljava/lang/Object;Ljava/lang/Object;Ljava/lang/Object;Ljava/lang/Object;)V");
                } else {
                    probe("locationReturn", "returned", "(Ljava/lang/Object;JJILjava/lang/Object;Ljava/lang/Object;Ljava/lang/Object;)V");
                }
            } else if (opcode != ATHROW) {
                exit(false);
            }
        }

        private void exit(boolean failed) {
            push(generation);
            loadLocal(tokenSlot, Type.LONG_TYPE);
            if (hook == null) {
                probe("callExit", "exit", "(JJ)V");
            } else {
                push(failed);
                probe("locationExit", "exit", "(JJZ)V");
            }
        }

        @Override
        public void visitMaxs(int maxStack, int maxLocals) {
            if (entries == 1 && (hook == null || !hook.onReturn)) {
                var end = new Label();
                // Existing handlers retain priority. Defer every escaping throwable to the original caller.
                mv.visitTryCatchBlock(start, end, end, null);
                mv.visitLabel(end);
                Object[] locals = new Object[tokenSlot + 1];
                Arrays.fill(locals, TOP);
                locals[tokenSlot] = LONG;
                mv.visitFrame(F_NEW, locals.length, locals, 1, new Object[] {"java/lang/Throwable"});
                exit(true);
                mv.visitInsn(ATHROW);
            }
            super.visitMaxs(maxStack, maxLocals);
        }
    }
}
