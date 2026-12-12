package me.cortex.voxy.server;

import com.google.gson.JsonParser;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.HashMap;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class TeamBaseTrackerTest {
    private static final Instant BOOT = Instant.parse("2026-03-31T12:00:00Z");
    private static final long SECOND = TimeUnit.SECONDS.toNanos(1);
    private static final TeamBaseCenter WEST = new TeamBaseCenter("minecraft:overworld", -32, -1);
    private static final TeamBaseCenter EAST = new TeamBaseCenter("minecraft:overworld", 10, 0);
    @TempDir Path directory;

    @Test
    void selectsAcrossDimensionsWithFloorDivisionAndStableTies() {
        var nether = new TeamBaseCenter("minecraft:the_nether", -32, -1);
        var anotherNether = new TeamBaseCenter("minecraft:the_nether", -31, -2);
        var anotherWest = new TeamBaseCenter("minecraft:overworld", -31, -2);
        var fartherWest = new TeamBaseCenter("minecraft:overworld", -33, -1);
        var fartherNorth = new TeamBaseCenter("minecraft:the_end", -32, -33);
        assertEquals(WEST, TeamBaseCenter.select(List.of(nether, EAST, anotherWest, fartherWest, WEST, anotherNether)));
        assertEquals(fartherNorth, TeamBaseCenter.select(List.of(WEST, fartherNorth)));
        assertEquals(fartherWest, TeamBaseCenter.select(List.of(WEST, fartherWest)));
        assertEquals(nether, TeamBaseCenter.select(List.of(fartherWest, WEST, nether, anotherNether)));
        assertNull(TeamBaseCenter.select(List.of()));
    }

    @Test
    void rebuildsRecentTeamsDefersAndDiscardsSupersededWorkerResults() throws Exception {
        var file = this.directory.resolve("team-bases.json");
        Files.writeString(file, "{\"oldBoot\":true}");
        var recent = UUID.randomUUID();
        var expired = UUID.randomUUID();
        var events = new ArrayDeque<Runnable>();
        var claims = new HashMap<UUID, List<TeamBaseCenter>>();
        claims.put(recent, List.of(WEST));
        var sampled = new ArrayDeque<UUID>();
        var tracker = new TeamBaseTracker(file, events::add, id -> {
            sampled.add(id);
            return Optional.ofNullable(claims.get(id));
        }, List.of(
                new TeamBaseTracker.Activity(recent, Instant.parse("2026-02-28T12:00:01Z").toEpochMilli(), false),
                new TeamBaseTracker.Activity(expired, Instant.parse("2026-02-28T12:00:00Z").toEpochMilli(), true)
        ), BOOT);
        drain(events);
        var initial = JsonParser.parseString(Files.readString(file)).getAsJsonObject();
        assertFalse(initial.has("oldBoot"));
        assertFalse(initial.has(expired.toString()));
        assertTrue(initial.getAsJsonObject(recent.toString()).get("dirty").getAsBoolean());

        tracker.tick(0);
        assertEquals(List.of(recent), List.copyOf(sampled));
        tracker.markDirty(recent, true);
        claims.put(recent, List.of(EAST));
        drain(events);
        tracker.tick(SECOND - 1);
        assertTrue(tracker.cleanBases().isEmpty());
        assertEquals(1, sampled.size());
        tracker.tick(SECOND);
        drain(events);
        tracker.tick(SECOND);
        assertEquals(List.of(new TeamBaseTracker.Base(recent, EAST, true)), tracker.cleanBases());

        tracker.markDirty(recent, false);
        claims.put(recent, List.of());
        tracker.tick(2 * SECOND);
        drain(events);
        tracker.tick(2 * SECOND);
        assertTrue(tracker.cleanBases().isEmpty());
        drain(events);
        var clean = JsonParser.parseString(Files.readString(file)).getAsJsonObject().getAsJsonObject(recent.toString());
        assertFalse(clean.get("dirty").getAsBoolean());
        assertFalse(clean.get("anyMemberOnline").getAsBoolean());
        assertFalse(clean.has("center"));

        tracker.tick(3 * SECOND);
        tracker.markDirty(recent, false);
        claims.remove(recent);
        tracker.tick(12 * SECOND);
        assertEquals(3, sampled.size());
        tracker.tick(13 * SECOND);
        drain(events);
        tracker.close();
        drain(events);
        assertFalse(JsonParser.parseString(Files.readString(file)).getAsJsonObject().has(recent.toString()));
    }

    private static void drain(ArrayDeque<Runnable> queue) {
        while (!queue.isEmpty()) queue.remove().run();
    }
}
