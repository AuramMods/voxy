package me.cortex.voxy.client.core.rendering.building;

import me.cortex.voxy.common.util.MemoryBuffer;
import me.cortex.voxy.commonImpl.VoxyCommon;

import java.util.Arrays;

//TODO: also have an AABB size stored
public final class BuiltSection {
    public static final boolean VERIFY_BUILT_SECTION_OFFSETS = VoxyCommon.isVerificationFlagOn("verifyBuiltSectionOffsets");
    public final long position;
    public final byte childExistence;
    public final int aabb;
    public final MemoryBuffer geometryBuffer;
    public final int[] offsets;
    public final MemoryBuffer occupancy;
    public final boolean unavailable;
    public final TintDependencies tints;
    private long inputRevision;
    private ModelDependencies modelInputs;

    public record TintDependencies(int revision, int[] modelIds) {}
    public record ModelDependencies(int revision, int[] blockIds) {}

    private BuiltSection(long position, byte children) {
        this(position, children, -1, null, null, null);
    }

    public static BuiltSection empty(long position) {
        return new BuiltSection(position, (byte) 0);
    }
    public static BuiltSection unavailable(long position) {
        return new BuiltSection(position, (byte) 0, -1, null, null, null, true, null);
    }

    public static BuiltSection emptyWithChildren(long position, byte children) {
        return new BuiltSection(position, children);
    }

    public BuiltSection(long position, byte childExistence, int aabb, MemoryBuffer geometryBuffer, int[] offsets, MemoryBuffer occupancy) {
        this(position, childExistence, aabb, geometryBuffer, offsets, occupancy, false, null);
    }

    BuiltSection(long position, byte childExistence, int aabb, MemoryBuffer geometryBuffer, int[] offsets,
                 MemoryBuffer occupancy, TintDependencies tints) {
        this(position, childExistence, aabb, geometryBuffer, offsets, occupancy, false, tints);
    }

    private BuiltSection(long position, byte childExistence, int aabb, MemoryBuffer geometryBuffer,
                         int[] offsets, MemoryBuffer occupancy, boolean unavailable, TintDependencies tints) {
        this.unavailable = unavailable;
        this.tints = tints;
        this.position = position;
        this.childExistence = childExistence;
        this.aabb = aabb;
        this.geometryBuffer = geometryBuffer;
        this.offsets = offsets;
        if (offsets != null && VERIFY_BUILT_SECTION_OFFSETS) {
            for (int i = 0; i < offsets.length-1; i++) {
                int delta = offsets[i+1] - offsets[i];
                if (delta<0||delta>=(1<<16)) {
                    throw new IllegalArgumentException("Offsets out of range");
                }
            }
        }
        this.occupancy = occupancy;
    }

    public BuiltSection clone() {
        return new BuiltSection(this.position, this.childExistence, this.aabb,
                this.geometryBuffer == null ? null : this.geometryBuffer.copy(),
                this.offsets == null ? null : Arrays.copyOf(this.offsets, this.offsets.length),
                this.occupancy == null ? null : this.occupancy.copy(), this.unavailable, this.tints)
                .withInputRevision(this.inputRevision).withModelInputs(this.modelInputs);
    }

    BuiltSection withInputRevision(long revision) {
        this.inputRevision = revision;
        return this;
    }

    public long inputRevision() {
        return this.inputRevision;
    }

    BuiltSection withModelInputs(ModelDependencies inputs) {
        this.modelInputs = inputs;
        return this;
    }

    public ModelDependencies modelInputs() {
        return this.modelInputs;
    }

    public void free() {
        if (this.geometryBuffer != null) {
            this.geometryBuffer.free();
        }
        if (this.occupancy != null) {
            this.occupancy.free();
        }
    }

    public boolean isEmpty() {
        return this.geometryBuffer == null;
    }
}
