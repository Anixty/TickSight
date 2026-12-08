package net.anixty.ticksight.agent;

import static org.objectweb.asm.Opcodes.*;

import java.io.IOException;
import java.lang.invoke.*;
import java.lang.reflect.Modifier;
import java.util.*;
import org.objectweb.asm.*;
import org.objectweb.asm.tree.*;

/**
 * Per-call provenance for a state read from a live directional container and handed directly to a
 * callback.
 */
public final class SidedStateDispatch {
  public record Match(Object host, Object item) {}

  private static final String GATE = Type.getInternalName(DispatchGate.class);
  private static final String BSM =
      "(Ljava/lang/invoke/MethodHandles$Lookup;Ljava/lang/String;Ljava/lang/invoke/MethodType;JLjava/lang/invoke/MethodHandle;";
  private static final Handle READ =
      new Handle(
          H_INVOKESTATIC, GATE, "bootstrapSidedRead", BSM + ")Ljava/lang/invoke/CallSite;", false);
  private static final Handle CALL =
      new Handle(
          H_INVOKESTATIC,
          GATE,
          "bootstrapSidedCall",
          BSM + "Ljava/lang/invoke/MethodHandle;Ljava/lang/String;)Ljava/lang/invoke/CallSite;",
          false);
  private static final Handle REMEMBER =
      new Handle(
          H_INVOKESTATIC,
          GATE,
          "bootstrapStateReceipt",
          BSM + ")Ljava/lang/invoke/CallSite;",
          false);
  private static final Handle UNPACK =
      new Handle(
          H_INVOKESTATIC,
          GATE,
          "bootstrapStateValue",
          "(Ljava/lang/invoke/MethodHandles$Lookup;Ljava/lang/String;Ljava/lang/invoke/MethodType;)Ljava/lang/invoke/CallSite;",
          false);
  private static final Handle USE =
      new Handle(
          H_INVOKESTATIC,
          GATE,
          "bootstrapStateUse",
          BSM + "Ljava/lang/String;)Ljava/lang/invoke/CallSite;",
          false);
  private static final MethodHandle READ_ACTIVE, CALL_ACTIVE, RECEIPT, VALUE, USE_ACTIVE;

  static {
    try {
      var lookup = MethodHandles.lookup();
      READ_ACTIVE =
          lookup.findStatic(
              SidedStateDispatch.class,
              "read",
              MethodType.methodType(
                  Object.class,
                  MethodHandle.class,
                  String.class,
                  Object.class,
                  Object.class,
                  Object.class));
      CALL_ACTIVE =
          lookup.findStatic(
              SidedStateDispatch.class,
              "call",
              MethodType.methodType(
                  void.class,
                  long.class,
                  String.class,
                  String.class,
                  Class.class,
                  MethodHandle.class,
                  MethodHandle.class,
                  Object[].class));
      RECEIPT =
          lookup.findStatic(
              SidedStateDispatch.class,
              "receipt",
              MethodType.methodType(
                  Object.class,
                  long.class,
                  String.class,
                  Class.class,
                  MethodHandle.class,
                  Object.class));
      VALUE =
          lookup.findStatic(
              SidedStateDispatch.class, "value", MethodType.methodType(Object.class, Object.class));
      USE_ACTIVE =
          lookup.findStatic(
              SidedStateDispatch.class,
              "use",
              MethodType.methodType(
                  void.class, long.class, String.class, MethodHandle.class, Object[].class));
    } catch (ReflectiveOperationException e) {
      throw new ExceptionInInitializerError(e);
    }
  }

  private static boolean source(MethodInsnNode c) {
    return c.getOpcode() == INVOKEINTERFACE && FaceSlotHosts.reader(0, c.desc);
  }

  private static boolean getter(int access, String desc) {
    return (access & (ACC_STATIC | ACC_NATIVE | ACC_ABSTRACT | ACC_BRIDGE)) == 0
        && desc.startsWith("()L");
  }

  private static boolean consumer(int access, String desc) {
    return (access & (ACC_STATIC | ACC_NATIVE | ACC_ABSTRACT | ACC_BRIDGE)) == 0
        && desc.endsWith(")V");
  }

  /** A resource can nominate a class for inspection but cannot supply provenance. */
  private static final ClassValue<Boolean> CANDIDATES =
      new ClassValue<>() {
        @Override
        protected Boolean computeValue(Class<?> type) {
          if (!FaceSlotHosts.modClass(type) || !FaceSlotHosts.possibleSidedDispatch(type))
            return false;
          String owner = Type.getInternalName(type);
          try (var in = type.getResourceAsStream("/" + owner + ".class")) {
            if (in == null) return false;
            var producers = new HashSet<String>();
            var callers = new HashSet<String>();
            var visitor =
                new ClassVisitor(ASM9) {
                  int fields;

                  @Override
                  public FieldVisitor visitField(int a, String n, String d, String s, Object v) {
                    if ((a & (ACC_FINAL | ACC_STATIC)) == ACC_FINAL && d.startsWith("L")) fields++;
                    return null;
                  }

                  @Override
                  public MethodVisitor visitMethod(
                      int a, String n, String d, String s, String[] e) {
                    boolean get = getter(a, d);
                    if (fields < 2 || !get && !consumer(a, d)) return null;
                    return new MethodVisitor(ASM9) {
                      @Override
                      public void visitMethodInsn(
                          int op, String o, String m, String signature, boolean itf) {
                        if (get
                            && op == INVOKEINTERFACE
                            && FaceSlotHosts.reader(0, signature)
                            && signature.endsWith(d.substring(1))) producers.add(n + d);
                        if (!get && op == INVOKEVIRTUAL && o.equals(owner) && getter(0, signature))
                          callers.add(m + signature);
                      }
                    };
                  }
                };
            new ClassReader(in).accept(visitor, ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);
            return !Collections.disjoint(producers, callers);
          } catch (IOException | RuntimeException | LinkageError unavailable) {
            return false;
          }
        }
      };

  static boolean candidate(Class<?> type) {
    return CANDIDATES.get(type);
  }

  private static AbstractInsnNode real(AbstractInsnNode n) {
    while (n != null && n.getOpcode() < 0) n = n.getNext();
    return n;
  }

  private static MethodInsnNode directionalReturn(MethodNode m) {
    if (!getter(m.access, m.desc) || !m.tryCatchBlocks.isEmpty() || m.instructions.size() > 128)
      return null;
    MethodInsnNode found = null;
    for (var n : m.instructions) {
      if (n.getOpcode() != ARETURN) continue;
      var prev = n.getPrevious();
      while (prev != null && prev.getOpcode() < 0) prev = prev.getPrevious();
      if (found != null
          || !(prev instanceof MethodInsnNode c)
          || !source(c)
          || !c.desc.endsWith(m.desc.substring(1))) return null;
      found = c;
    }
    return found;
  }

  static Set<String> producers(List<MethodNode> methods) {
    var result = new HashSet<String>();
    for (var method : methods)
      if (directionalReturn(method) != null) result.add(method.name + method.desc);
    return Set.copyOf(result);
  }

  private static Handle handle(MethodInsnNode c) {
    return new Handle(c.itf ? H_INVOKEINTERFACE : H_INVOKEVIRTUAL, c.owner, c.name, c.desc, c.itf);
  }

  static boolean wrap(String owner, MethodNode method, Set<String> producers, long generation) {
    if (producers.isEmpty()) return false;
    if (producers.contains(method.name + method.desc)) {
      var read = directionalReturn(method);
      if (read == null) return false;
      method.instructions.insertBefore(read, new VarInsnNode(ALOAD, 0));
      method.maxStack++;
      String desc =
          "(L" + read.owner + ";" + read.desc.substring(1).replace(")", "L" + owner + ";)");
      method.instructions.set(
          read, new InvokeDynamicInsnNode(method.name, desc, READ, generation, handle(read)));
      return true;
    }
    if (!consumer(method.access, method.desc)) return false;
    boolean changed = false;
    for (var n : method.instructions.toArray()) {
      if (!(n instanceof MethodInsnNode g)
          || g.getOpcode() != INVOKEVIRTUAL
          || !g.owner.equals(owner)
          || !producers.contains(g.name + g.desc)) continue;
      // Adjacency also excludes jump targets/frames between producer and consumer.
      if (g.getNext() instanceof VarInsnNode store && store.getOpcode() == ASTORE) {
        if (wrapStored(method, g, store, generation)) changed = true;
        continue;
      }
      if (!(g.getNext() instanceof MethodInsnNode c)
          || c.getOpcode() != INVOKEINTERFACE
          || !c.desc.endsWith(")V")) continue;
      var args = Type.getArgumentTypes(c.desc);
      if (args.length < 1
          || args.length > 8
          || !args[args.length - 1].equals(Type.getReturnType(g.desc))) continue;
      Type[] params = new Type[args.length + 1];
      params[0] = Type.getObjectType(c.owner);
      System.arraycopy(args, 0, params, 1, args.length - 1);
      params[args.length] = Type.getObjectType(g.owner);
      method.instructions.set(
          g,
          new InvokeDynamicInsnNode(
              g.name,
              Type.getMethodDescriptor(Type.VOID_TYPE, params),
              CALL,
              generation,
              handle(g),
              handle(c),
              c.owner.replace('/', '.') + "#" + c.name));
      method.instructions.remove(c);
      changed = true;
    }
    return changed;
  }

  // A real local can also be used to calculate earlier arguments. Preserve the getter's evaluation
  // order and carry its receipt in a separate local. Only one straight-line definition and use
  // qualify.
  private static boolean wrapStored(
      MethodNode method, MethodInsnNode getter, VarInsnNode store, long generation) {
    if (!method.tryCatchBlocks.isEmpty()
        || method.maxLocals >= 128
        || method.instructions.size() > 192) return false;
    MethodInsnNode consumer = null;
    boolean assigned = false;
    for (var n : method.instructions) {
      if (n instanceof JumpInsnNode
          || n instanceof TableSwitchInsnNode
          || n instanceof LookupSwitchInsnNode
          || n.getOpcode() == RET
          || n instanceof IincInsnNode i && i.var == store.var) return false;
      if (n == store) {
        assigned = true;
        continue;
      }
      if (!(n instanceof VarInsnNode local) || local.var != store.var) continue;
      if (!assigned || local.getOpcode() != ALOAD) return false;
      if (!(real(n.getNext()) instanceof MethodInsnNode c)
          || c.getOpcode() != INVOKEINTERFACE
          || !c.desc.endsWith(")V")) continue;
      Type[] args = Type.getArgumentTypes(c.desc);
      if (args.length == 0
          || args.length > 8
          || !args[args.length - 1].equals(Type.getReturnType(getter.desc))) continue;
      if (consumer != null) return false;
      consumer = c;
    }
    if (consumer == null) return false;
    int receipt = method.maxLocals++;
    method.maxStack += 2;
    var source = new InsnList();
    source.add(
        new InvokeDynamicInsnNode(
            getter.name,
            "(L" + getter.owner + ";)Ljava/lang/Object;",
            REMEMBER,
            generation,
            handle(getter)));
    source.add(new InsnNode(DUP));
    source.add(new VarInsnNode(ASTORE, receipt));
    source.add(
        new InvokeDynamicInsnNode(
            "state", "(Ljava/lang/Object;)" + Type.getReturnType(getter.desc), UNPACK));
    method.instructions.insertBefore(getter, source);
    method.instructions.remove(getter);
    method.instructions.insertBefore(consumer, new VarInsnNode(ALOAD, receipt));
    String desc =
        "(L"
            + consumer.owner
            + ";"
            + consumer.desc.substring(1).replace(")", "Ljava/lang/Object;)");
    method.instructions.set(
        consumer,
        new InvokeDynamicInsnNode(
            consumer.name,
            desc,
            USE,
            generation,
            handle(consumer),
            consumer.owner.replace('/', '.') + "#" + consumer.name));
    return true;
  }

  private static final class Read {
    final Object producer;
    final String method;
    Object container, side, state;
    boolean repeated;
    long capture;

    Read(Object producer, String method) {
      this.producer = producer;
      this.method = method;
    }
  }

  private static final ThreadLocal<Read> ACTIVE = new ThreadLocal<>();

  static CallSite bootstrapRead(
      String name, MethodType type, MethodHandle original, MethodHandle enabled) {
    var idle = MethodHandles.dropArguments(original, 2, type.parameterType(2));
    var active =
        MethodHandles.insertArguments(
            READ_ACTIVE, 0, original.asType(MethodType.genericMethodType(2)), name);
    return new ConstantCallSite(MethodHandles.guardWithTest(enabled, active.asType(type), idle));
  }

  static CallSite bootstrapCall(
      String name,
      MethodType type,
      long gen,
      MethodHandle get,
      MethodHandle target,
      String operation,
      MethodHandle enabled) {
    int last = type.parameterCount() - 1;
    var idle = MethodHandles.collectArguments(target, last, get);
    var active =
        MethodHandles.insertArguments(
            CALL_ACTIVE,
            0,
            gen,
            name,
            operation,
            type.parameterType(last),
            get.asType(MethodType.genericMethodType(1)),
            target.asSpreader(Object[].class, type.parameterCount()));
    return new ConstantCallSite(
        MethodHandles.guardWithTest(
            enabled, active.asCollector(Object[].class, type.parameterCount()).asType(type), idle));
  }

  static CallSite bootstrapReceipt(
      String name, MethodType type, long gen, MethodHandle get, MethodHandle enabled) {
    var active =
        MethodHandles.insertArguments(
            RECEIPT,
            0,
            gen,
            name,
            type.parameterType(0),
            get.asType(MethodType.genericMethodType(1)));
    return new ConstantCallSite(
        MethodHandles.guardWithTest(enabled, active.asType(type), get.asType(type)));
  }

  static CallSite bootstrapValue(MethodType type) {
    return new ConstantCallSite(VALUE.asType(type));
  }

  static CallSite bootstrapUse(
      MethodType type, long gen, MethodHandle target, String operation, MethodHandle enabled) {
    int params = type.parameterCount();
    var idle = MethodHandles.dropArguments(target, params - 1, Object.class);
    var active =
        MethodHandles.insertArguments(
            USE_ACTIVE, 0, gen, operation, idle.asSpreader(Object[].class, params));
    return new ConstantCallSite(
        MethodHandles.guardWithTest(
            enabled, active.asCollector(Object[].class, params).asType(type), idle));
  }

  private static Object receipt(
      long gen, String name, Class<?> expected, MethodHandle get, Object producer)
      throws Throwable {
    if (producer == null || producer.getClass() != expected)
      return (Object) get.invokeExact(producer);
    Read before = ACTIVE.get(), r = new Read(producer, name);
    r.capture = LocationRecorder.token(gen);
    ACTIVE.set(r);
    try {
      Object value = (Object) get.invokeExact(producer);
      return value != null && r.state == value && r.side != null && !r.repeated ? r : value;
    } finally {
      restore(before);
    }
  }

  private static Object value(Object receipt) {
    return receipt instanceof Read r ? r.state : receipt;
  }

  private static void restore(Read previous) {
    if (previous == null) ACTIVE.remove();
    else ACTIVE.set(previous);
  }

  private static long enter(
      long gen, String operation, Object callback, Object state, Object receipt) {
    if (!(receipt instanceof Read r)
        || r.state != state
        || r.capture == 0
        || r.capture != LocationRecorder.token(gen)) return 0;
    Read before = ACTIVE.get();
    ACTIVE.set(r);
    try {
      return LocationRecorder.enterOperation(
          gen, LocationRecorder.SIDED_STATE_DISPATCH, callback, r.container, r.side, operation);
    } finally {
      restore(before);
    }
  }

  private static void use(long gen, String op, MethodHandle callback, Object[] args)
      throws Throwable {
    long token = enter(gen, op, args[0], args[args.length - 2], args[args.length - 1]);
    try {
      callback.invokeExact(args);
    } finally {
      if (token != 0) LocationRecorder.exit(gen, token, false);
    }
  }

  private static Object read(
      MethodHandle original, String name, Object container, Object side, Object producer)
      throws Throwable {
    Object value = original.invokeExact(container, side);
    Read r = ACTIVE.get();
    if (r != null && r.producer == producer && name.equals(r.method)) {
      if (r.container != null) r.repeated = true;
      r.container = container;
      r.side = side;
      r.state = value;
    }
    return value;
  }

  private static void call(
      long gen,
      String name,
      String operation,
      Class<?> producerClass,
      MethodHandle get,
      MethodHandle callback,
      Object[] args)
      throws Throwable {
    int last = args.length - 1;
    Object producer = args[last];
    Object receipt = receipt(gen, name, producerClass, get, producer);
    args[last] = value(receipt);
    long token = enter(gen, operation, args[0], args[last], receipt);
    try {
      callback.invokeExact(args);
    } finally {
      if (token != 0) LocationRecorder.exit(gen, token, false);
    }
  }

  private static final String BLOCK_ENTITY = "net/minecraft/world/level/block/entity/BlockEntity",
      ITEM = "net/minecraft/world/item/Item";

  private static final class Ref {
    final Class<?> declaring;
    final String name, desc;
    final boolean finalField;
    private MethodHandle getter;
    private boolean linked;

    Ref(Class<?> declaring, String name, String desc, boolean finalField) {
      this.declaring = declaring;
      this.name = name;
      this.desc = desc;
      this.finalField = finalField;
    }

    Object get(Object instance) {
      if (!linked) {
        linked = true;
        try {
          var type =
              MethodType.fromMethodDescriptorString("()" + desc, declaring.getClassLoader())
                  .returnType();
          var lookup = MethodHandles.privateLookupIn(declaring, MethodHandles.lookup());
          var direct = lookup.findGetter(declaring, name, type);
          if (!finalField || Modifier.isFinal(lookup.revealDirect(direct).getModifiers()))
            getter = direct.asType(MethodType.genericMethodType(1));
        } catch (ReflectiveOperationException | LinkageError | RuntimeException unavailable) {
          return null;
        }
      }
      if (getter == null) return null;
      try {
        return (Object) getter.invokeExact(instance);
      } catch (RuntimeException | LinkageError inaccessible) {
        return null;
      } catch (Throwable impossible) {
        throw new AssertionError(impossible);
      }
    }
  }

  private record Fields(List<Ref> members, List<Ref> hosts, List<Ref> maps, List<Ref> items) {}

  private static final Fields EMPTY_FIELDS = new Fields(List.of(), List.of(), List.of(), List.of());

  // Class resources nominate fields. Check every linked field's actual descriptor and required
  // final modifier.
  // Only types derived from one of the explicit contracts below are resolved for a direct read.
  private static boolean subtype(Class<?> anchor, String name, String target) {
    for (int i = 0; i < 16 && name != null; i++) {
      if (LocationSymbols.type(name).equals(target)) return true;
      if (name.startsWith("java/") || name.startsWith("net/minecraft/")) return false;
      String[] parent = new String[1];
      // The declared field's superclass may live in a different game module.
      try (var in = anchor.getClassLoader().getResourceAsStream(name + ".class")) {
        if (in == null) return false;
        var reader = new ClassReader(in);
        if (!name.equals(reader.getClassName())) return false;
        parent[0] = reader.getSuperName();
      } catch (IOException | RuntimeException | LinkageError unavailable) {
        return false;
      }
      name = parent[0];
    }
    return false;
  }

  // Enumerate only reference field descriptors from selected classes. A client-only field on a
  // dedicated
  // server must not be resolved just because a part state was observed.
  private static final ClassValue<Fields> FIELDS =
      new ClassValue<>() {
        @Override
        protected Fields computeValue(Class<?> cls) {
          var members = new ArrayList<Ref>();
          for (Class<?> c = cls; FaceSlotHosts.modClass(c); c = c.getSuperclass()) {
            final Class<?> declaring = c;
            if (!FaceSlotHosts.header(
                    c,
                    new ClassVisitor(ASM9) {
                      @Override
                      public FieldVisitor visitField(
                          int access, String name, String desc, String sig, Object v) {
                        if ((access & ACC_STATIC) == 0 && desc.startsWith("L"))
                          members.add(new Ref(declaring, name, desc, (access & ACC_FINAL) != 0));
                        return null;
                      }
                    })
                || members.size() > 48) return EMPTY_FIELDS;
          }
          var hosts = new ArrayList<Ref>();
          var maps = new ArrayList<Ref>();
          var items = new ArrayList<Ref>();
          for (var ref : members) {
            String type = Type.getType(ref.desc).getInternalName();
            if (ref.finalField && subtype(cls, type, BLOCK_ENTITY)) hosts.add(ref);
            if (ref.finalField && subtype(cls, type, "java/util/EnumMap")) maps.add(ref);
            if (LocationSymbols.type(type).equals(ITEM)) items.add(ref);
          }
          return new Fields(
              List.copyOf(members), List.copyOf(hosts), List.copyOf(maps), List.copyOf(items));
        }
      };
  private static final ClassValue<Set<String>> ANCESTRY =
      new ClassValue<>() {
        @Override
        protected Set<String> computeValue(Class<?> type) {
          var result = new HashSet<String>();
          for (Class<?> c = type; c != null && c != Object.class; c = c.getSuperclass()) {
            result.add(Type.getDescriptor(c));
            for (Class<?> i : c.getInterfaces()) result.addAll(get(i));
          }
          return Set.copyOf(result);
        }
      };
  private static final ClassValue<Boolean> JDK_MAP =
      new ClassValue<>() {
        @Override
        protected Boolean computeValue(Class<?> type) {
          try {
            return type.getMethod("get", Object.class).getDeclaringClass() == EnumMap.class;
          } catch (ReflectiveOperationException | RuntimeException | LinkageError unavailable) {
            return false;
          }
        }
      };

  private static Object finalBackref(Object parent, Object target) {
    Set<String> assignable = ANCESTRY.get(target.getClass());
    int count = 0;
    for (Ref f : FIELDS.get(parent.getClass()).members)
      if (f.finalField && assignable.contains(f.desc) && f.get(parent) == target) count++;
    return count == 1 ? target : null;
  }

  private static final ClassValue<Object[]> SIDES = new ClassValue<>() {
    @Override protected Object[] computeValue(Class<?> type) { return type.getEnumConstants(); }
  };

  private static boolean installed(Object container, Object callback, Object side, Object state) {
    boolean matched = false;
    for (Ref f : FIELDS.get(container.getClass()).maps) {
      Object map = f.get(container);
      if (!(map instanceof EnumMap<?, ?> slots) || !JDK_MAP.get(slots.getClass())) continue;
      Object tuple = slots.get(side);
      if (tuple == null
          || finalBackref(tuple, callback) == null
          || finalBackref(tuple, state) == null) continue;
      if (matched || !(side instanceof Enum<?> direction)) return false;
      Object[] sides = SIDES.get(direction.getDeclaringClass());
      if (sides.length != 6) return false;
      for (Object other : sides) {
        if (other == side) continue;
        Object occupant = slots.get(other);
        if (occupant != null && finalBackref(occupant, state) != null) return false;
      }
      if (slots.get(side) != tuple) return false;
      matched = true;
    }
    return matched;
  }

  public static Match match(Object container, Object callback) {
    Read r = ACTIVE.get();
    if (r == null
        || r.container != container
        || r.side == null
        || r.state == null
        || r.state == callback
        || callback == null) return null;
    try {
      var fields = FIELDS.get(container.getClass());
      if (fields.hosts.size() != 1) return null;
      Object host = fields.hosts.get(0).get(container);
      if (host == null
          || finalBackref(host, container) == null
          || !installed(container, callback, r.side, r.state)) return null;
      Object item = null;
      for (Ref f : FIELDS.get(callback.getClass()).items) {
        Object next = f.get(callback);
        if (next == null || finalBackref(next, callback) == null) continue;
        if (item != null) return new Match(host, null);
        item = next;
      }
      return new Match(host, item);
    } catch (RuntimeException | LinkageError unavailable) {
      return null;
    }
  }

  private SidedStateDispatch() {}
}
