package com.vexsoftware.votifier.model;

import org.bukkit.event.Event;
import org.bukkit.event.HandlerList;
import org.jetbrains.annotations.NotNull;

/**
 * NuVotifier-compatible Bukkit vote event, fired by ZenVotifier for every
 * verified vote so existing NuVotifier listener plugins work unchanged.
 * API-compatible reimplementation of NuVotifier's event class.
 */
public class VotifierEvent extends Event {

    private static final HandlerList HANDLERS = new HandlerList();

    private final Vote vote;

    public VotifierEvent(Vote vote) {
        this.vote = vote;
    }

    public VotifierEvent(Vote vote, boolean async) {
        super(async);
        this.vote = vote;
    }

    public Vote getVote() {
        return vote;
    }

    @Override
    public @NotNull HandlerList getHandlers() {
        return HANDLERS;
    }

    public static @NotNull HandlerList getHandlerList() {
        return HANDLERS;
    }
}
