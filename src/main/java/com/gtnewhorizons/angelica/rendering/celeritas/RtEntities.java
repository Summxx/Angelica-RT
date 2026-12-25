package com.gtnewhorizons.angelica.rendering.celeritas;

import com.gtnewhorizon.gtnhlib.client.renderer.MatrixHelper;
import com.gtnewhorizons.angelica.glsm.DisplayListManager;
import com.gtnewhorizons.angelica.glsm.GLSMBlend;
import com.gtnewhorizons.angelica.glsm.GLSMDepthStencilAlpha;
import com.gtnewhorizons.angelica.glsm.GLSMMatrices;
import com.gtnewhorizons.angelica.glsm.GLSMTextures;
import com.gtnewhorizons.angelica.glsm.states.BlendState;
import com.gtnewhorizons.angelica.glsm.states.ColorMask;
import com.gtnewhorizons.angelica.sdlgpu.SDLGPUGate;
import cpw.mods.fml.relauncher.ReflectionHelper;
import it.unimi.dsi.fastutil.ints.Int2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.objects.Reference2IntOpenHashMap;
import net.coderbot.iris.pipeline.HandRenderer;
import net.coderbot.iris.pipeline.ShadowRenderer;
import net.minecraft.client.Minecraft;
import net.minecraft.client.entity.AbstractClientPlayer;
import net.minecraft.client.model.ModelBiped;
import net.minecraft.client.model.ModelBox;
import net.minecraft.client.model.ModelRenderer;
import net.minecraft.client.model.PositionTextureVertex;
import net.minecraft.client.model.TexturedQuad;
import net.minecraft.client.renderer.ThreadDownloadImageData;
import net.minecraft.client.renderer.entity.Render;
import net.minecraft.client.renderer.entity.RenderManager;
import net.minecraft.client.renderer.entity.RenderPlayer;
import net.minecraft.client.renderer.texture.AbstractTexture;
import net.minecraft.client.renderer.texture.ITextureObject;
import net.minecraft.client.renderer.texture.TextureManager;
import net.minecraft.entity.EntityLivingBase;
import net.minecraft.item.EnumAction;
import net.minecraft.item.ItemStack;
import net.minecraft.util.MathHelper;
import net.minecraft.util.ResourceLocation;
import net.minecraft.util.Vec3;
import org.joml.Matrix4f;
import org.joml.Matrix4fc;
import org.lwjgl.opengl.GL11;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.InputStream;
import java.lang.reflect.Field;
import java.util.List;
import java.util.Map;

/** Collects the model parts drawn with the world, for ray traced packs. Client thread. */
public final class RtEntities {
    private static final float MODEL_SCALE = 0.0625f;
    // same alpha test as the game
    private static final int KEPT_ALPHA = 26;
    private static final int ALL_FACES = -1;
    private static final Field QUAD_LIST = ReflectionHelper.findField(ModelBox.class, "quadList", "field_78254_i");
    private static final Field DOWNLOADED = ReflectionHelper.findField(ThreadDownloadImageData.class, "bufferedImage", "field_110560_d");

    private static final float[] corners = new float[12];
    private static final Matrix4f posed = new Matrix4f();
    private static final Matrix4f child = new Matrix4f();
    private static final ColorMask colorMask = new ColorMask();
    private static final BlendState blend = new BlendState();
    private static final Int2ObjectOpenHashMap<Alpha> textures = new Int2ObjectOpenHashMap<>();
    // biped pose saved while the first person player is drawn
    private static final float[] savedPose = new float[42];

    // Alpha of an entity texture, and which faces of each box have any
    private static final class Alpha {
        final ITextureObject texture;
        final int mapSize;
        final int width, height;
        final byte[] alpha;
        final Reference2IntOpenHashMap<ModelBox> faces = new Reference2IntOpenHashMap<>();

        Alpha(ITextureObject texture, int mapSize, BufferedImage image) {
            this.texture = texture;
            this.mapSize = mapSize;
            faces.defaultReturnValue(Integer.MIN_VALUE);
            if (image == null) {
                width = height = 0;
                alpha = null;
                return;
            }
            width = image.getWidth();
            height = image.getHeight();
            final int[] argb = image.getRGB(0, 0, width, height, null, 0, width);
            alpha = new byte[argb.length];
            for (int i = 0; i < argb.length; i++) alpha[i] = (byte) (argb[i] >>> 24);
        }
    }

    // the renderer of a block is at work
    static boolean drawingBlock;

    private RtEntities() {}

    // not in the shadow and hand passes
    private static boolean capturing() {
        return SDLGPUGate.rayTracing().capturingEntities() && !ShadowRenderer.ACTIVE && !HandRenderer.INSTANCE.isActive();
    }

    // Called by MixinModelRenderer under the current modelview
    public static void part(ModelRenderer part, float scale) {
        if (!capturing() || !opaque()) return;
        RtEntityAtlas.part(boundTexture());
        emit(part, scale, GLSMMatrices.getModelViewMatrix(), boundAlpha());
    }

    // Parts drawn from cached meshes (chests, signs, skulls)
    public static void cachedPart(ModelRenderer part, float scale, float angleX) {
        if (part == null || part.isHidden || !part.showModel || !capturing() || !opaque()) return;
        posed.set(GLSMMatrices.getModelViewMatrix())
            .translate(part.offsetX + part.rotationPointX * scale, part.offsetY + part.rotationPointY * scale, part.offsetZ + part.rotationPointZ * scale);
        if (angleX != 0f) posed.rotateX(angleX);
        RtEntityAtlas.part(boundTexture());
        emit(part, scale, posed, boundAlpha());
    }

    // The first person player isn't drawn, pose its body so it still casts a shadow
    public static void firstPersonPlayer(float partialTicks) {
        final Minecraft mc = Minecraft.getMinecraft();
        if (!capturing() || mc.gameSettings.thirdPersonView != 0 || !(mc.renderViewEntity instanceof AbstractClientPlayer player)) return;
        if (player.isPlayerSleeping() || player.isInvisible() || !player.isEntityAlive()) return;
        final Render render = RenderManager.instance.getEntityRenderObject(player);
        if (!(render instanceof RenderPlayer renderPlayer) || renderPlayer.modelBipedMain == null) return;
        final ModelBiped model = renderPlayer.modelBipedMain;
        // the hand uses the same model, put its pose back after
        final ModelRenderer[] parts = {model.bipedHead, model.bipedHeadwear, model.bipedBody, model.bipedRightArm, model.bipedLeftArm, model.bipedRightLeg, model.bipedLeftLeg};
        for (int i = 0; i < parts.length; i++) {
            final ModelRenderer p = parts[i];
            if (p == null) continue;
            savedPose[i * 6] = p.rotateAngleX;
            savedPose[i * 6 + 1] = p.rotateAngleY;
            savedPose[i * 6 + 2] = p.rotateAngleZ;
            savedPose[i * 6 + 3] = p.rotationPointX;
            savedPose[i * 6 + 4] = p.rotationPointY;
            savedPose[i * 6 + 5] = p.rotationPointZ;
        }
        final float onGround = model.onGround;
        final boolean riding = model.isRiding, child = model.isChild, sneak = model.isSneak, bow = model.aimedBow;
        final int heldRight = model.heldItemRight, heldLeft = model.heldItemLeft;
        try {
            pose(player, model, partialTicks);
        } finally {
            for (int i = 0; i < parts.length; i++) {
                final ModelRenderer p = parts[i];
                if (p == null) continue;
                p.rotateAngleX = savedPose[i * 6];
                p.rotateAngleY = savedPose[i * 6 + 1];
                p.rotateAngleZ = savedPose[i * 6 + 2];
                p.rotationPointX = savedPose[i * 6 + 3];
                p.rotationPointY = savedPose[i * 6 + 4];
                p.rotationPointZ = savedPose[i * 6 + 5];
            }
            model.onGround = onGround;
            model.isRiding = riding;
            model.isChild = child;
            model.isSneak = sneak;
            model.aimedBow = bow;
            model.heldItemRight = heldRight;
            model.heldItemLeft = heldLeft;
        }
    }

    private static void pose(AbstractClientPlayer player, ModelBiped model, float partialTicks) {
        // like RenderPlayer.doRender
        final ItemStack held = player.inventory.getCurrentItem();
        model.heldItemRight = held != null ? 1 : 0;
        model.aimedBow = false;
        if (held != null && player.getItemInUseCount() > 0) {
            final EnumAction action = held.getItemUseAction();
            if (action == EnumAction.block) model.heldItemRight = 3;
            else if (action == EnumAction.bow) model.aimedBow = true;
        }
        model.isSneak = player.isSneaking();
        // like RendererLivingEntity.doRender
        model.onGround = player.getSwingProgress(partialTicks);
        model.isRiding = player.isRiding();
        model.isChild = player.isChild();
        float body = interpolateRotation(player.prevRenderYawOffset, player.renderYawOffset, partialTicks);
        final float head = interpolateRotation(player.prevRotationYawHead, player.rotationYawHead, partialTicks);
        // on a mount the body follows it, the head turns 85 degrees at most
        if (player.isRiding() && player.ridingEntity instanceof EntityLivingBase mount) {
            body = interpolateRotation(mount.prevRenderYawOffset, mount.renderYawOffset, partialTicks);
            final float turn = Math.max(-85f, Math.min(85f, MathHelper.wrapAngleTo180_float(head - body)));
            body = head - turn;
            if (turn * turn > 2500f) body += turn * 0.2f;
        }
        final float pitch = player.prevRotationPitch + (player.rotationPitch - player.prevRotationPitch) * partialTicks;
        float swingAmount = player.prevLimbSwingAmount + (player.limbSwingAmount - player.prevLimbSwingAmount) * partialTicks;
        final float swing = player.limbSwing - player.limbSwingAmount * (1f - partialTicks);
        if (swingAmount > 1f) swingAmount = 1f;
        final Matrix4f base = new Matrix4f(GLSMMatrices.getModelViewMatrix())
            .translate(0f, -player.yOffset, 0f)
            .rotateY((float) Math.toRadians(180f - body))
            .scale(-1f, -1f, 1f)
            .scale(0.9375f)
            .translate(0f, -24f * MODEL_SCALE - 0.0078125f, 0f);
        model.setLivingAnimations(player, swing, swingAmount, partialTicks);
        model.setRotationAngles(swing, swingAmount, player.ticksExisted + partialTicks, head - body, pitch, MODEL_SCALE, player);
        final int texture = textureOf(player.getLocationSkin());
        final int light = player.getBrightnessForRender(partialTicks);
        RtEntityAtlas.part(texture, true, light & 0xFFFF, light >>> 16);
        posedPart(model.bipedHead, base, texture);
        posedPart(model.bipedBody, base, texture);
        posedPart(model.bipedRightArm, base, texture);
        posedPart(model.bipedLeftArm, base, texture);
        posedPart(model.bipedRightLeg, base, texture);
        posedPart(model.bipedLeftLeg, base, texture);
    }

    private static int textureOf(ResourceLocation location) {
        final ITextureObject texture = location == null ? null : Minecraft.getMinecraft().getTextureManager().getTexture(location);
        return texture == null ? -1 : glName(texture);
    }

    // Like ModelRenderer.render. Children added by mods are left out
    private static void posedPart(ModelRenderer part, Matrix4fc parent, int texture) {
        if (part == null || part.isHidden || !part.showModel) return;
        final Matrix4f m = new Matrix4f(parent).translate(part.offsetX + part.rotationPointX * MODEL_SCALE,
            part.offsetY + part.rotationPointY * MODEL_SCALE, part.offsetZ + part.rotationPointZ * MODEL_SCALE);
        if (part.rotateAngleZ != 0f) m.rotateZ(part.rotateAngleZ);
        if (part.rotateAngleY != 0f) m.rotateY(part.rotateAngleY);
        if (part.rotateAngleX != 0f) m.rotateX(part.rotateAngleX);
        emit(part, MODEL_SCALE, m, alpha(texture));
    }

    private static float interpolateRotation(float from, float to, float partialTicks) {
        float delta = to - from;
        while (delta < -180f) delta += 360f;
        while (delta >= 180f) delta -= 360f;
        return from + partialTicks * delta;
    }

    // Opaque or alpha tested surfaces only: no glint, blob shadow or additive layers
    private static boolean opaque() {
        if (DisplayListManager.isRecording() || !GLSMDepthStencilAlpha.isEffectiveDepthMaskEnabled()) return false;
        if (GLSMBlend.isEffectiveBlendEnabled()) {
            // armour is drawn with plain blending on
            GLSMBlend.getEffectiveBlendState(blend);
            if (blend.getSrcRgb() != GL11.GL_SRC_ALPHA || blend.getDstRgb() != GL11.GL_ONE_MINUS_SRC_ALPHA) return false;
        }
        final ColorMask mask = GLSMBlend.getEffectiveColorMask(colorMask);
        return mask.red || mask.green || mask.blue;
    }

    private static void emit(ModelRenderer part, float scale, Matrix4fc m, Alpha alpha) {
        final List<ModelBox> boxes = part.cubeList;
        if (boxes == null || boxes.isEmpty()) return;
        final int id = SDLGPUGate.rayTracing().entityPart(m.m30(), m.m31(), m.m32(), drawingBlock);
        if (id < 0) return;
        for (int b = 0, n = boxes.size(); b < n; b++) {
            final ModelBox box = boxes.get(b);
            final TexturedQuad[] quads = quads(box);
            if (quads == null) continue;
            final int kept = alpha == null ? ALL_FACES : faces(alpha, box, quads);
            for (int f = 0; f < quads.length; f++) {
                if (f < 32 && (kept & (1 << f)) == 0) continue;
                final TexturedQuad quad = quads[f];
                if (quad == null || quad.vertexPositions == null || quad.vertexPositions.length < 4) continue;
                for (int c = 0; c < 4; c++) {
                    final PositionTextureVertex v = quad.vertexPositions[c];
                    if (v == null || v.vector3D == null) return;
                    final Vec3 p = v.vector3D;
                    final float x = (float) p.xCoord * scale, y = (float) p.yCoord * scale, z = (float) p.zCoord * scale;
                    corners[c * 3] = m.m00() * x + m.m10() * y + m.m20() * z + m.m30();
                    corners[c * 3 + 1] = m.m01() * x + m.m11() * y + m.m21() * z + m.m31();
                    corners[c * 3 + 2] = m.m02() * x + m.m12() * y + m.m22() * z + m.m32();
                }
                SDLGPUGate.rayTracing().entityQuad(id, corners, RtEntityAtlas.look(quad));
            }
        }
    }

    private static TexturedQuad[] quads(ModelBox box) {
        try {
            return (TexturedQuad[]) QUAD_LIST.get(box);
        } catch (IllegalAccessException e) {
            return null;
        }
    }

    // Bit per face with a texel the alpha test keeps
    private static int faces(Alpha alpha, ModelBox box, TexturedQuad[] quads) {
        int kept = alpha.faces.getInt(box);
        if (kept != Integer.MIN_VALUE) return kept;
        kept = ALL_FACES;
        for (int f = 0; f < Math.min(quads.length, 32); f++) {
            final TexturedQuad quad = quads[f];
            if (quad == null || quad.vertexPositions == null || quad.vertexPositions.length < 4) continue;
            float u0 = Float.MAX_VALUE, v0 = Float.MAX_VALUE, u1 = -Float.MAX_VALUE, v1 = -Float.MAX_VALUE;
            for (final PositionTextureVertex v : quad.vertexPositions) {
                if (v == null) continue;
                u0 = Math.min(u0, v.texturePositionX);
                u1 = Math.max(u1, v.texturePositionX);
                v0 = Math.min(v0, v.texturePositionY);
                v1 = Math.max(v1, v.texturePositionY);
            }
            final int x0 = Math.max(0, (int) Math.floor(u0 * alpha.width + 1e-3f)), x1 = Math.min(alpha.width, (int) Math.ceil(u1 * alpha.width - 1e-3f));
            final int y0 = Math.max(0, (int) Math.floor(v0 * alpha.height + 1e-3f)), y1 = Math.min(alpha.height, (int) Math.ceil(v1 * alpha.height - 1e-3f));
            // zero width side
            if (x1 <= x0 || y1 <= y0) continue;
            boolean any = false;
            for (int y = y0; y < y1 && !any; y++) {
                for (int x = x0; x < x1; x++) {
                    if ((alpha.alpha[y * alpha.width + x] & 0xFF) >= KEPT_ALPHA) {
                        any = true;
                        break;
                    }
                }
            }
            if (!any) kept &= ~(1 << f);
        }
        alpha.faces.put(box, kept);
        return kept;
    }

    // 0 without one, or when it is moved by a texture matrix
    private static int boundTexture() {
        if (!GLSMTextures.getTextures().getTextureUnitStates(0).isEnabled()) return 0;
        if (!MatrixHelper.isIdentity(GLSMTextures.getTextures().getTextureUnitMatrix(0))) return 0;
        return GLSMTextures.getBoundTextureForServerState(0);
    }

    // Null keeps every face
    private static Alpha boundAlpha() {
        return alpha(boundTexture());
    }

    private static Alpha alpha(int id) {
        if (id <= 0) return null;
        final TextureManager manager = Minecraft.getMinecraft().getTextureManager();
        Alpha known = textures.get(id);
        if (known != null) {
            // same texture as last time
            final boolean valid = known.texture != null ? glName(known.texture) == id : known.mapSize == manager.mapTextureObjects.size();
            if (valid) {
                // skin still downloading
                if (known.alpha == null && known.texture instanceof ThreadDownloadImageData download) {
                    final BufferedImage image = downloaded(download);
                    if (image == null) return null;
                    known = new Alpha(download, known.mapSize, image);
                    textures.put(id, known);
                }
                return known.alpha == null ? null : known;
            }
        }
        known = load(manager, id);
        textures.put(id, known);
        return known.alpha == null ? null : known;
    }

    // getGlTextureId would create one
    private static int glName(ITextureObject texture) {
        return texture instanceof AbstractTexture a ? a.glTextureId : texture.getGlTextureId();
    }

    // null until downloaded
    private static BufferedImage downloaded(ThreadDownloadImageData texture) {
        try {
            return (BufferedImage) DOWNLOADED.get(texture);
        } catch (IllegalAccessException e) {
            return null;
        }
    }

    private static Alpha load(TextureManager manager, int id) {
        final int size = manager.mapTextureObjects.size();
        for (final Object entry : manager.mapTextureObjects.entrySet()) {
            final Map.Entry<?, ?> e = (Map.Entry<?, ?>) entry;
            if (!(e.getValue() instanceof ITextureObject texture) || !(e.getKey() instanceof ResourceLocation location)) continue;
            if (glName(texture) != id) continue;
            BufferedImage image = null;
            try {
                if (texture instanceof ThreadDownloadImageData download) {
                    image = downloaded(download);
                } else {
                    try (InputStream in = Minecraft.getMinecraft().getResourceManager().getResource(location).getInputStream()) {
                        image = ImageIO.read(in);
                    }
                }
            } catch (Exception ignored) {
                // no image to read, keep every face
            }
            return new Alpha(texture, size, image);
        }
        return new Alpha(null, size, null);
    }
}
