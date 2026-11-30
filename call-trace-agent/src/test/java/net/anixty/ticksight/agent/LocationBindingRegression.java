package net.anixty.ticksight.agent;

import java.util.Objects;
import net.anixty.ticksight.agent.LocationRecorder.Binding;
import net.anixty.ticksight.agent.LocationRecorder.LookupDetail;
import net.anixty.ticksight.agent.LocationRecorder.Point;

final class LocationBindingRegression {
    static void run() {
        Point a = point("a", 1, true), b = point("a", 2, true), otherWorld = point("b", 1, true);
        Point excluded = point("a", 3, false), excludedHere = point("a", 1, false);
        Point world = new Point("a", null, null, null, "world", "Shared handler", null, null, true);
        permutations(a, b, a, world);
        permutations(a, b, excluded, null);
        permutations(a, b, otherWorld, null);
        permutations(a, a, excludedHere, null);
        permutations(a, b, excludedHere, null);
        var side = new LookupDetail("api", "north", null, null, null);
        var block = new LookupDetail("api", "north", "block", null, null);
        var entity = new LookupDetail("api", "north", null, "type", null);
        var joined = new LookupDetail("api", "north", "block", "type", null);
        permutations(a.withLookup(side), a.withLookup(block), a.withLookup(entity), a.withLookup(joined));
        var wrapper = new Binding(a);
        var handler = new Binding(b);
        handler.link(wrapper);
        if (!Objects.equals(world, wrapper.point())) throw new AssertionError("alias missed existing handler observations");
        wrapper.observe(excluded);
        if (handler.point() != null) throw new AssertionError("earlier handler rows retained an ambiguous wrapper position");
    }

    private static Point point(String dimension, int x, boolean included) {
        return new Point(dimension, x, 4, 5, "capability", "Block capability", null, null, included);
    }

    private static void permutations(Point a, Point b, Point c, Point expected) {
        Point[] observations = {a, b, c};
        for (int first = 0; first < 3; first++) {
            for (int second = 0; second < 3; second++) {
                if (second == first) continue;
                Binding binding = new Binding(observations[first]);
                binding.observe(observations[second]);
                binding.observe(observations[3 - first - second]);
                if (!Objects.equals(expected, binding.point())) throw new AssertionError("incorrect shared endpoint " + binding.point());
            }
        }
    }
}
