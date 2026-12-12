package me.cortex.voxy.commonImpl;

import me.cortex.voxy.common.network.DirectLodChannel;
import me.cortex.voxy.common.network.LodChannel;
import me.cortex.voxy.common.network.PortalLodChannel;
import me.cortex.voxy.server.ServerVoxyConfig;
import me.cortex.voxy.server.WorldEditLodHooks;
import net.minecraftforge.fml.ModList;
import net.minecraftforge.fml.ModLoadingContext;
import net.minecraftforge.fml.common.Mod;
import net.minecraftforge.fml.config.ModConfig;
import net.minecraftforge.fml.loading.FMLPaths;
import net.minecraftforge.fml.event.lifecycle.FMLCommonSetupEvent;
import net.minecraftforge.fml.javafmlmod.FMLJavaModLoadingContext;


@Mod("voxy")
public class ForgeVoxyCommon extends VoxyCommon {
    public ForgeVoxyCommon() {
        LodChannel.register();
        DirectLodChannel.register();
        PortalLodChannel.register();
        ServerVoxyConfig.installDefaults(FMLPaths.CONFIGDIR.get());
        ModLoadingContext.get().registerConfig(ModConfig.Type.COMMON, ServerVoxyConfig.SPEC, ServerVoxyConfig.FILE_NAME);
        var modBus = FMLJavaModLoadingContext.get().getModEventBus();
        modBus.addListener(ServerVoxyConfig::onConfigLoad);
        modBus.addListener(this::setup);
        com.mojang.logging.LogUtils.getLogger().info("Initializing Voxy Common");
    }

    private void setup(FMLCommonSetupEvent event) {
        if (ModList.get().isLoaded("worldedit")) event.enqueueWork(WorldEditLodHooks::register);
    }
}
