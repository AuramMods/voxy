package me.cortex.voxy.client.mixin.iris;

import me.cortex.voxy.client.iris.IrisDepthCopyUsage;
import net.irisshaders.iris.targets.RenderTargets;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;

@Mixin(value = RenderTargets.class, remap = false)
abstract class MixinRenderTargets implements IrisDepthCopyUsage {
    @Unique private boolean voxy$checkedPreHandDepth;
    @Unique private boolean voxy$linkedPreHandDepth;

    @Override
    public void voxy$recordPreHandUsage(boolean required) {
        this.voxy$checkedPreHandDepth = true;
        this.voxy$linkedPreHandDepth |= required;
    }

    @Override
    public boolean voxy$needsPreHandDepth() {
        return !this.voxy$checkedPreHandDepth || this.voxy$linkedPreHandDepth;
    }
}
