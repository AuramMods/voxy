package me.cortex.voxy.server;

import com.electronwill.nightconfig.toml.TomlFormat;
import org.junit.jupiter.api.Test;

import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ServerVoxyConfigTest {
    @Test
    void existingOnlineLimitSurvivesAddingTheIdleDefault() {
        var config = TomlFormat.instance().createParser().parse("chunkJobs = 7");
        ServerVoxyConfig.SPEC.correct(config);

        assertEquals(7, config.getInt("chunkJobs"));
        assertEquals(16, config.getInt("idleChunkJobs"));
        assertEquals(16, config.getInt("premeshJobs"));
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
    void generatedForgeDefaultsMatchTheAuramPreset() throws Exception {
        var defaults = TomlFormat.newConfig();
        ServerVoxyConfig.SPEC.correct(defaults);
        try (var reader = new InputStreamReader(getClass().getResourceAsStream("/voxy-server.toml"), StandardCharsets.UTF_8)) {
            var expected = TomlFormat.instance().createParser().parse(reader);
            assertEquals(expected.valueMap(), defaults.valueMap());
        }
    }
}
