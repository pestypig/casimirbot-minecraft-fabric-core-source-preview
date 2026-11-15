package com.casimirbot.helixsensor.fabric;

/** Keeps asynchronous pairing work scoped to one integrated server instance. */
final class FabricServerOperationSession {
    private Object server;
    private boolean connectorBusy;
    private boolean inboxPollBusy;
    private long inboxPollTick;

    synchronized void start(Object server) {
        this.server = server;
        connectorBusy = false;
        inboxPollBusy = false;
        inboxPollTick = 0L;
    }

    synchronized boolean stop(Object server) {
        if (this.server != server) return false;
        this.server = null;
        connectorBusy = false;
        inboxPollBusy = false;
        return true;
    }

    synchronized boolean current(Object server) {
        return this.server == server;
    }

    synchronized boolean beginConnector(Object server) {
        if (this.server != server || connectorBusy) return false;
        connectorBusy = true;
        return true;
    }

    synchronized boolean endConnector(Object server) {
        if (this.server != server) return false;
        connectorBusy = false;
        return true;
    }

    synchronized boolean beginInboxPoll(Object server) {
        if (this.server != server) return false;
        inboxPollTick++;
        if (inboxPollTick % 20L != 0L || connectorBusy || inboxPollBusy)
            return false;
        inboxPollBusy = true;
        return true;
    }

    synchronized boolean endInboxPoll(Object server) {
        if (this.server != server) return false;
        inboxPollBusy = false;
        return true;
    }
}
