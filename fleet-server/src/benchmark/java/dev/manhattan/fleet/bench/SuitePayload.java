package dev.manhattan.fleet.bench;

import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.network.codec.StreamCodec;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;
import net.minecraft.resources.Identifier;

/**
 * Test-only {@link CustomPacketPayload} channel ({@code manhattan:suite}) used by {@link SuiteServerBridge}
 * to drive standalone Rust suite cases sequentially against a single dedicated Fabric server.
 */
public record SuitePayload(String json) implements CustomPacketPayload {
    public static final Identifier CHANNEL_ID = Identifier.fromNamespaceAndPath("manhattan", "suite");
    public static final Type<SuitePayload> TYPE = new Type<>(CHANNEL_ID);
    public static final int MAX_JSON_BYTES = 262_144;

    public static final StreamCodec<FriendlyByteBuf, SuitePayload> CODEC = StreamCodec.of(
            (buf, payload) -> buf.writeUtf(payload.json() == null ? "{}" : payload.json(), MAX_JSON_BYTES),
            buf -> new SuitePayload(buf.readUtf(MAX_JSON_BYTES))
    );

    @Override
    public Type<? extends CustomPacketPayload> type() {
        return TYPE;
    }
}
