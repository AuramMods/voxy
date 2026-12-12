package me.cortex.voxy.commonImpl.compat.create;

import com.simibubi.create.api.contraption.ContraptionType;
import com.simibubi.create.content.contraptions.Contraption;
import com.simibubi.create.content.trains.entity.Carriage;
import com.simibubi.create.content.trains.entity.CarriageBogey;
import com.simibubi.create.content.trains.entity.Train;
import com.simibubi.create.content.trains.bogey.AbstractBogeyBlock;
import net.minecraft.core.Direction;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.resources.ResourceKey;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.Level;
import net.minecraft.world.phys.Vec3;
import org.joml.Matrix4f;
import org.joml.Quaternionf;

import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.UUID;

/** Create's carriage anchor and model data shared by the distant and portal renderers. */
public final class CreateCarriageData {
    private static final Field SERIALIZED_ENTITY = field(Carriage.class, "serialisedEntity");
    private static final Field BOGEY_TYPE = field(CarriageBogey.class, "type");

    private CreateCarriageData() {}

    public static UUID id(UUID train, int index) {
        return UUID.nameUUIDFromBytes((train + ":" + index).getBytes(java.nio.charset.StandardCharsets.UTF_8));
    }

    public static float initialYaw(Carriage carriage) {
        var entity = carriage.anyAvailableEntity();
        if (entity != null) return entity.getInitialYaw();
        var serialized = serializedEntity(carriage);
        if (serialized == null || !serialized.contains("InitialOrientation")) return 0;
        var direction = Direction.byName(serialized.getString("InitialOrientation").toLowerCase(Locale.ROOT));
        return direction == null ? 0 : direction.toYRot();
    }

    public static Contraption resolve(ServerLevel level, Carriage carriage) {
        var entity = carriage.anyAvailableEntity();
        if (entity != null && entity.getContraption() != null) return entity.getContraption();
        var serialized = serializedEntity(carriage);
        if (serialized == null || !serialized.contains("Contraption")) return null;
        var saved = serialized.getCompound("Contraption");
        var contraption = ContraptionType.fromType(saved.getString("Type"));
        contraption.readNBT(level, saved.copy(), false);
        return contraption;
    }

    public static Angles angles(Carriage.DimensionalCarriageEntity dimensional) {
        var leading = dimensional.rotationAnchors.getFirst();
        var trailing = dimensional.rotationAnchors.getSecond();
        if (leading == null || trailing == null) return new Angles(0, 0);
        var delta = leading.subtract(trailing);
        return new Angles((float) Math.toDegrees(Math.atan2(delta.z, delta.x)) + 180.0F,
                (float) -Math.toDegrees(Math.atan2(delta.y, Math.hypot(delta.x, delta.z))));
    }

    public static Matrix4f bodyTransform(Matrix4f result, float yaw, float pitch, float initialYaw) {
        return result.identity().translate(0, 0.5F, 0)
                .rotateY((float) Math.toRadians(-yaw)).rotateZ((float) Math.toRadians(pitch))
                .rotateY((float) Math.toRadians(initialYaw)).translate(-0.5F, -0.5F, -0.5F);
    }

    public static List<BogeyInfo> bogeyInfo(Carriage carriage) {
        var result = new ArrayList<BogeyInfo>(2);
        result.add(bogeyInfo(carriage.bogeys.getFirst()));
        if (carriage.isOnTwoBogeys()) result.add(bogeyInfo(carriage.bogeys.getSecond()));
        return List.copyOf(result);
    }

    private static BogeyInfo bogeyInfo(CarriageBogey bogey) {
        return new BogeyInfo(bogey.getStyle().id, bogey.getSize().id(),
                bogey.bogeyData == null ? new CompoundTag() : bogey.bogeyData.copy());
    }

    public static List<BogeyPose> bogeyPoses(Train train, Carriage carriage, ResourceKey<Level> dimension) {
        if (train.derailed || train.graph == null) return List.of();
        var result = new ArrayList<BogeyPose>(2);
        if (!addBogeyPose(train, carriage.bogeys.getFirst(), dimension, result)) return List.of();
        if (carriage.isOnTwoBogeys()
                && !addBogeyPose(train, carriage.bogeys.getSecond(), dimension, result)) return List.of();
        return List.copyOf(result);
    }

    private static boolean addBogeyPose(Train train, CarriageBogey bogey, ResourceKey<Level> dimension,
                                       List<BogeyPose> target) {
        var leading = bogey.leading();
        var trailing = bogey.trailing();
        if (leading.edge == null || trailing.edge == null || !dimension.equals(bogey.getDimension())) return false;
        var first = leading.getPosition(train.graph);
        // Cubism's anchor puts both wheels in the leading wheel's frame at a fold.
        var center = bogey.getAnchorPosition();
        var delta = first.subtract(center);
        float yaw = (float) -Math.toDegrees(Math.atan2(delta.z, delta.x)) - 90.0F;
        float pitch = (float) Math.toDegrees(Math.atan2(delta.y, Math.hypot(delta.x, delta.z)));
        double distance = (((CreateTrackDistance) leading).voxy$signedTrackDistance()
                + ((CreateTrackDistance) trailing).voxy$signedTrackDistance()) * 0.5;
        var block = (AbstractBogeyBlock<?>) read(BOGEY_TYPE, bogey);
        double wheelAngle = -360.0 * distance / (2.0 * Math.PI * block.getWheelRadius());
        target.add(new BogeyPose(center.x, center.y, center.z, yaw, pitch, bogey.isUpsideDown(), wheelAngle));
        return true;
    }

    private static Field field(Class<?> owner, String name) {
        try {
            var field = owner.getDeclaredField(name);
            field.setAccessible(true);
            return field;
        } catch (ReflectiveOperationException ex) {
            throw new IllegalStateException("Could not resolve Create field " + name, ex);
        }
    }

    private static CompoundTag serializedEntity(Carriage carriage) {
        return (CompoundTag) read(SERIALIZED_ENTITY, carriage);
    }

    private static Object read(Field field, Object owner) {
        try {
            return field.get(owner);
        } catch (IllegalAccessException ex) {
            throw new IllegalStateException("Could not read Create field " + field.getName(), ex);
        }
    }

    public record Angles(float yaw, float pitch) {}
    public record BogeyInfo(ResourceLocation styleId, ResourceLocation sizeId, CompoundTag data) {}

    public record BogeyPose(double x, double y, double z, float yaw, float pitch, boolean upsideDown, double wheelAngle) {
        public Vec3 origin() {
            return new Vec3(x, y + 0.5, z);
        }

        public Quaternionf rotation() {
            var rotation = new Quaternionf().rotateY((float) Math.toRadians(yaw))
                    .rotateX((float) Math.toRadians(pitch));
            return upsideDown ? rotation.rotateZ((float) Math.PI) : rotation;
        }
    }
}
