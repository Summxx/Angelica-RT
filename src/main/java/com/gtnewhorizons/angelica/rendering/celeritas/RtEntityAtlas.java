package com.gtnewhorizons.angelica.rendering.celeritas;

import com.gtnewhorizons.angelica.glsm.GLSMCurrentAttribs;
import com.gtnewhorizons.angelica.glsm.GLSMFramebuffer;
import com.gtnewhorizons.angelica.glsm.GLSMQueries;
import com.gtnewhorizons.angelica.glsm.GLSMTextures;
import com.gtnewhorizons.angelica.glsm.stacks.Color4Stack;
import com.gtnewhorizons.angelica.glsm.texture.TextureInfo;
import com.gtnewhorizons.angelica.glsm.texture.TextureInfoCache;
import it.unimi.dsi.fastutil.ints.Int2ObjectMap;
import it.unimi.dsi.fastutil.ints.Int2ObjectOpenHashMap;
import net.minecraft.client.model.PositionTextureVertex;
import net.minecraft.client.model.TexturedQuad;
import net.minecraft.client.renderer.OpenGlHelper;
import org.lwjgl.opengl.GL11;
import org.lwjgl.opengl.GL12;
import org.lwjgl.opengl.GL30;

import java.nio.ByteBuffer;

/** Textures of the entities in the TLAS, copied side by side so a pack can read them through one sampler. Client thread. */
public final class RtEntityAtlas {
    // larger textures are shrunk
    private static final int SIZE = 2048, LARGEST = 512;
    // frames between two copies of a texture, skins come in late
    private static final int REFRESH = 40;
    private static final int COPIES = 3;

    private static final class Slot {
        int x, y, width, height;
        int sourceWidth, sourceHeight;
        long copied = -1;
    }

    private static final Int2ObjectOpenHashMap<Slot> slots = new Int2ObjectOpenHashMap<>();
    private static int texture, readFbo, drawFbo;
    private static int shelfX, shelfY, shelfHeight;
    private static long frame;
    // four uvs, tint, light
    private static final int[] look = new int[6];
    private static Slot slot;

    private RtEntityAtlas() {}

    // 0 until something was copied
    public static int texture() {
        return texture;
    }

    // Texture and state shared by the quads of a part. id: 0 without a texture
    static void part(int id, boolean white, int block, int sky) {
        slot = id > 0 ? slot(id) : null;
        look[4] = -1;
        if (!white) {
            final Color4Stack c = GLSMCurrentAttribs.getColor();
            look[4] = unorm8(c.getRed()) | unorm8(c.getGreen()) << 8 | unorm8(c.getBlue()) << 16 | 0xFF000000;
        }
        look[5] = Math.min(block, 255) | Math.min(sky, 255) << 8 | (slot != null ? 1 << 16 : 0);
    }

    static void part(int id) {
        part(id, false, (int) OpenGlHelper.lastBrightnessX, (int) OpenGlHelper.lastBrightnessY);
    }

    // What the hit record of a quad says about its colour
    static int[] look(TexturedQuad quad) {
        if (slot == null) {
            look[0] = look[1] = look[2] = look[3] = 0;
            return look;
        }
        float u = 0f, v = 0f;
        for (int c = 0; c < 4; c++) {
            u += quad.vertexPositions[c].texturePositionX * 0.25f;
            v += quad.vertexPositions[c].texturePositionY * 0.25f;
        }
        for (int c = 0; c < 4; c++) {
            // slightly inside, the next texels belong to other faces
            final PositionTextureVertex p = quad.vertexPositions[c];
            look[c] = unorm16(slot.x + (u + (p.texturePositionX - u) * 0.99f) * slot.width) | unorm16(slot.y + (v + (p.texturePositionY - v) * 0.99f) * slot.height) << 16;
        }
        return look;
    }

    private static int unorm8(float value) {
        return Math.max(0, Math.min(255, Math.round(value * 255f)));
    }

    // like the uvs of the terrain, 65536 is the whole atlas
    private static int unorm16(float texel) {
        return Math.max(0, Math.min(0xFFFF, Math.round(texel * (65536f / SIZE))));
    }

    private static Slot slot(int id) {
        final TextureInfo info = TextureInfoCache.INSTANCE.getInfo(id);
        final int sourceWidth = info.getWidth(), sourceHeight = info.getHeight();
        if (sourceWidth <= 0 || sourceHeight <= 0) return null;
        final Slot known = slots.get(id);
        if (known != null && known.sourceWidth == sourceWidth && known.sourceHeight == sourceHeight) return known;
        final int shrink = Math.max(1, (Math.max(sourceWidth, sourceHeight) + LARGEST - 1) / LARGEST);
        final int width = Math.max(1, sourceWidth / shrink), height = Math.max(1, sourceHeight / shrink);
        if (shelfX + width > SIZE) {
            shelfX = 0;
            shelfY += shelfHeight;
            shelfHeight = 0;
        }
        if (shelfY + height > SIZE) {
            // full, start over with the ones still in use
            slots.clear();
            shelfX = shelfY = shelfHeight = 0;
        }
        final Slot added = new Slot();
        added.x = shelfX;
        added.y = shelfY;
        added.width = width;
        added.height = height;
        added.sourceWidth = sourceWidth;
        added.sourceHeight = sourceHeight;
        shelfX += width;
        shelfHeight = Math.max(shelfHeight, height);
        slots.put(id, added);
        return added;
    }

    // After the world: new textures at once, the others in turn
    public static void update() {
        frame++;
        if (slots.isEmpty()) return;
        if (texture == 0) create();
        int copies = 0, read = 0, draw = 0;
        boolean bound = false;
        for (final Int2ObjectMap.Entry<Slot> e : slots.int2ObjectEntrySet()) {
            final Slot s = e.getValue();
            if (s.copied >= 0 && (frame - s.copied < REFRESH || copies++ >= COPIES)) continue;
            s.copied = frame;
            if (!bound) {
                read = GLSMQueries.glGetInteger(GL30.GL_READ_FRAMEBUFFER_BINDING);
                draw = GLSMQueries.glGetInteger(GL30.GL_DRAW_FRAMEBUFFER_BINDING);
                GLSMFramebuffer.glBindFramebuffer(GL30.GL_READ_FRAMEBUFFER, readFbo);
                GLSMFramebuffer.glBindFramebuffer(GL30.GL_DRAW_FRAMEBUFFER, drawFbo);
                bound = true;
            }
            // a blit, the game's textures can be BGRA
            GLSMFramebuffer.glFramebufferTexture2D(GL30.GL_READ_FRAMEBUFFER, GL30.GL_COLOR_ATTACHMENT0, GL11.GL_TEXTURE_2D, e.getIntKey(), 0);
            GLSMFramebuffer.glBlitFramebuffer(0, 0, s.sourceWidth, s.sourceHeight, s.x, s.y, s.x + s.width, s.y + s.height, GL11.GL_COLOR_BUFFER_BIT, GL11.GL_NEAREST);
        }
        if (!bound) return;
        GLSMFramebuffer.glFramebufferTexture2D(GL30.GL_READ_FRAMEBUFFER, GL30.GL_COLOR_ATTACHMENT0, GL11.GL_TEXTURE_2D, 0, 0);
        GLSMFramebuffer.glBindFramebuffer(GL30.GL_READ_FRAMEBUFFER, read);
        GLSMFramebuffer.glBindFramebuffer(GL30.GL_DRAW_FRAMEBUFFER, draw);
    }

    private static void create() {
        final int bound = GLSMQueries.glGetInteger(GL11.GL_TEXTURE_BINDING_2D);
        texture = GLSMTextures.glGenTextures();
        GLSMTextures.glBindTexture(GL11.GL_TEXTURE_2D, texture);
        GLSMTextures.glTexParameteri(GL11.GL_TEXTURE_2D, GL12.GL_TEXTURE_MAX_LEVEL, 0);
        GLSMTextures.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_MIN_FILTER, GL11.GL_NEAREST);
        GLSMTextures.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_MAG_FILTER, GL11.GL_NEAREST);
        GLSMTextures.glTexImage2D(GL11.GL_TEXTURE_2D, 0, GL11.GL_RGBA8, SIZE, SIZE, 0, GL11.GL_RGBA, GL11.GL_UNSIGNED_BYTE, (ByteBuffer) null);
        GLSMTextures.glBindTexture(GL11.GL_TEXTURE_2D, bound);
        readFbo = GLSMFramebuffer.glGenFramebuffers();
        drawFbo = GLSMFramebuffer.glGenFramebuffers();
        final int draw = GLSMQueries.glGetInteger(GL30.GL_DRAW_FRAMEBUFFER_BINDING);
        GLSMFramebuffer.glBindFramebuffer(GL30.GL_DRAW_FRAMEBUFFER, drawFbo);
        GLSMFramebuffer.glFramebufferTexture2D(GL30.GL_DRAW_FRAMEBUFFER, GL30.GL_COLOR_ATTACHMENT0, GL11.GL_TEXTURE_2D, texture, 0);
        GLSMFramebuffer.glBindFramebuffer(GL30.GL_DRAW_FRAMEBUFFER, draw);
    }
}
