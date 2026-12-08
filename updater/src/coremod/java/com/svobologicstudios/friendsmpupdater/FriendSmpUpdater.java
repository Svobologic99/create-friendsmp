package com.svobologicstudios.friendsmpupdater;

import com.mojang.logging.LogUtils;
import io.netty.buffer.ByteBuf;
import net.minecraft.network.codec.StreamCodec;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;
import net.minecraft.resources.ResourceLocation;
import net.neoforged.api.distmarker.Dist;
import net.neoforged.bus.api.IEventBus;
import net.neoforged.fml.ModContainer;
import net.neoforged.fml.common.Mod;
import net.neoforged.fml.loading.FMLEnvironment;
import net.neoforged.neoforge.network.event.RegisterPayloadHandlersEvent;
import org.slf4j.Logger;

/**
 * The in-game part of CreateFriendSMP (the pack itself is synced by BootLocator before loading).
 * On both sides: registers a required network channel, so a server with this mod
 * refuses players who don't have it.
 */
@Mod(FriendSmpUpdater.MODID)
public final class FriendSmpUpdater {
    public static final String MODID = "friendsmpupdater";
    public static final Logger LOG = LogUtils.getLogger();

    /** Bump only if client and server must be updated together. */
    static final String NETWORK_VERSION = "1";

    public FriendSmpUpdater(IEventBus modBus, ModContainer container) {
        modBus.addListener(FriendSmpUpdater::registerPayloads);
        if (FMLEnvironment.dist == Dist.CLIENT) {
            ClientSetup.init();
        }
    }

    private static void registerPayloads(RegisterPayloadHandlersEvent event) {
        // Not optional: NeoForge disconnects anyone whose game lacks this channel.
        event.registrar(NETWORK_VERSION).playToClient(Presence.TYPE, Presence.CODEC, (payload, context) -> {});
    }

    /** Empty packet that is never sent; it only exists so the channel is required. */
    public record Presence() implements CustomPacketPayload {
        public static final Type<Presence> TYPE =
                new Type<>(ResourceLocation.fromNamespaceAndPath(MODID, "presence"));
        public static final StreamCodec<ByteBuf, Presence> CODEC = StreamCodec.unit(new Presence());

        @Override
        public Type<? extends CustomPacketPayload> type() {
            return TYPE;
        }
    }
}
