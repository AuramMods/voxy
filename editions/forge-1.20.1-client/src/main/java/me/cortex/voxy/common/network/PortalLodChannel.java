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
import java.util.function.Consumer;
import java.util.function.Supplier;

/** Announces authorized secondary world scopes. Offers and tiles use the existing direct LOD channel. */
public final class PortalLodChannel {
    private static final String VERSION = "1";
    private static final SimpleChannel CHANNEL = NetworkRegistry.newSimpleChannel(
            new ResourceLocation("voxy", "portal_lod"), () -> VERSION,
            NetworkRegistry.acceptMissingOr(VERSION), NetworkRegistry.acceptMissingOr(VERSION));

    public sealed interface Update permits Open, Close {}
    public record Open(LodChannel.Scope scope, long biomeSeed, ResourceLocation dimensionType) implements Update {}
    public record Close(long scope) implements Update {}

    private static Consumer<Update> client = message -> {};

    private PortalLodChannel() {}

    public static void register() {
        CHANNEL.registerMessage(0, Open.class, (message, out) -> {
            LodChannel.writeScope(message.scope(), out);
            out.writeLong(message.biomeSeed());
            out.writeResourceLocation(message.dimensionType());
        }, in -> new Open(LodChannel.readScope(in), in.readLong(), in.readResourceLocation()),
                PortalLodChannel::receive, Optional.of(NetworkDirection.PLAY_TO_CLIENT));
        CHANNEL.registerMessage(1, Close.class, (message, out) -> out.writeLong(message.scope()),
                in -> new Close(in.readLong()), PortalLodChannel::receive,
                Optional.of(NetworkDirection.PLAY_TO_CLIENT));
    }

    private static void receive(Update message, Supplier<NetworkEvent.Context> supplier) {
        var context = supplier.get();
        context.enqueueWork(() -> client.accept(message));
        context.setPacketHandled(true);
    }

    public static void setClientHandler(Consumer<Update> handler) {
        client = handler;
    }

    public static boolean available(Connection connection) {
        return CHANNEL.isRemotePresent(connection) && DirectLodChannel.available(connection);
    }

    public static void send(ServerPlayer player, Update update) {
        CHANNEL.send(PacketDistributor.PLAYER.with(() -> player), update);
    }
}
