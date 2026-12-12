package me.cortex.voxy.server;

import java.nio.charset.StandardCharsets;
import java.util.UUID;
import java.util.function.Function;
import net.minecraft.world.level.chunk.ChunkGenerator;
import net.minecraftforge.eventbus.api.SubscribeEvent;
import net.minecraftforge.fml.common.Mod;
import net.minecraftforge.fml.event.lifecycle.InterModProcessEvent;

@Mod.EventBusSubscriber(modid = "voxy", bus = Mod.EventBusSubscriber.Bus.MOD)
public final class PlanetCacheEncoding {
    private static Function<ChunkGenerator, String> encoding = generator -> null;

    private PlanetCacheEncoding() {}

    @SubscribeEvent
    @SuppressWarnings("unchecked")
    public static void connect(InterModProcessEvent event) {
        event.getIMCStream("cubism_cache_encoding_v1"::equals)
                .filter(message -> message.senderModId().equals("cubism"))
                .forEach(message -> encoding = (Function<ChunkGenerator, String>) message.messageSupplier().get());
    }

    static UUID of(ChunkGenerator generator) {
        var key = encoding.apply(generator);
        // Folded mips made with the old air padding cannot be reused with the fluid rule.
        return key == null ? null : UUID.nameUUIDFromBytes((key + "/fluid_padding_v1").getBytes(StandardCharsets.UTF_8));
    }
}
