package me.cortex.voxy.commonImpl.compat.create;

import com.simibubi.create.Create;
import com.simibubi.create.content.contraptions.Contraption;
import com.simibubi.create.content.trains.entity.Carriage;
import com.simibubi.create.content.trains.entity.Train;
import me.cortex.voxy.common.Logger;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.LightLayer;
import net.minecraft.world.level.levelgen.structure.templatesystem.StructureTemplate.StructureBlockInfo;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;
import org.joml.Matrix4f;
import org.joml.Quaternionf;

import java.lang.ref.WeakReference;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.UUID;

/** Server-thread snapshots for a caller's authorized destination regions. */
public final class CreatePortalCarriages {
    private static final int MAX_SHAPES = 128;
    private static final int MAX_BLOCKS = 4096;
    private static final int BUILDS_PER_TICK = 4;
    private final LinkedHashMap<UUID, CachedGeometry> geometries = new LinkedHashMap<>(16, 0.75F, true);
    private int tick = -1;
    private int builds;
    private long revision;

    public List<Sample> sample(ServerLevel level, List<AABB> regions, int limit) {
        if (limit <= 0 || regions.isEmpty()) return List.of();
        int currentTick = level.getServer().getTickCount();
        if (currentTick != tick) {
            tick = currentTick;
            builds = 0;
        }

        var candidates = new ArrayList<Candidate>();
        for (var train : Create.RAILWAYS.sided(level).trains.values()) {
            for (int index = 0; index < train.carriages.size(); index++) {
                var carriage = train.carriages.get(index);
                var dimension = carriage.getDimensionalIfPresent(level.dimension());
                if (dimension == null || dimension.positionAnchor == null) continue;
                var anchor = dimension.positionAnchor;
                double distance = Double.POSITIVE_INFINITY;
                for (var region : regions) {
                    if (region.contains(anchor)) distance = Math.min(distance, region.getCenter().distanceToSqr(anchor));
                }
                if (Double.isFinite(distance)) candidates.add(new Candidate(train, carriage, dimension, index, distance));
            }
        }
        candidates.sort(Comparator.comparingDouble(Candidate::distance));
        var samples = new ArrayList<Sample>();
        for (var candidate : candidates) {
            var id = CreateCarriageData.id(candidate.train().id, candidate.index());
            var shape = geometry(level, id, candidate.carriage());
            if (shape == null) continue;
            var dimensional = candidate.dimension();
            var angle = CreateCarriageData.angles(dimensional);
            var pose = CreateCarriageData.bodyTransform(new Matrix4f(), angle.yaw(), angle.pitch(),
                    CreateCarriageData.initialYaw(candidate.carriage()));
            var origin = pose.getTranslation(new org.joml.Vector3f());
            var anchor = dimensional.positionAnchor.add(origin.x, origin.y, origin.z);
            var live = dimensional.entity == null ? null : dimensional.entity.get();
            var actor = UUID.nameUUIDFromBytes((id + ":" + level.dimension().location()).getBytes(StandardCharsets.UTF_8));
            samples.add(new Sample(actor, live == null || live.isRemoved() ? null : live.getUUID(), shape, anchor,
                    pose.getNormalizedRotation(new Quaternionf()), light(level, dimensional.positionAnchor),
                    CreateCarriageData.bogeyInfo(candidate.carriage()),
                    CreateCarriageData.bogeyPoses(candidate.train(), candidate.carriage(), level.dimension())));
            if (samples.size() == limit) break;
        }
        return samples;
    }

    private Geometry geometry(ServerLevel level, UUID id, Carriage carriage) {
        var entity = carriage.anyAvailableEntity();
        var live = entity == null ? null : entity.getContraption();
        var cached = geometries.get(id);
        long carriageRevision = revisionOf(carriage);
        long contraptionRevision = revisionOf(live);
        if (cached == null || cached.carriage.get() != carriage || cached.carriageRevision != carriageRevision
                || live != null && (cached.contraption.get() != live || cached.contraptionRevision != contraptionRevision)) {
            cached = new CachedGeometry(carriage, live, carriageRevision, contraptionRevision);
            geometries.put(id, cached);
            if (geometries.size() > MAX_SHAPES) geometries.remove(geometries.keySet().iterator().next());
        }
        if (cached.shape != null || builds >= BUILDS_PER_TICK || tick < cached.retryAt) return cached.shape;
        builds++;
        cached.retryAt = tick + 20;
        try {
            var source = live != null ? live : CreateCarriageData.resolve(level, carriage);
            if (source == null || source.getBlocks().isEmpty() || source.getBlocks().size() > MAX_BLOCKS) return null;
            var blocks = new ArrayList<StructureBlockInfo>(source.getBlocks().size());
            for (var block : source.getBlocks().values()) {
                if (!block.state().isAir()) blocks.add(new StructureBlockInfo(block.pos().immutable(), block.state(), null));
            }
            blocks.sort(Comparator.comparing(StructureBlockInfo::pos));
            cached.shape = new Geometry(++revision, List.copyOf(blocks));
        } catch (RuntimeException failure) {
            Logger.warn("Could not capture portal carriage " + id, failure);
            cached.retryAt = tick + 100;
        }
        return cached.shape;
    }

    private static long revisionOf(Object source) {
        return source instanceof CreateShapeRevision revision ? revision.voxy$shapeRevision() : 0;
    }

    private static int light(ServerLevel level, Vec3 anchor) {
        var position = BlockPos.containing(anchor).above();
        return level.getBrightness(LightLayer.BLOCK, position) | level.getBrightness(LightLayer.SKY, position) << 4;
    }

    private record Candidate(Train train, Carriage carriage, Carriage.DimensionalCarriageEntity dimension,
                             int index, double distance) {}
    private static final class CachedGeometry {
        final WeakReference<Carriage> carriage;
        final WeakReference<Contraption> contraption;
        final long carriageRevision;
        final long contraptionRevision;
        Geometry shape;
        int retryAt;

        CachedGeometry(Carriage carriage, Contraption contraption, long carriageRevision, long contraptionRevision) {
            this.carriage = new WeakReference<>(carriage);
            this.contraption = new WeakReference<>(contraption);
            this.carriageRevision = carriageRevision;
            this.contraptionRevision = contraptionRevision;
        }
    }

    public record Geometry(long revision, List<StructureBlockInfo> blocks) {}

    public record Sample(UUID actor, UUID liveActor, Geometry geometry, Vec3 origin, Quaternionf rotation,
                         int light, List<CreateCarriageData.BogeyInfo> bogeys, List<CreateCarriageData.BogeyPose> bogeyPoses) {}
}
