package me.cortex.voxy.commonImpl.mixin.chunky;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.gen.Accessor;

import java.nio.file.Path;
import java.util.Map;
import java.util.Properties;

@Pseudo
@Mixin(targets = "org.popcraft.chunky.util.TaskLoader", remap = false)
public interface AccessorTaskLoader {
    @Accessor("tasks")
    Map<String, Properties> voxy$getSavedTasks();

    @Accessor("savePath")
    Path voxy$getSavePath();
}
