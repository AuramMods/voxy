package me.cortex.voxy.client.compat;

import java.util.function.Predicate;
import net.minecraftforge.api.distmarker.Dist;
import net.minecraftforge.eventbus.api.SubscribeEvent;
import net.minecraftforge.fml.common.Mod;
import net.minecraftforge.fml.event.lifecycle.InterModProcessEvent;

@Mod.EventBusSubscriber(modid = "voxy", value = Dist.CLIENT, bus = Mod.EventBusSubscriber.Bus.MOD)
public final class PlanetTerrainBatches {
    private static Predicate<Object> auxiliary = list -> false;

    private PlanetTerrainBatches() {}

    @SubscribeEvent
    @SuppressWarnings("unchecked")
    public static void connect(InterModProcessEvent event) {
        event.getIMCStream("cubism_auxiliary_batch_v1"::equals)
                .filter(message -> message.senderModId().equals("cubism"))
                .forEach(message -> auxiliary = (Predicate<Object>) message.messageSupplier().get());
    }

    public static boolean isAuxiliary(Object list) {
        return auxiliary.test(list);
    }
}
