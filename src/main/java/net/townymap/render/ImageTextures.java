package net.townymap.render;

import com.mojang.blaze3d.platform.NativeImage;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.renderpearl.api.textures.AddressMode;
import com.mojang.renderpearl.api.textures.FilterMode;
import com.mojang.renderpearl.api.textures.GpuSampler;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.texture.ExternalTextureProvider;
import net.minecraft.client.renderer.texture.TextureResources;
import net.minecraft.resources.Identifier;

import java.util.function.Supplier;

/**
 * Uploads an image this mod built in memory and hands it to the texture manager under an id.
 *
 * <p>26.4 removed {@code DynamicTexture}. Textures are now registered as a {@code TextureProvider} that
 * the manager asks for contents, which suits textures loaded from a resource pack and not ones already
 * sitting in memory -- every image here is rasterised by this mod (squaremap tiles, baked town outline
 * tiles, the minimap ring, player heads, border snapshots) and there is nothing to re-read on a
 * resource reload. {@code ExternalTextureProvider} is vanilla's own wrapper for exactly that case, so
 * the upload happens here, once, and the provider only ever hands the result back.
 *
 * <p>Each former {@code DynamicTexture} subclass existed solely to override the sampler, which
 * {@code TextureResources.from2dImage} now takes directly -- hence the named samplers below
 * instead of three near-identical subclasses.
 */
public final class ImageTextures {

    private ImageTextures() {
    }

    /** Clamped and linearly filtered: for images drawn at close to 1:1, where smoothing hides the seams
     *  between neighbouring tiles rather than blurring detail away. */
    public static GpuSampler smooth() {
        return RenderSystem.getSamplerCache().getSampler(
                AddressMode.CLAMP_TO_EDGE, AddressMode.CLAMP_TO_EDGE,
                FilterMode.LINEAR, FilterMode.LINEAR, false);
    }

    /** Clamped and nearest-filtered: for images redrawn at an arbitrary scale every frame, where linear
     *  filtering would re-blur lines on the GPU however crisply they were rasterised. */
    public static GpuSampler crisp() {
        return RenderSystem.getSamplerCache().getSampler(
                AddressMode.CLAMP_TO_EDGE, AddressMode.CLAMP_TO_EDGE,
                FilterMode.NEAREST, FilterMode.NEAREST, false);
    }

    /**
     * Clamped, sharp when enlarged and smoothed when shrunk: for the map imagery, which is drawn at any
     * zoom. This is how Xaero draws its own terrain.
     *
     * <p>Zoomed out, one screen pixel covers several tile pixels. Nearest sampling keeps one of those and
     * drops the rest, which shows up as grain and flickers while the map is dragged.
     *
     * <p>The mipmap flag has to stay on although a tile has only one level. With it off the game caps the
     * LOD at 0, OpenGL applies that cap before it chooses between the two filters, and every tile then
     * counts as enlarged -- so the first filter would never be used.
     */
    public static GpuSampler crispWhenEnlarged() {
        return RenderSystem.getSamplerCache().getSampler(
                AddressMode.CLAMP_TO_EDGE, AddressMode.CLAMP_TO_EDGE,
                FilterMode.LINEAR,    // shrunk
                FilterMode.NEAREST,   // enlarged
                true);
    }

    /** Registers {@code image} under {@code id} with the sampler vanilla picks for a plain 2D image. */
    public static void register(Minecraft client, Identifier id, Supplier<String> name, NativeImage image) {
        client.getTextureManager().registerProvider(id,
                new ExternalTextureProvider(TextureResources.from2dImage(name, image)));
    }

    /** The same, choosing the sampler. */
    public static void register(Minecraft client, Identifier id, Supplier<String> name,
                                NativeImage image, GpuSampler sampler) {
        client.getTextureManager().registerProvider(id,
                new ExternalTextureProvider(TextureResources.from2dImage(name, image, sampler)));
    }
}
