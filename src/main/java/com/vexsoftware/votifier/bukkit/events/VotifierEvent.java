package com.vexsoftware.votifier.bukkit.events;

import org.bukkit.event.HandlerList;
import org.jetbrains.annotations.NotNull;

/**
 * Compatibility alias for the NuVotifier Bukkit event under the older
 * {@code bukkit.events} package name used by some listener plugins.
 * ZenVotifier fires this alongside
 * {@link com.vexsoftware.votifier.model.VotifierEvent} for every vote.
 */
public class VotifierEvent extends com.vexsoftware.votifier.model.VotifierEvent {

    private static final HandlerList HANDLERS = new HandlerList();

    public VotifierEvent(com.vexsoftware.votifier.model.Vote vote) {
        super(vote);
    }

    public VotifierEvent(com.vexsoftware.votifier.model.Vote vote, boolean async) {
        super(vote, async);
    }

    @Override
    public @NotNull HandlerList getHandlers() {
        return HANDLERS;
    }

    public static @NotNull HandlerList getHandlerList() {
        return HANDLERS;
    }
}
