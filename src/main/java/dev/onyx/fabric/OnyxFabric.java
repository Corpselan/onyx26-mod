package dev.onyx.fabric;

import com.mojang.blaze3d.systems.GpuDevice;
import com.mojang.blaze3d.systems.RenderSystem;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.Locale;
import net.fabricmc.api.ClientModInitializer;
import net.minecraft.client.Minecraft;
import net.minecraft.client.OptionInstance;
import net.minecraft.client.PreferredGraphicsApi;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Fabric wrapper that loads the native Onyx client (onyx.dll) into the game.
 *
 * Onyx checks for the Vulkan renderer only once, right after the DLL is loaded, so it must not be
 * loaded too early. This waits until Minecraft reports that the first resource load has finished
 * (the main menu is up), checks the renderer is Vulkan, then extracts the DLL and loads it. That is
 * the same moment a manual injection is meant to happen.
 *
 * Fabric runs client mods after Minecraft has read options.txt but before it picks the graphics
 * API, so a preferred API of OpenGL is switched to Vulkan here and takes effect on this launch.
 * A marker file guards against crash loops: it is written when the switch is made and removed once
 * the game reaches the menu on Vulkan. If it is still there on the next launch, that Vulkan
 * startup never finished, so the mod stops switching and Minecraft's own fallback takes over.
 * Launch with -Donyx.keepGraphicsApi=true to never touch the setting.
 */
public final class OnyxFabric implements ClientModInitializer {
    private static final Logger LOG = LoggerFactory.getLogger("Onyx");
    private static final String LIBRARY = "/native/onyx.dll";
    private static final String BRIDGE = "dev.onyx.bridge.NativeBridge";
    private static final String VULKAN_MARKER = "config/onyx/vulkan-switch.pending";

    @Override
    public void onInitializeClient() {
        if (!System.getProperty("os.name", "").toLowerCase(Locale.ROOT).startsWith("windows")) {
            LOG.warn("This Onyx build only contains a Windows DLL; not loading.");
            return;
        }
        preferVulkan();
        Thread loader = new Thread(OnyxFabric::waitAndLoad, "Onyx loader");
        loader.setDaemon(true);
        loader.start();
    }

    // System.load is a restricted method; Minecraft's launch arguments already pass --enable-native-access=ALL-UNNAMED.
    @SuppressWarnings("restricted")
    private static void waitAndLoad() {
        try {
            Minecraft minecraft;
            while ((minecraft = Minecraft.getInstance()) == null || !minecraft.isGameLoadFinished()) Thread.sleep(250);

            GpuDevice device = RenderSystem.tryGetDevice();
            String backend = device == null ? "unknown" : device.getDeviceInfo().backendName();
            if (backend == null || !backend.toLowerCase(Locale.ROOT).contains("vulkan")) {
                LOG.error("Minecraft is using the {} renderer. Onyx needs Vulkan: Options > Video Settings > "
                        + "Graphics API > Vulkan, then restart the game.", backend);
                return;
            }
            Files.deleteIfExists(marker(minecraft));
            if (alreadyLoaded()) {
                LOG.warn("Onyx is already running in this game (was it injected by hand?); not loading a second copy.");
                return;
            }

            Thread.sleep(500);
            Path dll = extract();
            System.load(dll.toString());
            LOG.info("Loaded {}", dll);

            for (int i = 0; i < 40 && !alreadyLoaded(); ++i) Thread.sleep(250);
            if (alreadyLoaded()) LOG.info("Onyx is running. Press Right Shift to open the menu.");
            else LOG.error("onyx.dll was loaded but did not start. The game's console output has the [onyx] lines that say why.");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (Throwable e) {
            LOG.error("Could not load Onyx", e);
        }
    }

    /** Switches a preferred graphics API of OpenGL to Vulkan before Minecraft creates its renderer. */
    private static void preferVulkan() {
        if (Boolean.getBoolean("onyx.keepGraphicsApi")) return;
        try {
            Minecraft minecraft = Minecraft.getInstance();
            if (minecraft == null || minecraft.options == null) {
                LOG.warn("Minecraft options are not loaded yet; cannot switch the graphics API to Vulkan.");
                return;
            }
            OptionInstance<PreferredGraphicsApi> option = minecraft.options.preferredGraphicsBackend();
            if (option.get() != PreferredGraphicsApi.OPENGL) return;

            Path marker = marker(minecraft);
            if (Files.exists(marker)) {
                LOG.warn("The last launch after switching to Vulkan did not reach the main menu, so the graphics API "
                        + "stays on OpenGL. To try Vulkan again, pick it in Video Settings or delete {}.", marker);
                return;
            }
            Files.createDirectories(marker.getParent());
            Files.writeString(marker, "Onyx switched the graphics API from OpenGL to Vulkan and is waiting for the "
                    + "game to reach the main menu.\n");
            option.set(PreferredGraphicsApi.VULKAN);
            minecraft.options.save();
            LOG.info("Switched the graphics API from OpenGL to Vulkan (Onyx needs Vulkan).");
        } catch (Throwable e) {
            LOG.error("Could not switch the graphics API to Vulkan", e);
        }
    }

    private static Path marker(Minecraft minecraft) {
        return minecraft.gameDirectory.toPath().resolve(VULKAN_MARKER);
    }

    /** Onyx defines its bridge classes in the game's class loader when it starts. */
    private static boolean alreadyLoaded() {
        try {
            Class.forName(BRIDGE, false, Minecraft.class.getClassLoader());
            return true;
        } catch (ClassNotFoundException | LinkageError e) {
            return false;
        }
    }

    /** Copies the DLL out of the jar to %APPDATA%\Onyx\bin, named by its hash so versions never clash. */
    private static Path extract() throws Exception {
        byte[] bytes;
        try (InputStream in = OnyxFabric.class.getResourceAsStream(LIBRARY)) {
            if (in == null) throw new IOException("onyx.dll is missing from the mod jar");
            bytes = in.readAllBytes();
        }
        MessageDigest sha = MessageDigest.getInstance("SHA-256");
        byte[] digest = sha.digest(bytes);

        String appdata = System.getenv("APPDATA");
        Path base = appdata != null && !appdata.isBlank()
                ? Path.of(appdata) : Path.of(System.getProperty("user.home"), "AppData", "Roaming");
        Path dir = base.resolve("Onyx").resolve("bin");
        Files.createDirectories(dir);
        Path target = dir.resolve("onyx-" + HexFormat.of().formatHex(digest, 0, 8) + ".dll");

        if (Files.isRegularFile(target)
                && Arrays.equals(digest, MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(target)))) {
            return target;
        }
        Path temp = Files.createTempFile(dir, "onyx-", ".tmp");
        try {
            Files.write(temp, bytes);
            try {
                Files.move(temp, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } catch (IOException atomicFailed) {
                Files.move(temp, target, StandardCopyOption.REPLACE_EXISTING);
            }
        } finally {
            Files.deleteIfExists(temp);
        }
        return target;
    }
}
