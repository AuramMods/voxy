package me.cortex.voxy.client.compat;

import com.mojang.datafixers.util.Pair;
import java.util.List;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.function.ToIntFunction;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.world.phys.AABB;
import org.joml.Matrix4dc;
import net.minecraftforge.api.distmarker.Dist;
import net.minecraftforge.eventbus.api.SubscribeEvent;
import net.minecraftforge.fml.common.Mod;
import net.minecraftforge.fml.event.lifecycle.InterModProcessEvent;

@Mod.EventBusSubscriber(modid = "voxy", value = Dist.CLIENT, bus = Mod.EventBusSubscriber.Bus.MOD)
public final class PlanetTerrainBatches {
    private static Predicate<Object> auxiliary = list -> false;

    private static ToIntFunction<ClientLevel> lightmapAtlas = level -> 0;

    private static Function<ClientLevel, List<Pair<AABB, Matrix4dc>>> frames = level -> List.of();

    public static List<Pair<AABB, Matrix4dc>> frames(ClientLevel level) {
        return level == null ? List.of() : frames.apply(level);
    }

    public static int nativeLightmapAtlas(ClientLevel level) {
        return level == null ? 0 : lightmapAtlas.applyAsInt(level);
    }

    private PlanetTerrainBatches() {}

    @SubscribeEvent
    @SuppressWarnings("unchecked")
    public static void connect(InterModProcessEvent event) {
        event.getIMCStream("cubism_storage_frames_v1"::equals)
                .filter(message -> message.senderModId().equals("cubism"))
                .forEach(message -> frames = (Function<ClientLevel, List<Pair<AABB, Matrix4dc>>>) message.messageSupplier().get());
        event.getIMCStream("cubism_native_lightmap_atlas_v1"::equals)
                .filter(message -> message.senderModId().equals("cubism"))
                .forEach(message -> lightmapAtlas = (ToIntFunction<ClientLevel>) message.messageSupplier().get());
        event.getIMCStream("cubism_auxiliary_batch_v1"::equals)
                .filter(message -> message.senderModId().equals("cubism"))
                .forEach(message -> auxiliary = (Predicate<Object>) message.messageSupplier().get());
    }

    public static boolean isAuxiliary(Object list) {
        return auxiliary.test(list);
    }
}
