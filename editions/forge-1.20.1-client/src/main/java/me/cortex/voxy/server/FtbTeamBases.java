package me.cortex.voxy.server;

import dev.ftb.mods.ftbchunks.api.ClaimedChunkManager;
import dev.ftb.mods.ftbchunks.api.FTBChunksAPI;
import dev.ftb.mods.ftbchunks.api.event.ClaimedChunkEvent;
import dev.ftb.mods.ftbteams.api.FTBTeamsAPI;
import dev.ftb.mods.ftbteams.api.Team;
import dev.ftb.mods.ftbteams.api.TeamManager;
import dev.ftb.mods.ftbteams.api.event.PlayerChangedTeamEvent;
import dev.ftb.mods.ftbteams.api.event.PlayerLoggedInAfterTeamEvent;
import dev.ftb.mods.ftbteams.api.event.TeamCreatedEvent;
import dev.ftb.mods.ftbteams.api.event.TeamEvent;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;

import java.nio.file.Path;
import java.time.Instant;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Executor;
import java.util.function.Consumer;

/** All optional FTB API references stay behind ServerLodService's mod check. */
final class FtbTeamBases implements AutoCloseable {
    private final MinecraftServer server;
    private final ClaimedChunkManager chunks;
    private final TeamManager teams;
    private final TeamBaseTracker tracker;

    private final ClaimedChunkEvent.After forceLoadChanged = (source, chunk) -> this.changed(chunk.getTeamData().getTeam());
    private final Consumer<TeamCreatedEvent> created = event -> this.changed(event.getTeam());
    private final Consumer<TeamEvent> deleted = event -> this.changed(event.getTeam());
    private final Consumer<PlayerLoggedInAfterTeamEvent> loggedIn = event -> this.changed(event.getTeam());
    private final Consumer<PlayerChangedTeamEvent> membershipChanged = event -> {
        event.getPreviousTeam().ifPresent(this::changed);
        this.changed(event.getTeam());
    };

    FtbTeamBases(MinecraftServer server, Path file, Executor worker) {
        this.server = server;
        this.chunks = FTBChunksAPI.api().getManager();
        this.teams = FTBTeamsAPI.api().getManager();
        var activity = this.teams.getTeams().stream().map(team -> new TeamBaseTracker.Activity(team.getId(),
                this.chunks.getOrCreateData(team).getLastLoginTime(), !team.getOnlineMembers().isEmpty())).toList();
        this.tracker = new TeamBaseTracker(file, worker, this::snapshot, activity, Instant.now());

        // Unclaiming a force-loaded chunk and force-load expiry both go through unload().
        ClaimedChunkEvent.AFTER_LOAD.register(this.forceLoadChanged);
        ClaimedChunkEvent.AFTER_UNLOAD.register(this.forceLoadChanged);
        TeamEvent.CREATED.register(this.created);
        TeamEvent.DELETED.register(this.deleted);
        TeamEvent.PLAYER_LOGGED_IN.register(this.loggedIn);
        TeamEvent.PLAYER_CHANGED.register(this.membershipChanged);
    }

    private Optional<List<TeamBaseCenter>> snapshot(UUID id) {
        return this.teams.getTeamByID(id).map(team -> this.chunks.getOrCreateData(team).getForceLoadedChunks().stream()
                .map(chunk -> {
                    var position = chunk.getPos();
                    return new TeamBaseCenter(position.dimension().location().toString(), position.x(), position.z());
                }).toList());
    }

    private void changed(Team team) {
        if (this.server.isSameThread()) {
            this.tracker.markDirty(team.getId(), !team.getOnlineMembers().isEmpty());
        } else {
            this.server.execute(() -> {
                if (ServerLodService.forServer(this.server) != null) this.changed(team);
            });
        }
    }

    void onLogout(ServerPlayer player) {
        this.teams.getTeamForPlayer(player).ifPresent(team -> this.tracker.markDirty(team.getId(),
                team.getOnlineMembers().stream().anyMatch(member -> !member.getUUID().equals(player.getUUID()))));
    }

    void tick(long now) {
        this.tracker.tick(now);
    }

    Set<UUID> teamsOf(List<ServerPlayer> players) {
        var ids = new HashSet<UUID>();
        for (var player : players) this.teams.getTeamForPlayer(player).ifPresent(team -> ids.add(team.getId()));
        return ids;
    }

    List<TeamBaseTracker.Base> cleanBases() {
        return this.tracker.cleanBases();
    }

    @Override
    public void close() {
        ClaimedChunkEvent.AFTER_LOAD.unregister(this.forceLoadChanged);
        ClaimedChunkEvent.AFTER_UNLOAD.unregister(this.forceLoadChanged);
        TeamEvent.CREATED.unregister(this.created);
        TeamEvent.DELETED.unregister(this.deleted);
        TeamEvent.PLAYER_LOGGED_IN.unregister(this.loggedIn);
        TeamEvent.PLAYER_CHANGED.unregister(this.membershipChanged);
        this.tracker.close();
    }
}
