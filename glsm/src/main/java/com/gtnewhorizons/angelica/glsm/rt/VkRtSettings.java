package com.gtnewhorizons.angelica.glsm.rt;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.HashSet;
import java.util.Properties;
import java.util.Set;
import java.util.TreeMap;

/** Settings of the Ray Tracing Dev page, kept in config/angelica-vkrt.properties. JVM arguments win. */
public final class VkRtSettings {
    private static final Logger LOG = LogManager.getLogger("Angelica-VKRT");
    public static final String FILE_NAME = "angelica-vkrt.properties";
    private static final File FILE = new File("config", FILE_NAME);
    private static final Set<String> fromJvm = new HashSet<>();
    private static final Properties saved = new Properties();
    // what this session started with
    private static final Properties atStart = new Properties();
    private static boolean loaded;

    private VkRtSettings() {}

    public static synchronized void load() {
        if (loaded) return;
        loaded = true;
        for (final String name : System.getProperties().stringPropertyNames()) {
            if (name.equals(RayTracing.KEY) || name.startsWith(RayTracing.KEY + ".")) fromJvm.add(name);
        }
        if (FILE.isFile()) {
            try (InputStream in = new FileInputStream(FILE)) {
                saved.load(in);
            } catch (IOException | IllegalArgumentException e) {
                LOG.warn("settings: could not read {}: {}", FILE, e.toString());
            }
        }
        for (final String name : saved.stringPropertyNames()) {
            if (!fromJvm.contains(name) && (name.equals(RayTracing.KEY) || name.startsWith(RayTracing.KEY + "."))) {
                System.setProperty(name, saved.getProperty(name).trim());
            }
        }
        for (final String name : System.getProperties().stringPropertyNames()) {
            if (name.equals(RayTracing.KEY) || name.startsWith(RayTracing.KEY + ".")) atStart.setProperty(name, System.getProperty(name));
        }
    }

    // Set by a JVM argument, the page can't change it
    public static boolean lockedByJvm(String key) {
        load();
        return fromJvm.contains(key);
    }

    public static String get(String key, String def) {
        load();
        final String value = System.getProperty(key);
        return value == null ? def : value.trim();
    }

    public static String atStart(String key, String def) {
        load();
        final String value = atStart.getProperty(key);
        return value == null ? def : value.trim();
    }

    // null goes back to the default
    public static synchronized void set(String key, String value) {
        load();
        if (fromJvm.contains(key)) return;
        if (value == null) {
            System.clearProperty(key);
            saved.remove(key);
        } else {
            System.setProperty(key, value);
            saved.setProperty(key, value);
        }
    }

    public static synchronized void save() {
        load();
        final File dir = FILE.getAbsoluteFile().getParentFile();
        final File part = new File(dir, FILE_NAME + ".part");
        try {
            if (!dir.isDirectory() && !dir.mkdirs()) throw new IOException("cannot create " + dir);
            final StringBuilder text = new StringBuilder("# Ray tracing settings (SDL GPU, Vulkan). Same keys as the -Dangelica.vkrt.* JVM arguments, which win over this file.\n");
            for (final var entry : new TreeMap<>(saved).entrySet()) {
                text.append(escape(entry.getKey().toString())).append('=').append(escape(entry.getValue().toString())).append('\n');
            }
            try (OutputStream out = new FileOutputStream(part)) {
                out.write(text.toString().getBytes(java.nio.charset.StandardCharsets.ISO_8859_1));
            }
            Files.move(part.toPath(), FILE.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (IOException e) {
            LOG.warn("settings: could not write {}: {}", FILE, e.toString());
        }
    }

    private static String escape(String text) {
        final StringBuilder out = new StringBuilder(text.length());
        for (int i = 0; i < text.length(); i++) {
            final char c = text.charAt(i);
            if (c == '\\' || c == '=' || c == ':' || c == '#' || c == '!' || c == ' ') out.append('\\');
            out.append(c);
        }
        return out.toString();
    }
}
