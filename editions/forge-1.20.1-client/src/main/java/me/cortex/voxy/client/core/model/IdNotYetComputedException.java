package me.cortex.voxy.client.core.model;

public class IdNotYetComputedException extends RuntimeException {
    public final int id;
    public final boolean isIdBlockId;
    public final ModelFactory.ConnectedFaceVariant connectedFace;
    public int auxBitMsk;
    public long[] auxData;
    public IdNotYetComputedException(int id, boolean isIdBlockId) {
        super(null, null, false, false);
        this.id = id;
        this.isIdBlockId = isIdBlockId;
        this.connectedFace = null;
    }

    public IdNotYetComputedException(ModelFactory.ConnectedFaceVariant connectedFace) {
        super(null, null, false, false);
        this.id = -1;
        this.isIdBlockId = false;
        this.connectedFace = connectedFace;
    }
}
