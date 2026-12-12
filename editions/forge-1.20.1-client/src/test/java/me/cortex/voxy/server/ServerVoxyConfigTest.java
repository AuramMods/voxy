package me.cortex.voxy.server;

import com.electronwill.nightconfig.toml.TomlFormat;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ServerVoxyConfigTest {
    @Test
    void existingOnlineLimitSurvivesAddingTheIdleDefault() {
        var config = TomlFormat.instance().createParser().parse("chunkJobs = 7");
        ServerVoxyConfig.SPEC.correct(config);

        assertEquals(7, config.getInt("chunkJobs"));
        assertEquals(4, config.getInt("idleChunkJobs"));
        assertEquals(8, config.getInt("premeshJobs"));
        assertTrue(config.<Boolean>get("layeredPriority"));
    }

    @Test
    void keepsLayeredPriorityDisabledIfConfigured() {
        var config = TomlFormat.instance().createParser().parse("layeredPriority = false");
        ServerVoxyConfig.SPEC.correct(config);
        assertFalse(config.<Boolean>get("layeredPriority"));
    }

    @Test
    void addsOptionalChunkyAndOptInSingleplayerIdleSettingsToExistingConfigs() {
        var config = TomlFormat.newConfig();
        ServerVoxyConfig.SPEC.correct(config);
        var server = new ServerVoxyConfig(config);

        assertTrue(server.get(ServerVoxyConfig.USE_CHUNKY));
        assertFalse(server.get(ServerVoxyConfig.SINGLEPLAYER_IDLE_GENERATION));

        var snapshot = server.snapshot();
        snapshot.set("useChunky", false);
        snapshot.set("singleplayerIdleGeneration", true);
        server.apply(snapshot);
        assertFalse(server.get(ServerVoxyConfig.USE_CHUNKY));
        assertTrue(server.get(ServerVoxyConfig.SINGLEPLAYER_IDLE_GENERATION));
    }

    @Test
    void keepsTheWorldConfigWhenClientLoadingReplacesTheForgeSpec() {
        var format = TomlFormat.instance();
        var template = format.createParser().parse("""
                distantGeneration = false
                radiusChunks = 12
                chunkJobs = 2
                idleChunkJobs = 6
                spawnDimensions = ["future:world", "minecraft:overworld"]
                spawnAnchors = ["future:world=-64,32"]
                """);
        ServerVoxyConfig.SPEC.correct(template);
        var worldConfig = format.createParser().parse(format.createWriter().writeToString(template));
        assertTrue(ServerVoxyConfig.SPEC.isCorrect(worldConfig));

        var server = new ServerVoxyConfig(worldConfig);
        var clientDefaults = TomlFormat.newConfig();
        ServerVoxyConfig.SPEC.correct(clientDefaults);
        ServerVoxyConfig.SPEC.setConfig(clientDefaults);
        try {
            assertEquals(2, server.chunkJobs(true));
            assertEquals(6, server.chunkJobs(false));
            var snapshot = server.snapshot();
            assertEquals(List.of("future:world", "minecraft:overworld"), snapshot.get("spawnDimensions"));
            assertEquals(List.of("future:world=-64,32"), snapshot.get("spawnAnchors"));
            snapshot.set("chunkJobs", 12);
            snapshot.set("premeshJobs", 16);
            server.apply(snapshot);
            assertEquals(12, worldConfig.getInt("chunkJobs"));
            assertEquals(16, server.get(ServerVoxyConfig.PREMESH_JOBS));
            assertEquals(4, clientDefaults.getInt("chunkJobs"));
            assertEquals(8, clientDefaults.getInt("premeshJobs"));
        } finally {
            ServerVoxyConfig.SPEC.setConfig(null);
        }
    }
}
