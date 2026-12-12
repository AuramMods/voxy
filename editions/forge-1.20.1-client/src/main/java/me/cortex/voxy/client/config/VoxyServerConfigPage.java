package me.cortex.voxy.client.config;

import com.electronwill.nightconfig.core.CommentedConfig;
import com.google.common.collect.ImmutableList;
import me.cortex.voxy.server.ServerVoxyConfig;
import me.jellysquid.mods.sodium.client.gui.options.Option;
import me.jellysquid.mods.sodium.client.gui.options.OptionGroup;
import me.jellysquid.mods.sodium.client.gui.options.OptionImpl;
import me.jellysquid.mods.sodium.client.gui.options.OptionPage;
import me.jellysquid.mods.sodium.client.gui.options.control.SliderControl;
import me.jellysquid.mods.sodium.client.gui.options.control.TickBoxControl;
import me.jellysquid.mods.sodium.client.gui.options.storage.OptionStorage;
import net.minecraft.network.chat.Component;
import net.minecraftforge.common.ForgeConfigSpec.ConfigValue;
import net.minecraftforge.fml.ModList;

import java.util.List;
import java.util.function.IntFunction;
import java.util.function.Predicate;

final class VoxyServerConfigPage implements OptionStorage<CommentedConfig> {
    private static final String KEY = "voxy.config.server";
    private final ServerVoxyConfig config = ServerVoxyConfig.instance();
    private final CommentedConfig settings = this.config.snapshot();

    static OptionPage create() {
        var storage = new VoxyServerConfigPage();
        var generation = OptionGroup.createBuilder()
                .add(storage.checkbox("generation", ServerVoxyConfig.GENERATE))
                .add(storage.slider("radius", ServerVoxyConfig.RADIUS, ServerVoxyConfig.MAX_RADIUS))
                .add(storage.checkbox("layeredPriority", ServerVoxyConfig.LAYERED_PRIORITY))
                .add(storage.slider("onlineJobs", ServerVoxyConfig.ONLINE_CHUNK_JOBS, ServerVoxyConfig.MAX_CHUNK_JOBS))
                .add(storage.slider("idleJobs", ServerVoxyConfig.IDLE_CHUNK_JOBS, ServerVoxyConfig.MAX_CHUNK_JOBS))
                .add(storage.slider("premeshJobs", ServerVoxyConfig.PREMESH_JOBS, ServerVoxyConfig.MAX_CHUNK_JOBS));
        if (ModList.get().isLoaded("chunky")) {
            generation.add(storage.checkbox("useChunky", ServerVoxyConfig.USE_CHUNKY));
        }
        generation.add(storage.checkbox("singleplayerIdle", ServerVoxyConfig.SINGLEPLAYER_IDLE_GENERATION));
        var spawn = OptionGroup.createBuilder()
                .add(storage.list("dimensions", ServerVoxyConfig.SPAWN_DIMENSIONS, ServerVoxyConfig::isDimensionId))
                .add(storage.list("anchors", ServerVoxyConfig.SPAWN_ANCHORS, ServerVoxyConfig::isSpawnAnchor))
                .build();
        IntFunction<Component> bandwidth = value -> Component.literal(value + " KiB/s");
        var streaming = OptionGroup.createBuilder()
                .add(storage.slider("playerStreamRate", ServerVoxyConfig.PLAYER_STREAM_RATE,
                        ServerVoxyConfig.MAX_STREAM_KIB_PER_SECOND, bandwidth))
                .add(storage.slider("serverStreamRate", ServerVoxyConfig.SERVER_STREAM_RATE,
                        ServerVoxyConfig.MAX_STREAM_KIB_PER_SECOND, bandwidth))
                .build();
        return new OptionPage(Component.translatable(KEY), ImmutableList.of(generation.build(), spawn, streaming));
    }

    private Option<Boolean> checkbox(String key, ConfigValue<Boolean> setting) {
        return OptionImpl.createBuilder(boolean.class, this)
                .setName(Component.translatable(KEY + "." + key))
                .setTooltip(Component.translatable(KEY + "." + key + ".tooltip"))
                .setControl(TickBoxControl::new)
                .setBinding((config, value) -> config.set(setting.getPath(), value),
                        config -> config.get(setting.getPath()))
                .build();
    }

    private Option<Integer> slider(String key, ConfigValue<Integer> setting, int max) {
        return this.slider(key, setting, max, value -> Component.literal(Integer.toString(value)));
    }

    private Option<Integer> slider(String key, ConfigValue<Integer> setting, int max, IntFunction<Component> formatter) {
        return OptionImpl.createBuilder(int.class, this)
                .setName(Component.translatable(KEY + "." + key))
                .setTooltip(Component.translatable(KEY + "." + key + ".tooltip"))
                .setControl(option -> new SliderControl(option, 1, max, 1,
                        formatter::apply))
                .setBinding((config, value) -> config.set(setting.getPath(), value),
                        config -> config.get(setting.getPath()))
                .build();
    }

    private Option<String> list(String key, ConfigValue<List<? extends String>> setting, Predicate<String> validator) {
        String translation = KEY + "." + key;
        return OptionImpl.createBuilder(String.class, this)
                .setName(Component.translatable(translation))
                .setTooltip(Component.translatable(translation + ".tooltip"))
                .setControl(option -> new ServerOptionListControl(option, validator))
                .setBinding((config, value) -> config.set(setting.getPath(), ServerOptionListControl.entries(value)),
                        config -> String.join("\n", config.<List<String>>get(setting.getPath())))
                .build();
    }

    @Override
    public CommentedConfig getData() {
        return this.settings;
    }

    @Override
    public void save() {
        this.config.apply(this.settings);
    }
}
