package me.cortex.voxy.commonImpl.mixin.create;

import com.simibubi.create.content.trains.entity.TravellingPoint;
import com.simibubi.create.content.trains.graph.TrackGraph;
import me.cortex.voxy.commonImpl.compat.create.CreateTrackDistance;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Mixin(value = TravellingPoint.class, remap = false)
public abstract class MixinTravellingPoint implements CreateTrackDistance {
    @Unique private double voxy$distance;

    @Inject(method = "travel(Lcom/simibubi/create/content/trains/graph/TrackGraph;D"
            + "Lcom/simibubi/create/content/trains/entity/TravellingPoint$ITrackSelector;"
            + "Lcom/simibubi/create/content/trains/entity/TravellingPoint$IEdgePointListener;"
            + "Lcom/simibubi/create/content/trains/entity/TravellingPoint$ITurnListener;"
            + "Lcom/simibubi/create/content/trains/entity/TravellingPoint$IPortalListener;)D", at = @At("RETURN"))
    private void voxy$recordDistance(TrackGraph graph, double requested, TravellingPoint.ITrackSelector selector,
                                    TravellingPoint.IEdgePointListener points, TravellingPoint.ITurnListener turns,
                                    TravellingPoint.IPortalListener portals, CallbackInfoReturnable<Double> result) {
        voxy$distance += result.getReturnValueD();
    }

    @Override
    public double voxy$signedTrackDistance() {
        return voxy$distance;
    }
}
