package me.cortex.voxy.server;

import com.google.gson.Gson;
import me.cortex.voxy.common.Logger;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;

/** Tick-thread queue and world-local snapshot of the current team's generation points. */
final class TeamBaseTracker {
    private static final long UPDATE_INTERVAL = TimeUnit.SECONDS.toNanos(1);
    private static final long EMPTY_INTERVAL = TimeUnit.SECONDS.toNanos(10);
    private static final Gson JSON = new Gson();

    record Entry(TeamBaseCenter center, boolean anyMemberOnline, boolean dirty) {}
    record Base(UUID teamId, TeamBaseCenter center, boolean anyMemberOnline) {}
    record Activity(UUID teamId, long lastLoginMillis, boolean anyMemberOnline) {}
    private record State(Entry entry, long revision) {}
    private record Refresh(UUID teamId, long revision, CompletableFuture<TeamBaseCenter> center) {}

    private final Path file;
    private final Executor worker;
    private final Function<UUID, Optional<List<TeamBaseCenter>>> snapshot;
    private final Map<UUID, State> teams = new LinkedHashMap<>();
    private final LinkedHashSet<UUID> pending = new LinkedHashSet<>();
    private List<Base> cleanBases;
    private Refresh refresh;
    private long checkAt;
    private long revision;
    private long pendingSave;
    private CompletableFuture<Boolean> save;
    // Guarded by the file writer. A shutdown snapshot can overtake a queued periodic save.
    private long written;

    TeamBaseTracker(Path file, Executor worker, Function<UUID, Optional<List<TeamBaseCenter>>> snapshot,
                    List<Activity> activity, Instant now) {
        this.file = file;
        this.worker = worker;
        this.snapshot = snapshot;
        long cutoff = now.atOffset(ZoneOffset.UTC).minusMonths(1).toInstant().toEpochMilli();
        for (var team : activity) {
            if (team.lastLoginMillis() > cutoff) this.markDirty(team.teamId(), team.anyMemberOnline());
        }
        // Replace any previous boot's mapping even if no teams qualify.
        this.changed();
        this.saveIfNeeded(false);
    }

    void markDirty(UUID id, boolean anyMemberOnline) {
        var old = this.teams.get(id);
        var entry = new Entry(old == null ? null : old.entry().center(), anyMemberOnline, true);
        this.teams.put(id, new State(entry, this.changed()));
        this.pending.add(id);
    }

    void tick(long now) {
        if (this.refresh != null && this.refresh.center().isDone()) {
            var completed = this.refresh;
            this.refresh = null;
            var old = this.teams.get(completed.teamId());
            if (old != null && old.revision() == completed.revision()) {
                try {
                    var entry = new Entry(completed.center().join(), old.entry().anyMemberOnline(), false);
                    this.teams.put(completed.teamId(), new State(entry, this.changed()));
                } catch (RuntimeException failure) {
                    this.pending.add(completed.teamId());
                    Logger.warn("Could not refresh a Voxy FTB team base", failure);
                }
            }
        }
        if (this.refresh == null && now - this.checkAt >= 0) {
            var next = this.pending.iterator();
            if (next.hasNext()) {
                UUID id = next.next();
                next.remove();
                this.checkAt = now + UPDATE_INTERVAL;
                this.updateTeamSpawn(id);
            } else {
                this.checkAt = now + EMPTY_INTERVAL;
            }
        }
        this.saveIfNeeded(false);
    }

    private void updateTeamSpawn(UUID id) {
        var old = this.teams.get(id);
        var claims = this.snapshot.apply(id);
        if (claims.isEmpty()) {
            this.teams.remove(id);
            this.changed();
            return;
        }
        var positions = claims.get();
        this.refresh = new Refresh(id, old.revision(),
                CompletableFuture.supplyAsync(() -> TeamBaseCenter.select(positions), this.worker));
    }

    List<Base> cleanBases() {
        if (this.cleanBases == null) {
            var bases = new ArrayList<Base>();
            this.teams.forEach((id, state) -> {
                var entry = state.entry();
                if (!entry.dirty() && entry.center() != null) {
                    bases.add(new Base(id, entry.center(), entry.anyMemberOnline()));
                }
            });
            bases.sort(Comparator.comparing(Base::teamId));
            this.cleanBases = List.copyOf(bases);
        }
        return this.cleanBases;
    }

    void close() {
        this.refresh = null;
        this.saveIfNeeded(true);
    }

    private long changed() {
        this.cleanBases = null;
        return ++this.revision;
    }

    private void saveIfNeeded(boolean closing) {
        if (this.save != null && this.save.isDone()) {
            if (!this.save.join()) this.pendingSave = 0;
            this.save = null;
        }
        if (this.revision == this.pendingSave || (!closing && this.save != null)) return;
        var entries = new LinkedHashMap<UUID, Entry>();
        this.teams.forEach((id, state) -> entries.put(id, state.entry()));
        long version = this.revision;
        this.pendingSave = version;
        this.save = CompletableFuture.supplyAsync(() -> this.write(version, entries), this.worker);
    }

    private synchronized boolean write(long revision, Map<UUID, Entry> entries) {
        if (revision <= this.written) return true;
        try {
            var temporary = Files.createTempFile(this.file.getParent(), "team-bases-", ".json");
            try {
                try (var output = Files.newBufferedWriter(temporary)) {
                    JSON.toJson(entries, output);
                }
                Files.move(temporary, this.file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
                this.written = revision;
                return true;
            } finally {
                Files.deleteIfExists(temporary);
            }
        } catch (IOException | RuntimeException failure) {
            Logger.warn("Could not save Voxy FTB team bases to " + this.file, failure);
            return false;
        }
    }
}
