package dev.manhattan.mc;

import com.mojang.renderpearl.api.textures.GpuTextureView;
import net.fabricmc.fabric.api.client.rendering.v1.hud.HudElementRegistry;
import net.minecraft.client.DeltaTracker;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.input.KeyEvent;
import net.minecraft.client.multiplayer.ClientPacketListener;
import net.minecraft.client.renderer.texture.TextureAtlas;
import net.minecraft.resources.Identifier;
import net.minecraft.world.level.material.FlowingFluid;
import net.minecraft.world.level.material.Fluid;
import net.minecraft.world.level.material.FluidState;

import java.util.function.BiConsumer;

/** What is called differently from one Minecraft version to the next. */
public final class Mc {
    private Mc() {}

    /** Draws on top of the game's own display, every frame. */
    public static void hud(Identifier id, BiConsumer<GuiGraphicsExtractor, DeltaTracker> drawing) {
        HudElementRegistry.addLast(id, drawing::accept);
    }

    /** A cell fed by the one above it. */
    public static boolean isFalling(FluidState state) {
        return state.hasProperty(FlowingFluid.FALLING) && state.getValue(FlowingFluid.FALLING);
    }

    /** Both water, or both lava; flowing or not. */
    public static boolean sameFluid(Fluid a, Fluid b) {
        return a.isSame(b);
    }

    public static KeyEvent keyPress(int key, int scancode, int modifiers) {
        return new KeyEvent(key, scancode, modifiers);
    }

    public static GpuTextureView view(TextureAtlas atlas) {
        return atlas.getTextureView();
    }

    /** Whether the server sent this command: it sends a player only those it may use. */
    public static boolean mayUse(ClientPacketListener connection, String name) {
        return connection.getCommands().getRoot().getChild(name) != null;
    }
}
