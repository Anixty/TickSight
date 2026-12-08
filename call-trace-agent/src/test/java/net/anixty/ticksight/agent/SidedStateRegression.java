package net.anixty.ticksight.agent;

import java.lang.invoke.MethodHandles;
import java.lang.reflect.InvocationTargetException;
import java.util.EnumMap;
import net.minecraft.core.Direction;
import net.minecraft.world.level.block.entity.BlockEntity;
import org.objectweb.asm.*;
import org.objectweb.asm.commons.ClassRemapper;
import org.objectweb.asm.commons.SimpleRemapper;
import org.objectweb.asm.tree.ClassNode;

public final class SidedStateRegression {
  public interface State {}

  public interface Provider {
    State read(Direction side);
  }

  public interface Action {
    void update(Object network, State state);
  }

  public static final class Tuple {
    private final Action action;
    private final State state;

    Tuple(Action action, State state) {
      this.action = action;
      this.state = state;
    }
  }

  public static final class Device extends BlockEntity {
    private final ProviderImpl container = new ProviderImpl(this);
  }

  public static final class ProviderImpl implements Provider {
    private final Device device;
    private final EnumMap<Direction, Tuple> slots = new EnumMap<>(Direction.class);
    State supplied;
    RuntimeException failure;

    ProviderImpl(Device device) {
      this.device = device;
    }

    public State read(Direction side) {
      if (failure != null) throw failure;
      return supplied;
    }
  }

  public static class Dispatch {
    private final Provider provider;
    private final Action action;

    public Dispatch(Provider provider, Action action) {
      this.provider = provider;
      this.action = action;
    }

    public State state() {
      return provider.read(Direction.WEST);
    }

    public void run(Object network) {
      action.update(network, state());
    }

    public void stored(Object network) {
      State value = state();
      action.update(network, value);
    }

    public void swapped(Object network, State other) {
      State value = state();
      value = other;
      action.update(network, value);
    }

    public void unrelated(Object network, State other) {
      state();
      action.update(network, other);
    }
  }

  public static void run() throws Exception {
    if (!SidedStateDispatch.candidate(Dispatch.class)) throw new AssertionError("candidate");
    var klass = new ClassNode();
    try (var in =
        Dispatch.class.getResourceAsStream("/" + Type.getInternalName(Dispatch.class) + ".class")) {
      new ClassReader(in).accept(klass, 0);
    }
    var device = new Device();
    var state = new State() {};
    int[] calls = {0}, observed = {0};
    var failure = new IllegalStateException("fixture");
    boolean[] throwCall = {false};
    Action action =
        (network, s) -> {
          if (s != state) throw new AssertionError("wrong argument");
          calls[0]++;
          if (throwCall[0]) throw failure;
        };
    var provider = device.container;
    provider.supplied = state;
    provider.slots.put(Direction.WEST, new Tuple(action, state));
    Object server = new Object();
    var r =
        new LocationRecorder(
            new LocationRecorder.Bridge() {
              public boolean isServer(Object o) {
                return server == o;
              }

              public LocationRecorder.Point receiver(Object o) {
                return null;
              }

              public LocationRecorder.Point locate(int k, Object a, Object b, Object c, Object w) {
                return null;
              }

              public LocationRecorder.Point sidedStateHost(
                  Object container, Object side, Object callback) {
                var match = SidedStateDispatch.match(container, callback);
                if (match != null) {
                  if (match.host() != device || side != Direction.WEST)
                    throw new AssertionError("wrong host");
                  observed[0]++;
                }
                return null;
              }

              public void tickStarted(int n, long ms, long ns) {}

              public void tickEnded() {}
            },
            60_000_000_000L,
            1L << 26,
            0);
    r.activate();
    try {
      long generation = LocationRecorder.activeGeneration();
      var producers = SidedStateDispatch.producers(klass.methods);
      for (var method : klass.methods) {
        boolean changed = SidedStateDispatch.wrap(klass.name, method, producers, generation);
        if (changed
            != ("run".equals(method.name)
                || "stored".equals(method.name)
                || "state".equals(method.name))) throw new AssertionError(method.name);
      }
      var writer = new ClassWriter(0);
      String generated = Type.getInternalName(SidedStateRegression.class) + "Fixture";
      klass.nestHostClass = null;
      klass.innerClasses.clear();
      klass.accept(new ClassRemapper(writer, new SimpleRemapper(klass.name, generated)));
      var type = MethodHandles.lookup().defineClass(writer.toByteArray());
      Object d = type.getConstructor(Provider.class, Action.class).newInstance(provider, action);
      var run = type.getMethod("run", Object.class);
      long tick =
          LocationRecorder.enter(generation, LocationRecorder.SERVER_TICK, server, null, null);
      run.invoke(d, server);
      if (observed[0] != 1) throw new AssertionError("valid host missed");
      provider.slots.clear();
      provider.slots.put(Direction.EAST, new Tuple(action, state));
      run.invoke(d, server);
      provider.slots.put(Direction.WEST, new Tuple((n, s) -> {}, state));
      run.invoke(d, server);
      provider.slots.put(Direction.WEST, new Tuple(action, new State() {}));
      run.invoke(d, server);
      if (observed[0] != 1) throw new AssertionError("stale/other holder borrowed");
      provider.slots.put(Direction.WEST, new Tuple(action, state));
      run.invoke(d, server);
      if (observed[0] != 1) throw new AssertionError("state shared across two sides");
      provider.slots.remove(Direction.EAST);
      throwCall[0] = true;
      try {
        run.invoke(d, server);
        throw new AssertionError("lost callback failure");
      } catch (InvocationTargetException err) {
        if (err.getCause() != failure) throw err;
      }
      throwCall[0] = false;
      provider.failure = failure;
      try {
        run.invoke(d, server);
        throw new AssertionError("lost read failure");
      } catch (InvocationTargetException err) {
        if (err.getCause() != failure) throw err;
      }
      provider.failure = null;
      run.invoke(d, server);
      if (calls[0] != 7 || observed[0] != 3)
        throw new AssertionError("exception affected next callback");
      type.getMethod("stored", Object.class).invoke(d, server);
      if (calls[0] != 8 || observed[0] != 4) throw new AssertionError("stored receipt lost");
      LocationRecorder.exit(generation, tick, false);
    } finally {
      r.freeze();
    }
  }

  public static void main(String[] args) throws Exception {
    run();
  }
}
