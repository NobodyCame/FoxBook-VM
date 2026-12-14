package dev.fabriclinuxvm.vm;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.Properties;

/** Per-instance preferences for FoxBook VM. */
public final class FoxBookSettings {
    public enum CloseAction { SLEEP, SHUTDOWN, NOTHING }

    private final Path file;
    private int diskGiB = 32;
    private int memoryMiB = 2560;
    private int vcpus = 2;
    private int frameThickness = 3;
    private CloseAction closeAction = CloseAction.SLEEP;
    private boolean autoStartFromNotebook = true;
    private int shutdownWaitSeconds = 60;
    private String selectedIso = "";
    private String diskDirectory = "";

    private FoxBookSettings(Path file) {
        this.file = file;
    }

    public static FoxBookSettings load(Path dataDirectory) {
        FoxBookSettings settings = new FoxBookSettings(dataDirectory.resolve("settings.properties"));
        if (!Files.isRegularFile(settings.file)) return settings;

        Properties values = new Properties();
        try (InputStream input = Files.newInputStream(settings.file)) {
            values.load(input);
            settings.diskGiB = clamp(parseInt(values, "diskGiB", settings.diskGiB), 8, 256);
            settings.memoryMiB = clamp(parseInt(values, "memoryMiB", settings.memoryMiB), 1024, 8192);
            settings.vcpus = clamp(parseInt(values, "vcpus", settings.vcpus), 1, 6);
            settings.frameThickness = clamp(parseInt(values, "frameThickness", settings.frameThickness), 1, 8);
            settings.autoStartFromNotebook = Boolean.parseBoolean(values.getProperty("autoStartFromNotebook", "true"));
            settings.shutdownWaitSeconds = clamp(parseInt(values, "shutdownWaitSeconds", settings.shutdownWaitSeconds), 15, 180);
            settings.selectedIso = values.getProperty("selectedIso", "").trim();
            settings.diskDirectory = values.getProperty("diskDirectory", "").trim();
            try {
                settings.closeAction = CloseAction.valueOf(values.getProperty("closeAction", "SLEEP"));
            } catch (IllegalArgumentException ignored) {
                settings.closeAction = CloseAction.SLEEP;
            }
        } catch (IOException ignored) {
            // Corrupt or unreadable preferences fall back to safe defaults.
        }
        return settings;
    }

    public synchronized void save() throws IOException {
        Files.createDirectories(file.getParent());
        Properties values = new Properties();
        values.setProperty("diskGiB", Integer.toString(diskGiB));
        values.setProperty("memoryMiB", Integer.toString(memoryMiB));
        values.setProperty("vcpus", Integer.toString(vcpus));
        values.setProperty("frameThickness", Integer.toString(frameThickness));
        values.setProperty("closeAction", closeAction.name());
        values.setProperty("autoStartFromNotebook", Boolean.toString(autoStartFromNotebook));
        values.setProperty("shutdownWaitSeconds", Integer.toString(shutdownWaitSeconds));
        values.setProperty("selectedIso", selectedIso);
        values.setProperty("diskDirectory", diskDirectory);

        Path temporary = file.resolveSibling(file.getFileName() + ".tmp");
        try (OutputStream output = Files.newOutputStream(temporary)) {
            values.store(output, "FoxBook VM settings");
        }
        try {
            Files.move(temporary, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } catch (AtomicMoveNotSupportedException ignored) {
            Files.move(temporary, file, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    public int diskGiB() { return diskGiB; }
    public int memoryMiB() { return memoryMiB; }
    public int vcpus() { return vcpus; }
    public int frameThickness() { return frameThickness; }
    public CloseAction closeAction() { return closeAction; }
    public boolean autoStartFromNotebook() { return autoStartFromNotebook; }
    public int shutdownWaitSeconds() { return shutdownWaitSeconds; }
    public String selectedIso() { return selectedIso; }
    public String diskDirectory() { return diskDirectory; }

    public void setDiskGiB(int value) { diskGiB = clamp(value, 8, 256); }
    public void setMemoryMiB(int value) { memoryMiB = clamp(value, 1024, 8192); }
    public void setVcpus(int value) { vcpus = clamp(value, 1, 6); }
    public void setFrameThickness(int value) { frameThickness = clamp(value, 1, 8); }
    public void setCloseAction(CloseAction value) { closeAction = value == null ? CloseAction.SLEEP : value; }
    public void setAutoStartFromNotebook(boolean value) { autoStartFromNotebook = value; }
    public void setShutdownWaitSeconds(int value) { shutdownWaitSeconds = clamp(value, 15, 180); }
    public void setSelectedIso(String value) { selectedIso = value == null ? "" : value.trim(); }
    public void setDiskDirectory(String value) { diskDirectory = value == null ? "" : value.trim(); }

    private static int parseInt(Properties values, String name, int fallback) {
        try { return Integer.parseInt(values.getProperty(name, Integer.toString(fallback))); }
        catch (NumberFormatException ignored) { return fallback; }
    }

    private static int clamp(int value, int minimum, int maximum) {
        return Math.max(minimum, Math.min(maximum, value));
    }
}
