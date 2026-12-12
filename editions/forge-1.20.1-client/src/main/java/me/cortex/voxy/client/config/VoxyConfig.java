package me.cortex.voxy.client.config;

import com.google.gson.FieldNamingPolicy;
import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonParseException;
import me.cortex.voxy.client.core.SSAO;
import me.cortex.voxy.common.Logger;
import me.cortex.voxy.common.util.cpu.CpuLayout;
import me.cortex.voxy.commonImpl.VoxyCommon;
import net.minecraft.resources.ResourceLocation;

import java.io.FileReader;
import java.io.IOException;
import java.lang.reflect.Modifier;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.List;
import java.util.Locale;
//? if 1.20.1
import me.jellysquid.mods.sodium.client.gui.options.storage.OptionStorage;

/** 1.20.1 Forge 的客户端配置；字段名保持旧 JSON 格式以兼容已有存档。 */
public class VoxyConfig
//? if 1.20.1
    implements OptionStorage<VoxyConfig>
{
    public enum LeafLodMode {
        FAST,
        BALANCED,
        QUALITY
    }

    public static final float MIN_SUBDIVISION_SIZE = 28.0f;
    public static final float MAX_SUBDIVISION_SIZE = 1024.0f;
    public static final int DEFAULT_RENDER_QUALITY_LEVEL = 3;
    public static final int MAX_SHADER_SHADOW_DISTANCE = 1024;
    public static final int MAX_MESH_JOBS_PER_SECOND = 500;
    public static final int MAX_MESH_WARMUP_SECONDS = 60;
    public static final int MAX_RENDER_PRESSURE = 4;
    private static final int DEFAULT_RENDER_PRESSURE = 2;
    private static final float[] RENDER_QUALITY_SIZES = {1024, 768, 512, 256, 123, 64, 28};
    private static final Gson GSON = new GsonBuilder()
            .setFieldNamingPolicy(FieldNamingPolicy.LOWER_CASE_WITH_UNDERSCORES)
            .setPrettyPrinting()
            .excludeFieldsWithModifiers(Modifier.PRIVATE, Modifier.STATIC, Modifier.TRANSIENT)
            .create();

    public static VoxyConfig CONFIG = loadOrCreate();

    public boolean enabled = true;
    public boolean enableRendering = true;
    volatile DimensionBlacklist renderingDimensionBlacklist = new DimensionBlacklist(List.of("nomadictents:*"));
    public boolean ingestEnabled = true;
    public float sectionRenderDistance = 8;
    public int shaderShadowDistance = 0;
    public int serviceThreads = (int) Math.max(CpuLayout.getCoreCount()/1.5, 1);
    public float subDivisionSize = RENDER_QUALITY_SIZES[DEFAULT_RENDER_QUALITY_LEVEL];
    public int skyFogDistance = 96;
    public float fogIntensity = 1.0f;
    public float fogDensity = 0.0f;
    public boolean adaptCloudDistance = true;
    public int cloudDistance = 0;
    public boolean dontUseSodiumBuilderThreads = false;
    public int renderPressure = DEFAULT_RENDER_PRESSURE;
    public int uncappedRenderPressure = MAX_RENDER_PRESSURE;
    public int meshJobsPerSecond = 50;
    public int meshWarmupSeconds = 10;
    public String leafLodMode = "balanced";
    public int earthCurveRatio = 0;
    public int fogDistancePercent = 100;
    public int biomeBlendRadius = 2;
    public String biomeBlendScope = "water";
    public boolean showJoinMessage = true;
    public boolean upgradeCleanupNoticeShown = false;
    public boolean distantBeacons = true;
    public int distantBeaconMaxChunks = 0;
    public boolean distantContraptions = true;
    public int distantContraptionMaxChunks = 0;
    public boolean distantTrains = true;
    public int distantTrainMaxChunks = 0;
    public boolean distantTracks = true;
    public int distantTrackMaxChunks = 0;
    public boolean distantKinetics = true;
    public int distantKineticMaxChunks = 0;

    public String ssaoMode;

    public boolean useEnvironmentalFog = true;

    public int getRenderPressureLevel() {
        return pressureOrDefault(this.renderPressure, DEFAULT_RENDER_PRESSURE);
    }

    public int getUncappedRenderPressureLevel() {
        return pressureOrDefault(this.uncappedRenderPressure, MAX_RENDER_PRESSURE);
    }

    public int getRenderPressureLevel(boolean uncapped) {
        return uncapped ? this.getUncappedRenderPressureLevel() : this.getRenderPressureLevel();
    }

    private static int pressureOrDefault(int pressure, int defaultPressure) {
        return pressure >= 0 && pressure <= MAX_RENDER_PRESSURE ? pressure : defaultPressure;
    }

    /** 将旧版细分值映射到设置页使用的七档渲染精度。 */
    public int getRenderQualityLevel() {
        if (!Float.isFinite(this.subDivisionSize) || this.subDivisionSize <= 0) {
            return DEFAULT_RENDER_QUALITY_LEVEL;
        }
        int closest = 0;
        double distance = Double.POSITIVE_INFINITY;
        for (int i = 0; i < RENDER_QUALITY_SIZES.length; i++) {
            double candidate = Math.abs(Math.log(this.subDivisionSize / RENDER_QUALITY_SIZES[i]));
            if (candidate < distance) {
                closest = i;
                distance = candidate;
            }
        }
        return closest;
    }

    /** 将设置页档位转换回兼容旧配置格式的细分值。 */
    public void setRenderQualityLevel(int level) {
        this.subDivisionSize = RENDER_QUALITY_SIZES[clamp(level, 0, RENDER_QUALITY_SIZES.length - 1)];
    }

    public LeafLodMode getLeafLodMode() {
        if (this.leafLodMode == null) return LeafLodMode.BALANCED;
        try {
            return LeafLodMode.valueOf(this.leafLodMode.toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException ignored) {
            return LeafLodMode.BALANCED;
        }
    }

    public void setLeafLodMode(LeafLodMode mode) {
        this.leafLodMode = mode.name().toLowerCase(Locale.ROOT);
    }

    public SSAO.SSAOMode getSSAOMode() {
        if (this.ssaoMode == null) return SSAO.SSAOMode.AUTO;
        try {
            return SSAO.SSAOMode.valueOf(this.ssaoMode.toUpperCase(Locale.ROOT));
        } catch (Exception e) { return SSAO.SSAOMode.AUTO; }
    }

    public void setSSAOMode(SSAO.SSAOMode mode) {
        this.ssaoMode = mode.name().toLowerCase(Locale.ROOT);
    }

    private static VoxyConfig loadOrCreate() {
        if (VoxyCommon.isAvailable()) {
            var path = getConfigPath();
            if (Files.exists(path)) {
                try (FileReader reader = new FileReader(path.toFile())) {
                    var conf = GSON.fromJson(reader, VoxyConfig.class);
                    if (conf != null) {
                        conf.sanitize();
                        return conf;
                    } else {
                        Logger.error("Failed to load voxy config, resetting");
                    }
                } catch (IOException | JsonParseException e) {
                    Logger.error("Could not parse config", e);
                    try {
                        Files.copy(path, path.resolveSibling(path.getFileName() + ".invalid"),
                                StandardCopyOption.REPLACE_EXISTING);
                    } catch (IOException backupFailure) {
                        Logger.error("Could not back up invalid config", backupFailure);
                    }
                }
            }
            Logger.info("Config doesnt exist, creating new");
            var config = new VoxyConfig();
            config.save();
            return config;
        } else {
            var config = new VoxyConfig();
            config.enabled = false;
            config.enableRendering = false;
            return config;
        }
    }

    public void save() {
        if (!VoxyCommon.isAvailable()) {
            Logger.info("Not saving config since voxy is unavalible");
            return;
        }

        this.sanitize();
        Path path = getConfigPath();
        Path temporary = path.resolveSibling(path.getFileName() + ".tmp");
        try {
            Files.createDirectories(path.getParent());
            Files.writeString(temporary, GSON.toJson(this));
            Files.move(temporary, path, StandardCopyOption.REPLACE_EXISTING);
        } catch (IOException e) {
            Logger.error("Failed to write config file", e);
            try { Files.deleteIfExists(temporary); } catch (IOException ignored) {}
        }
    }

    public void sanitize() {
        this.sectionRenderDistance = clamp(this.sectionRenderDistance, 0.625f, 64.0f);
        this.renderPressure = this.getRenderPressureLevel();
        this.uncappedRenderPressure = this.getUncappedRenderPressureLevel();
        this.meshJobsPerSecond = clamp(this.meshJobsPerSecond, 0, MAX_MESH_JOBS_PER_SECOND);
        this.meshWarmupSeconds = clamp(this.meshWarmupSeconds, 0, MAX_MESH_WARMUP_SECONDS);
        this.shaderShadowDistance = clamp(this.shaderShadowDistance, 0, MAX_SHADER_SHADOW_DISTANCE);
        this.subDivisionSize = clamp(this.subDivisionSize, MIN_SUBDIVISION_SIZE, MAX_SUBDIVISION_SIZE);
        this.skyFogDistance = clamp(this.skyFogDistance, 0, 1024);
        this.fogIntensity = clamp(this.fogIntensity, 0.0f, 1.0f);
        this.fogDensity = clamp(this.fogDensity, 0.0f, 1.0f);
        this.fogDistancePercent = clamp(this.fogDistancePercent, 5, 200);
        this.biomeBlendRadius = clamp(this.biomeBlendRadius, 0, 7);
        this.distantBeaconMaxChunks = clamp(this.distantBeaconMaxChunks, 0, 512);
        this.distantContraptionMaxChunks = clamp(this.distantContraptionMaxChunks, 0, 512);
        this.distantTrainMaxChunks = clamp(this.distantTrainMaxChunks, 0, 512);
        this.distantTrackMaxChunks = clamp(this.distantTrackMaxChunks, 0, 512);
        this.distantKineticMaxChunks = clamp(this.distantKineticMaxChunks, 0, 512);
        if (!"water".equals(this.biomeBlendScope) && !"water_grass".equals(this.biomeBlendScope)) {
            this.biomeBlendScope = "water";
        }
        this.setLeafLodMode(this.getLeafLodMode());
    }

    public int getLodRenderDistanceBlocks() {
        return clamp(Math.round(this.sectionRenderDistance * 32.0f * 16.0f), 64, 32768);
    }

    private static int clamp(int value, int min, int max) { return Math.max(min, Math.min(max, value)); }
    private static float clamp(float value, float min, float max) { return Math.max(min, Math.min(max, value)); }

    private static Path getConfigPath() {
        return VoxyCommon.getPlatformUtil().getConfigDir().resolve("voxy-config.json");
    }

    //? if 1.20.1 {
    @Override
    public VoxyConfig getData() {
        return this;
    }
    //? }

    public boolean isRenderingEnabled() {
        return VoxyCommon.isAvailable() && this.enabled && this.enableRendering;
    }

    public boolean isRenderingEnabled(ResourceLocation dimension) {
        return isRenderingEnabled() && !isRenderingBlacklisted(dimension);
    }

    public void setRenderingDimensionBlacklist(List<String> entries) {
        this.renderingDimensionBlacklist = entries == null ? null : new DimensionBlacklist(entries);
    }

    boolean isRenderingBlacklisted(ResourceLocation dimension) {
        DimensionBlacklist rules = this.renderingDimensionBlacklist;
        return rules != null && rules.contains(dimension);
    }
}
