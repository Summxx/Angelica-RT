package com.gtnewhorizons.angelica.client.gui;

import com.google.common.collect.ImmutableList;
import com.gtnewhorizons.angelica.Tags;
import com.gtnewhorizons.angelica.glsm.RenderSystem;
import com.gtnewhorizons.angelica.glsm.rt.RayTracing;
import com.gtnewhorizons.angelica.glsm.rt.RayTracingEngine;
import com.gtnewhorizons.angelica.glsm.rt.VkRtSettings;
import com.gtnewhorizons.angelica.rendering.celeritas.RtPack;
import com.gtnewhorizons.angelica.sdlgpu.SDLGPUGate;
import me.jellysquid.mods.sodium.client.gui.options.ActionOption;
import me.jellysquid.mods.sodium.client.gui.options.OptionFlag;
import me.jellysquid.mods.sodium.client.gui.options.OptionGroup;
import me.jellysquid.mods.sodium.client.gui.options.OptionImpact;
import me.jellysquid.mods.sodium.client.gui.options.OptionImpl;
import me.jellysquid.mods.sodium.client.gui.options.OptionPage;
import me.jellysquid.mods.sodium.client.gui.options.control.ControlValueFormatter;
import me.jellysquid.mods.sodium.client.gui.options.control.SliderControl;
import me.jellysquid.mods.sodium.client.gui.options.control.TickBoxControl;
import me.jellysquid.mods.sodium.client.gui.options.storage.OptionStorage;
import net.coderbot.iris.Iris;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiScreen;
import net.minecraft.client.resources.I18n;
import net.minecraft.util.EnumChatFormatting;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;

public final class RayTracingOptionPages {
    private static final String KEY = RayTracing.KEY;
    private static final Storage storage = new Storage();
    private static final String[] AT_LAUNCH = { KEY, RayTracing.RANGE_KEY };

    private RayTracingOptionPages() {}

    public static String pageName() {
        return I18n.format("options.angelica.vkrt.page");
    }

    public static OptionPage rayTracing() {
        final boolean sdl = SDLGPUGate.isActive();
        final OptionGroup.Builder about = OptionGroup.createBuilder()
            .add(ActionOption.text(I18n.format("options.angelica.vkrt.about"), I18n.format("options.angelica.vkrt.about.tooltip")))
            .add(ActionOption.text(I18n.format("options.angelica.vkrt.needs"), I18n.format("options.angelica.vkrt.needs.tooltip")));

        final OptionGroup.Builder status = OptionGroup.createBuilder()
            .add(ActionOption.label(I18n.format("options.angelica.vkrt.status"), I18n.format("options.angelica.vkrt.status.tooltip"), statusLabel(sdl)))
            .add(ActionOption.label(I18n.format("options.angelica.vkrt.gpu"), I18n.format("options.angelica.vkrt.gpu.tooltip"), RayTracingOptionPages::gpuLabel))
            .add(ActionOption.label(I18n.format("options.angelica.vkrt.pack"), I18n.format("options.angelica.vkrt.pack.tooltip"), RayTracingOptionPages::packLabel))
            .add(ActionOption.label(I18n.format("options.angelica.vkrt.asks"), I18n.format("options.angelica.vkrt.asks.tooltip"), RayTracingOptionPages::asksLabel));

        final OptionGroup.Builder scene = OptionGroup.createBuilder()
            .add(stats("terrain", RayTracing.PACK_TRACES))
            .add(stats("entities", RayTracing.PACK_ENTITIES))
            .add(stats("lights", RayTracing.PACK_LIGHTS))
            .add(stats("area", RayTracing.PACK_AREA))
            .add(stats("dynamic", RayTracing.PACK_DYNAMIC))
            .add(ActionOption.label(I18n.format("options.angelica.vkrt.times"), I18n.format("options.angelica.vkrt.times.tooltip"), () -> orDash(SDLGPUGate.rayTracing().buildTimes())));

        final OptionGroup.Builder reload = OptionGroup.createBuilder()
            .add(action("reloadpack", RayTracingOptionPages::reloadPack, () -> Iris.getCurrentPack().isPresent()))
            .add(action("rebuild", () -> Minecraft.getMinecraft().renderGlobal.loadRenderers(), () -> Minecraft.getMinecraft().theWorld != null))
            .add(action("report", () -> GuiScreen.setClipboardString(report()), () -> sdl));

        final OptionGroup.Builder device = OptionGroup.createBuilder()
            .add(onOff(KEY, false, "enable", OptionImpact.LOW, true, sdl));

        final OptionGroup.Builder allowed = OptionGroup.createBuilder()
            .add(onOff(RayTracing.ENTITIES_KEY, true, "entities", OptionImpact.LOW, false, sdl))
            .add(slider(KEY + ".entities.hz", "entityrate", 0, 120, 10, 60, v -> v == 0 ? I18n.format("options.angelica.vkrt.entityrate.every") : v + " Hz", OptionImpact.LOW, false, sdl))
            .add(onOff(RayTracing.GLASS_KEY, true, "glass", OptionImpact.LOW, false, sdl));

        final OptionGroup.Builder lights = OptionGroup.createBuilder()
            .add(slider(RayTracing.RANGE_KEY, "range", 64, 256, 32, 192, v -> v + " " + I18n.format("options.angelica.vkrt.blocks"), OptionImpact.MEDIUM, true, sdl))
            .add(slider(RayTracing.LIGHTS_MAX_KEY, "lightsmax", 1024, 65536, 1024, 32768, ControlValueFormatter.number(), OptionImpact.MEDIUM, false, sdl))
            .add(slider(RayTracing.AREA_CELL_KEY, "areacell", 8, 64, 8, 32, ControlValueFormatter.number(), OptionImpact.MEDIUM, false, sdl));

        final OptionGroup.Builder debug = OptionGroup.createBuilder()
            .add(onOff(RayTracing.DEBUG_KEY, false, "debug", OptionImpact.LOW, false, sdl));

        return new OptionPage(pageName(), ImmutableList.of(about.build(), status.build(), device.build(), scene.build(), reload.build(), debug.build(), allowed.build(), lights.build()));
    }

    private static ActionOption stats(String name, int part) {
        return ActionOption.label(I18n.format("options.angelica.vkrt.stats." + name), I18n.format("options.angelica.vkrt.stats.tooltip"),
            () -> orDash(SDLGPUGate.rayTracing().stats(part)));
    }

    private static String orDash(String text) {
        return text == null ? EnumChatFormatting.GRAY + "-" : text;
    }

    private static ActionOption action(String name, Runnable run, BooleanSupplier available) {
        final String key = "options.angelica.vkrt." + name;
        return new ActionOption(I18n.format(key), I18n.format(key + ".tooltip"), () -> I18n.format(key + ".button"), run, available);
    }

    private static void reloadPack() {
        try {
            Iris.reload();
        } catch (IOException e) {
            Iris.logger.error("Could not reload the shader pack", e);
        }
    }

    // Always in English, and without the user name in the paths of an error
    private static String report() {
        final RayTracingEngine rt = SDLGPUGate.rayTracing();
        final StringBuilder text = new StringBuilder("Angelica " + Tags.VERSION + ", " + System.getProperty("os.name") + " " + System.getProperty("os.version")
            + ", Java " + System.getProperty("java.version") + "\n" + rt.report());
        text.append("\nPack: ").append(Iris.getCurrentPack().isPresent() ? Iris.getCurrentPackName() : "none");
        line(text, "Terrain", rt.stats(RayTracing.PACK_TRACES));
        line(text, "Entities", rt.stats(RayTracing.PACK_ENTITIES));
        line(text, "Light grid", rt.stats(RayTracing.PACK_LIGHTS));
        line(text, "Area lights", rt.stats(RayTracing.PACK_AREA));
        line(text, "Bounce light", rt.stats(RayTracing.PACK_BOUNCE));
        line(text, "Stored light", rt.stats(RayTracing.PACK_STORED));
        line(text, "Moving lights", rt.stats(RayTracing.PACK_DYNAMIC));
        line(text, "Per frame", rt.buildTimes());
        line(text, "Game", Minecraft.getMinecraft().debug);
        return text.toString().replace(System.getProperty("user.home"), "~");
    }

    private static void line(StringBuilder text, String name, String value) {
        if (value != null) text.append('\n').append(name).append(": ").append(value);
    }

    private static OptionImpl<Storage, Boolean> onOff(String key, boolean def, String name, OptionImpact impact, boolean restart, boolean usable) {
        return OptionImpl.createBuilder(Boolean.class, storage)
            .setName(I18n.format("options.angelica.vkrt." + name))
            .setTooltip(tooltip(name, key, restart))
            .setControl(TickBoxControl::new)
            .setBinding((s, value) -> VkRtSettings.set(key, value == def ? null : value ? "true" : "off"), s -> def ? RayTracing.on(key) : Boolean.getBoolean(key))
            .setImpact(impact)
            .setEnabled(usable && !VkRtSettings.lockedByJvm(key))
            .setFlags(restart ? new OptionFlag[] { OptionFlag.REQUIRES_GAME_RESTART } : new OptionFlag[0])
            .build();
    }

    private static OptionImpl<Storage, Integer> slider(String key, String name, int min, int max, int step, int def,
                                                       ControlValueFormatter format, OptionImpact impact, boolean restart, boolean usable) {
        return OptionImpl.createBuilder(Integer.class, storage)
            .setName(I18n.format("options.angelica.vkrt." + name))
            .setTooltip(tooltip(name, key, restart))
            .setControl(o -> new SliderControl(o, min, max, step, format))
            .setBinding((s, value) -> VkRtSettings.set(key, value == def ? null : String.valueOf(value)), s -> RayTracing.setting(key, def, min, max))
            .setImpact(impact)
            .setEnabled(usable && !VkRtSettings.lockedByJvm(key))
            .setFlags(restart ? new OptionFlag[] { OptionFlag.REQUIRES_GAME_RESTART } : new OptionFlag[0])
            .build();
    }

    private static String tooltip(String name, String key, boolean restart) {
        String text = I18n.format("options.angelica.vkrt." + name + ".tooltip");
        if (restart) text += " " + I18n.format("options.angelica.vkrt.restart");
        if (VkRtSettings.lockedByJvm(key)) text += " " + EnumChatFormatting.YELLOW + I18n.format("options.angelica.vkrt.locked", "-D" + key + "=" + VkRtSettings.get(key, "")) + EnumChatFormatting.RESET;
        return text;
    }

    private static Supplier<String> statusLabel(boolean usable) {
        return () -> {
            if (!usable) return EnumChatFormatting.GRAY + I18n.format("options.angelica.vkrt.status.needsSdl");
            if (pendingRestart()) return EnumChatFormatting.YELLOW + I18n.format("options.angelica.status.restart");
            if (SDLGPUGate.rayTracing().active()) return status();
            if (RayTracing.requested()) return EnumChatFormatting.RED + I18n.format("options.angelica.vkrt.status.unavailable");
            return EnumChatFormatting.GRAY + I18n.format("options.angelica.vkrt.status.off");
        };
    }

    static String status() {
        if ((RtPack.mode() & RayTracing.PACK_TRACES) != 0) return I18n.format("options.angelica.vkrt.status.pack");
        return EnumChatFormatting.GRAY + I18n.format("options.angelica.vkrt.status.waiting");
    }

    private static String gpuLabel() {
        if (RenderSystem.isOpenGL()) return EnumChatFormatting.GRAY + I18n.format("options.angelica.vkrt.gpu.opengl");
        final String gpu = SDLGPUGate.rayTracing().gpuName();
        if (gpu == null) return EnumChatFormatting.GRAY + "-";
        if (SDLGPUGate.rayTracing().active()) return gpu + " · " + I18n.format("options.angelica.vkrt.gpu.rt");
        if (!RayTracing.requested()) return EnumChatFormatting.GRAY + gpu;
        return EnumChatFormatting.RED + gpu + " · " + I18n.format("options.angelica.vkrt.gpu.nort");
    }

    private static String packLabel() {
        if (Iris.getCurrentPack().isEmpty()) return EnumChatFormatting.GRAY + I18n.format("options.angelica.vkrt.pack.none");
        final String name = Iris.getCurrentPackName();
        if ((RtPack.requested() & RayTracing.PACK_TRACES) == 0) return EnumChatFormatting.GRAY + name + " · " + I18n.format("options.angelica.vkrt.pack.plain");
        return name;
    }

    private static String asksLabel() {
        final int requested = RtPack.requested();
        if ((requested & RayTracing.PACK_TRACES) == 0) return EnumChatFormatting.GRAY + "-";
        final int allowed = RayTracing.allowed(requested);
        final List<String> parts = new ArrayList<>();
        parts.add(I18n.format("options.angelica.vkrt.asks.terrain"));
        if ((requested & RayTracing.PACK_LIGHTS) != 0) parts.add(I18n.format("options.angelica.vkrt.asks.lights"));
        if ((requested & RayTracing.PACK_LIGHTS) != 0 && RtPack.listsLightIds()) parts.add(I18n.format("options.angelica.vkrt.asks.ids"));
        if ((requested & RayTracing.PACK_AREA) != 0) parts.add(I18n.format("options.angelica.vkrt.asks.area"));
        if ((requested & RayTracing.PACK_DYNAMIC) != 0) parts.add(I18n.format("options.angelica.vkrt.asks.dynamic"));
        if ((requested & RayTracing.PACK_GLASS) != 0) parts.add(asked("glass", (allowed & RayTracing.PACK_GLASS) != 0));
        if ((requested & RayTracing.PACK_ENTITIES) != 0) parts.add(asked("entities", (allowed & RayTracing.PACK_ENTITIES) != 0));
        return String.join(", ", parts);
    }

    private static String asked(String name, boolean allowed) {
        final String text = I18n.format("options.angelica.vkrt.asks." + name);
        return allowed ? text : EnumChatFormatting.GRAY + text + " (" + I18n.format("options.angelica.vkrt.asks.off") + ")" + EnumChatFormatting.RESET;
    }

    private static boolean pendingRestart() {
        for (final String key : AT_LAUNCH) {
            if (!VkRtSettings.get(key, "").equals(VkRtSettings.atStart(key, ""))) return true;
        }
        return false;
    }

    private static final class Storage implements OptionStorage<Storage> {
        @Override
        public Storage getData() {
            return this;
        }

        @Override
        public void save() {
            VkRtSettings.save();
        }
    }
}
