package me.cortex.voxy.server;

import com.electronwill.nightconfig.toml.TomlFormat;
import org.junit.jupiter.api.Test;

import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;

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
    void generatesPackDefaultsAndPreservesExistingSettings(@TempDir Path directory) throws Exception {
        ServerVoxyConfig.installDefaults(directory);
        var path = directory.resolve(ServerVoxyConfig.FILE_NAME);
        var generated = TomlFormat.instance().createParser().parse(Files.readString(path));
        var defaults = TomlFormat.newConfig();
        ServerVoxyConfig.SPEC.correct(defaults);
        assertEquals(defaults.valueMap(), generated.valueMap());
        Files.writeString(path, "chunkJobs = 7");
        ServerVoxyConfig.installDefaults(directory);
        assertEquals("chunkJobs = 7", Files.readString(path));
    }
}
