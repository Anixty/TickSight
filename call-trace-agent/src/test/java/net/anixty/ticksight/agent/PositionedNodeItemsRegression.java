package net.anixty.ticksight.agent;

/** The registered object must point back to the exact type of the current, verified network. */
final class PositionedNodeItemsRegression {
    static final class Token { final String key; Token(String key) { this.key = key; } }
    static final class Registered {
        final Token type;
        Registered(Token type) { this.type = type; }
    }
    static final class Ambiguous {
        final Token first, second;
        Ambiguous(Token type) { first = type; second = type; }
    }
    static final class Manager {
        private final Token type;
        Manager(Token type) { this.type = type; }
        public Token type() { return type; }
    }
    static final class Network { Manager manager; }
    static class Node {
        Network network;
        public final Token type() { return network.manager.type(); }
    }
    static final class ConcreteNode extends Node {}

    static void run() {
        var type = new Token("fixture:fluid");
        var item = new Registered(type);
        var network = new Network();
        network.manager = new Manager(type);
        var node = new ConcreteNode();
        node.network = network;
        var c = PositionedNodeItems.candidate(network, node, String.class);
        if (c == null || c.key() != type.key || !PositionedNodeItems.matchesItem(item, c))
            throw new AssertionError("current associated item was lost");
        if (PositionedNodeItems.candidate(new Network(), node, String.class) != null
                || PositionedNodeItems.matchesItem(new Ambiguous(type), c))
            throw new AssertionError("ambiguous token or unrelated network accepted");
        network.manager = new Manager(new Token("fixture:fluid"));
        if (PositionedNodeItems.matchesItem(item, PositionedNodeItems.candidate(network, node, String.class)))
            throw new AssertionError("same registry string hid a different token");
    }
    private PositionedNodeItemsRegression() {}
}
