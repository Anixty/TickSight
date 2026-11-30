package net.anixty.ticksight.agent;

import java.util.function.BooleanSupplier;

/** An explicitly retained instrumented class set. Data belongs to individual recorders. */
public final class PreparedAgent {
    private final AgentSession session;

    public PreparedAgent(boolean calls, boolean locations, long memoryLimit) {
        session = new AgentSession(calls, locations, memoryLimit);
    }

    AgentSession session() { return session; }

    public void install(Class<?> server, AgentWork work) { AgentSession.install(session, server, work); }
    /** Synchronous installation before the first server tick. Later transitions use ordinary tick grants. */
    public void installAtStartup(Class<?> server, AgentWork work) { installAtStartup(server, work, () -> false); }
    public void installAtStartup(Class<?> server, AgentWork work, BooleanSupplier stopping) {
        AgentSession.installAtStartup(session, server, work, stopping);
    }
    public void cancelInstall() { session.cancelInstall(); }
    public boolean hasPendingDefinitions() { return session.hasPendingDefinitions(); }
    public void refreshPending(BooleanSupplier cancelled) { AgentSession.refreshPending(session, cancelled); }
    public void refreshLocations(BooleanSupplier cancelled) {
        if (!session.instrumentLocations) throw new IllegalStateException("Locations are not prepared");
        refreshPending(cancelled);
    }
    public void finishCapture() { session.finishCapture(); }
    public void restore() { AgentSession.restore(session); }
}
