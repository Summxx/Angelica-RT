package com.gtnewhorizons.angelica.mixins.early.angelica.textures;

import com.gtnewhorizons.angelica.rendering.ImagePixels;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import net.minecraft.client.renderer.texture.TextureUtil;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Constant;
import org.spongepowered.asm.mixin.injection.ModifyConstant;

import java.awt.image.BufferedImage;

@Mixin(TextureUtil.class)
public abstract class MixinTextureUtil_FastPixels {
    // The array between the picture and the upload: as large as the picture, not always 16 MB
    @ModifyConstant(method = "uploadTextureImageSubImpl", constant = @Constant(intValue = 4194304))
    private static int angelica$noMoreThanNeeded(int most, BufferedImage image, int x, int y, boolean blurred, boolean clamped) {
        return Math.min(most, image.getWidth() * image.getHeight());
    }

    @WrapOperation(method = "uploadTextureImageSubImpl", at = @At(value = "INVOKE", target = "Ljava/awt/image/BufferedImage;getRGB(IIII[III)[I"))
    private static int[] angelica$allPixelsAtOnce(BufferedImage image, int x, int y, int width, int height, int[] out, int offset, int stride, Operation<int[]> original) {
        return ImagePixels.read(image, x, y, width, height, out, offset, stride) ? out : original.call(image, x, y, width, height, out, offset, stride);
    }
}
