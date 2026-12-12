package me.cortex.voxy.common.network;

import net.minecraft.network.Connection;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.level.ServerPlayer;
import net.minecraftforge.network.NetworkDirection;
import net.minecraftforge.network.NetworkEvent;
import net.minecraftforge.network.NetworkRegistry;
import net.minecraftforge.network.PacketDistributor;
import net.minecraftforge.network.simple.SimpleChannel;

import java.util.Optional;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Supplier;

/** Optional protocol for direct target demand. The v4 LOD channel remains usable with older peers. */
public final class DirectLodChannel {
    private static final String VERSION = "1";
    private static final SimpleChannel CHANNEL = NetworkRegistry.newSimpleChannel(
            new ResourceLocation("voxy", "direct_lod"), () -> VERSION,
            NetworkRegistry.acceptMissingOr(VERSION), NetworkRegistry.acceptMissingOr(VERSION));

    public static final long DEMAND = 0;

    public sealed interface Reply permits Offer, Tile {}
    public record Demand(long epoch, LodChannel.Request request) {}
    public record Offer(long epoch, LodChannel.Offer offer) implements Reply {}
    public record Tile(long epoch, LodChannel.Section tile) implements Reply {}

    private static Consumer<Reply> client = message -> {};
    private static BiConsumer<ServerPlayer, Demand> server = (player, message) -> {};

    private DirectLodChannel() {}

    public static void register() {
        CHANNEL.registerMessage(0, Demand.class, (message, out) -> {
            out.writeVarLong(message.epoch());
            LodChannel.writeRequest(message.request(), out);
        }, in -> new Demand(in.readVarLong(), LodChannel.readRequest(in)), DirectLodChannel::handleDemand,
                Optional.of(NetworkDirection.PLAY_TO_SERVER));
        registerReply(1, Offer.class, (message, out) -> {
            out.writeVarLong(message.epoch());
            LodChannel.writeOffer(message.offer(), out);
        }, in -> new Offer(in.readVarLong(), LodChannel.readOffer(in)));
        registerReply(2, Tile.class, (message, out) -> {
            out.writeVarLong(message.epoch());
            LodChannel.writeSection(message.tile(), out);
        }, in -> new Tile(in.readVarLong(), LodChannel.readSection(in)));
    }

    private static <T extends Reply> void registerReply(int id, Class<T> type,
            BiConsumer<T, FriendlyByteBuf> encoder, Function<FriendlyByteBuf, T> decoder) {
        CHANNEL.registerMessage(id, type, encoder, decoder, DirectLodChannel::handleReply,
                Optional.of(NetworkDirection.PLAY_TO_CLIENT));
    }

    private static void handleDemand(Demand message, Supplier<NetworkEvent.Context> supplier) {
        var context = supplier.get();
        var player = context.getSender();
        if (player != null) context.enqueueWork(() -> server.accept(player, message));
        context.setPacketHandled(true);
    }

    private static void handleReply(Reply message, Supplier<NetworkEvent.Context> supplier) {
        var context = supplier.get();
        context.enqueueWork(() -> client.accept(message));
        context.setPacketHandled(true);
    }

    public static boolean available(Connection connection) {
        return CHANNEL.isRemotePresent(connection);
    }

    public static void setClientHandler(Consumer<Reply> handler) {
        client = handler;
    }

    public static void setServerHandler(BiConsumer<ServerPlayer, Demand> handler) {
        server = handler;
    }

    public static void send(ServerPlayer player, Reply message) {
        CHANNEL.send(PacketDistributor.PLAYER.with(() -> player), message);
    }

    public static void send(Demand message) {
        CHANNEL.sendToServer(message);
    }
}
