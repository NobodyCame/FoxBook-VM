package dev.fabriclinuxvm.vm;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;

/** Owns VM lifecycle; user disk and preferences remain in the instance folder. */
public final class VmController {
    private static final Logger LOGGER = LoggerFactory.getLogger("FoxBook VM");
    private QemuProcessBackend backend;
    private Path dataDirectory;
    private FoxBookSettings settings;
    private SpiceEmbeddedViewer spiceViewer;
    private volatile String lifecycleStatus = "VM stopped";

    public synchronized void configure(Path minecraftRunDirectory) {
        Path nextDirectory = minecraftRunDirectory.resolve("fabric-linux-vm").toAbsolutePath().normalize();
        if (nextDirectory.equals(dataDirectory) && settings != null) return;
        dataDirectory = nextDirectory;
        settings = FoxBookSettings.load(dataDirectory);
    }

    public synchronized Path dataDirectory() { return dataDirectory; }
    public synchronized FoxBookSettings settings() {
        if (settings == null) settings = FoxBookSettings.load(Path.of("fabric-linux-vm"));
        return settings;
    }
    public synchronized Path diskPath() {
        String custom = settings().diskDirectory();
        if (!custom.isBlank()) return Path.of(custom).toAbsolutePath().normalize().resolve("arch-linux.qcow2");
        return dataDirectory == null ? Path.of("fabric-linux-vm", "arch-linux.qcow2") : dataDirectory.resolve("arch-linux.qcow2");
    }
    public synchronized Path diskDirectory() { return diskPath().getParent(); }
    public synchronized void setDiskDirectory(Path directory) throws IOException {
        settings().setDiskDirectory(directory.toAbsolutePath().normalize().toString());
        settings().save();
    }
    public boolean diskExists() { return Files.isRegularFile(diskPath()); }
    public Path selectedIso() {
        String path = settings().selectedIso();
        return path.isBlank() ? null : Path.of(path);
    }
    public void setSelectedIso(Path iso) {
        settings().setSelectedIso(iso == null ? "" : iso.toAbsolutePath().normalize().toString());
        saveSettingsQuietly();
    }
    public String lifecycleStatus() { return lifecycleStatus; }
    public synchronized boolean usingSoftwareEmulation() { return backend != null && "tcg".equals(backend.accelerator()); }
    public synchronized boolean isVmRunning() { return backend != null && backend.isRunning(); }
    public synchronized boolean isVmPaused() { return backend != null && backend.isRunning() && backend.isPaused(); }

    public synchronized SpiceEmbeddedViewer openDisplayViewer() throws VmBackend.VmException {
        if (!isVmRunning()) throw new VmBackend.VmException("QEMU is not running");
        if (spiceViewer != null) return spiceViewer;
        if (dataDirectory == null) throw new VmBackend.VmException("VM directory is not configured");
        long sdlWindow = net.minecraft.client.Minecraft.getInstance().getWindow().handle();
        int properties = org.lwjgl.sdl.SDLVideo.SDL_GetWindowProperties(sdlWindow);
        long minecraftWindow = org.lwjgl.sdl.SDLProperties.SDL_GetPointerProperty(properties,
                org.lwjgl.sdl.SDLVideo.SDL_PROP_WINDOW_WIN32_HWND_POINTER, 0L);
        if (minecraftWindow == 0) throw new VmBackend.VmException("Could not get the Minecraft Windows window handle");
        SpiceEmbeddedViewer viewer = new SpiceEmbeddedViewer(dataDirectory, backend.spicePort(), minecraftWindow);
        QemuProcessBackend activeBackend = backend;
        viewer.setQemuAliveProbe(activeBackend::isRunning);
        viewer.setGuestStateProbe(() -> {
            if (!activeBackend.isRunning()) return true;
            try { return activeBackend.isGuestShuttingDown(); }
            catch (VmBackend.VmException ignored) { return false; }
        });
        viewer.setGuestStoppedCallback(() -> {
            synchronized (VmController.this) {
                if (spiceViewer == viewer) spiceViewer = null;
            }
        });
        spiceViewer = viewer;
        viewer.start();
        return viewer;
    }

    public synchronized SpiceEmbeddedViewer displayViewer() { return spiceViewer; }

    public synchronized void closeDisplayViewer() {
        if (spiceViewer != null) {
            spiceViewer.close();
            spiceViewer = null;
        }
    }

    public void saveSettings() throws IOException {
        settings().save();
    }

    public void createDisk(int capacityGiB) throws VmBackend.VmException {
        requireConfigured();
        settings().setDiskGiB(capacityGiB);
        saveSettingsForVm();
        if (capacityGiB < 8 || capacityGiB > 256)
            throw new VmBackend.VmException("Disk capacity must be 8–256 GiB");
        BundledQemu bundle = BundledQemu.install(dataDirectory);
        new QemuDiskManager(bundle.imageTool()).create(diskPath(), capacityGiB + "G");
        lifecycleStatus = "Virtual disk created";
    }

    public synchronized void startInstall(Path iso, int diskGiB, int memoryMiB, int vcpus)
            throws VmBackend.VmException {
        requireConfigured();
        if (backend != null && backend.isRunning()) throw new VmBackend.VmException("VM is already running");
        if (iso == null || !Files.isRegularFile(iso)) throw new VmBackend.VmException("Installer ISO does not exist");
        FoxBookSettings current = settings();
        current.setDiskGiB(diskGiB);
        current.setMemoryMiB(memoryMiB);
        current.setVcpus(vcpus);
        current.setSelectedIso(iso.toAbsolutePath().normalize().toString());
        saveSettingsForVm();

        Path disk = diskPath();
        BundledQemu bundle = BundledQemu.install(dataDirectory);
        if (!Files.exists(disk)) new QemuDiskManager(bundle.imageTool()).create(disk, current.diskGiB() + "G");
        Path[] firmware = firmwareFiles(bundle);
        QemuConfig qemuConfig = new QemuConfig(
                bundle.systemEmulator(), disk, iso, firmware[0], firmware[1], dataDirectory,
                current.memoryMiB(), current.vcpus(), 1280, 800, true, true);
        backend = new QemuProcessBackend(qemuConfig);
        backend.start(new VmBackend.VmConfig(disk, current.memoryMiB(), current.vcpus(), 1280, 800));
        lifecycleStatus = backend.accelerator().equals("tcg")
                ? "WHPX выключен или недоступен; VM работает в медленном программном режиме TCG"
                : "Installer started";
    }

    public synchronized void startInstalledSystem(int memoryMiB, int vcpus) throws VmBackend.VmException {
        requireConfigured();
        if (backend != null && backend.isRunning()) {
            backend.ensureVmRunning();
            return;
        }
        Path disk = diskPath();
        if (!Files.isRegularFile(disk)) throw new VmBackend.VmException("First setup required: create a VM disk and select an installer ISO");
        settings().setMemoryMiB(memoryMiB);
        settings().setVcpus(vcpus);
        saveSettingsForVm();
        BundledQemu bundle = BundledQemu.install(dataDirectory);
        Path[] firmware = firmwareFiles(bundle);
        backend = new QemuProcessBackend(new QemuConfig(bundle.systemEmulator(), disk, null,
                firmware[0], firmware[1], dataDirectory, settings().memoryMiB(), settings().vcpus(),
                1280, 800, true, false));
        backend.start(new VmBackend.VmConfig(disk, settings().memoryMiB(), settings().vcpus(), 1280, 800));
        lifecycleStatus = backend.accelerator().equals("tcg")
                ? "WHPX выключен или недоступен; VM работает в медленном программном режиме TCG"
                : "Linux started from the VM disk";
    }

    /** Starts a stopped VM, or resumes a paused VM, when the notebook is used. */
    public synchronized void startOrResumeFromNotebook() throws VmBackend.VmException {
        if (backend != null && backend.isRunning()) {
            backend.ensureVmRunning();
            lifecycleStatus = "VM resumed";
            return;
        }
        startInstalledSystem(settings().memoryMiB(), settings().vcpus());
    }

    public synchronized void closeLaptop() throws VmBackend.VmException {
        closeDisplayViewer();
        if (!isVmRunning()) return;
        switch (settings().closeAction()) {
            case NOTHING -> lifecycleStatus = "Laptop closed; Linux and QEMU keep running";
            case SLEEP -> {
                backend.pause();
                lifecycleStatus = "VM paused in host RAM";
            }
            case SHUTDOWN -> shutdownVmGracefully();
        }
    }

    /** Stop button and close-laptop shutdown both wait for the guest; neither kills QEMU. */
    public synchronized void shutdownVmGracefully() throws VmBackend.VmException {
        closeDisplayViewer();
        if (backend == null) return;
        int timeout = settings().shutdownWaitSeconds();
        lifecycleStatus = "Waiting for Linux to shut down…";
        boolean stopped = backend.shutdownGracefully(Duration.ofSeconds(timeout));
        if (stopped) {
            backend = null;
            lifecycleStatus = "VM shut down cleanly";
        } else {
            lifecycleStatus = "Linux is still shutting down; QEMU was left running to protect disk data";
            throw new VmBackend.VmException(lifecycleStatus);
        }
    }

    /** Called before the Minecraft client exits; waits gracefully and never force-kills QEMU. */
    public void shutdownForClientExit() {
        closeDisplayViewer();
        try {
            shutdownVmGracefully();
        } catch (VmBackend.VmException e) {
            LOGGER.warn("Minecraft is closing; {}", lifecycleStatus, e);
        }
    }

    public synchronized void stopVm() throws VmBackend.VmException {
        shutdownVmGracefully();
    }

    private void saveSettingsForVm() throws VmBackend.VmException {
        try { settings().save(); }
        catch (IOException e) { throw new VmBackend.VmException("Could not save FoxBook settings: " + e.getMessage(), e); }
    }

    private void saveSettingsQuietly() {
        try { settings().save(); }
        catch (IOException e) { LOGGER.warn("Could not save FoxBook VM preferences", e); }
    }

    private void requireConfigured() throws VmBackend.VmException {
        if (dataDirectory == null) throw new VmBackend.VmException("VM directory is not configured");
        try { Files.createDirectories(dataDirectory); }
        catch (IOException e) { throw new VmBackend.VmException("Cannot create VM directory: " + e.getMessage(), e); }
    }

    private Path[] firmwareFiles(BundledQemu bundle) throws VmBackend.VmException {
        Path code = bundle.firmwareCode();
        Path varsTemplate = bundle.firmwareVarsTemplate();
        Path vars = dataDirectory.resolve("uefi-vars.fd");
        if (!Files.isRegularFile(code) || !Files.isRegularFile(varsTemplate))
            throw new VmBackend.VmException("Bundled QEMU x86_64 UEFI firmware files are missing");
        try {
            if (!Files.isRegularFile(vars) || Files.size(vars) != Files.size(varsTemplate)) {
                Path replacement = vars.resolveSibling("uefi-vars.new.fd");
                Files.copy(varsTemplate, replacement, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
                Files.move(replacement, vars, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
            }
        } catch (IOException e) {
            throw new VmBackend.VmException("Cannot initialize per-VM UEFI variables: " + e.getMessage(), e);
        }
        return new Path[]{code, vars};
    }
}
