package dev.fabriclinuxvm.vm;

import static dev.fabriclinuxvm.FoxBookText.tr;

import dev.fabriclinuxvm.platform.HostPlatform;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Locale;

/** Owns VM lifecycle; user disk and preferences remain in the instance folder. */
public final class VmController {
    private static final Logger LOGGER = LoggerFactory.getLogger("FoxBook VM");
    private volatile QemuProcessBackend backend;
    private volatile Path dataDirectory;
    private volatile FoxBookSettings settings;
    private SpiceTextureViewer spiceViewer;
    private volatile String lifecycleStatus = "VM stopped";

    public void configure(Path minecraftRunDirectory) {
        Path nextDirectory = minecraftRunDirectory.resolve("fabric-linux-vm").toAbsolutePath().normalize();
        if (nextDirectory.equals(dataDirectory) && settings != null) return;
        synchronized (this) {
            if (nextDirectory.equals(dataDirectory) && settings != null) return;
            settings = FoxBookSettings.load(nextDirectory);
            dataDirectory = nextDirectory;
            Thread.ofVirtual().name("FoxBook QEMU recovery").start(() -> {
                synchronized (this) {
                    if (!nextDirectory.equals(dataDirectory)) return;
                    try { recoverBackend(); }
                    catch (VmBackend.VmException error) { LOGGER.warn("{}", error.getMessage()); }
                }
            });
        }
    }

    public Path dataDirectory() { return dataDirectory; }
    public FoxBookSettings settings() {
        FoxBookSettings current = settings;
        if (current != null) return current;
        synchronized (this) {
            if (settings == null) settings = FoxBookSettings.load(Path.of("fabric-linux-vm"));
            return settings;
        }
    }
    public Path diskPath() {
        if (settings().diskUnmounted()) return null;
        Path directory = diskDirectory();
        try { return VmDisks.selected(directory, settings().defaultDisk(), VmDisks.scan(directory)); }
        catch (IOException ignored) { return VmDisks.selected(directory, settings().defaultDisk(), List.of()); }
    }

    public Path diskDirectory() {
        String custom = settings().diskDirectory();
        if (!custom.isBlank()) return Path.of(custom).toAbsolutePath().normalize();
        return dataDirectory == null ? Path.of("fabric-linux-vm").toAbsolutePath() : dataDirectory;
    }

    public synchronized void setDiskDirectory(Path directory) throws IOException {
        Path target = directory.toAbsolutePath().normalize();
        settings().setDiskDirectory(target.toString());
        if (!settings().diskUnmounted() && !Files.isRegularFile(target.resolve(settings().defaultDisk())))
            settings().setDefaultDisk("");
        settings().save();
    }

    public synchronized void unmountDefaultDisk() throws IOException {
        settings().unmountDisk();
        settings().save();
    }

    public synchronized void setDefaultDisk(Path disk) throws IOException {
        String fileName = disk == null ? "" : disk.getFileName().toString();
        if (disk != null && (!diskDirectory().equals(disk.getParent()) || !VmDisks.validName(fileName)
                || !Files.isRegularFile(disk))) throw new IOException(tr("Диск недоступен: ") + fileName);
        settings().setDefaultDisk(fileName);
        settings().save();
    }

    public Path resolveDisk(List<Path> scannedDisks) {
        return settings().diskUnmounted() ? null : VmDisks.selected(diskDirectory(), settings().defaultDisk(), scannedDisks);
    }

    public Path runningDisk() {
        QemuProcessBackend current = backend;
        return current != null && current.isRunning() ? current.diskImage() : null;
    }
    public boolean diskExists() {
        Path disk = diskPath();
        return disk != null && Files.isRegularFile(disk);
    }
    public Path selectedIso() {
        String path = settings().selectedIso();
        return path.isBlank() ? null : Path.of(path);
    }
    public void setSelectedIso(Path iso) {
        settings().setSelectedIso(iso == null ? "" : iso.toAbsolutePath().normalize().toString());
        saveSettingsQuietly();
    }
    public String lifecycleStatus() { return lifecycleStatus; }
    public boolean usingSoftwareEmulation() {
        QemuProcessBackend current = backend;
        return current != null && "tcg".equals(current.accelerator());
    }
    public String acceleratorLabel() {
        QemuProcessBackend current = backend;
        return current != null && current.isRunning() ? current.accelerator().toUpperCase(Locale.ROOT) : "—";
    }

    private String softwareWarning() {
        return settings().forceSoftwareEmulation() ? tr("В настройках выбран программный режим TCG.")
                : tr("ВМ работает в медленном программном режиме TCG. ") + HostPlatform.current().accelerationHint();
    }

    public boolean isVmRunning() {
        QemuProcessBackend current = backend;
        return current != null && current.isRunning();
    }

    public boolean isVmPaused() {
        QemuProcessBackend current = backend;
        return current != null && current.isRunning() && current.isPaused();
    }

    public synchronized SpiceTextureViewer openDisplayViewer() throws VmBackend.VmException {
        if (!isVmRunning()) throw new VmBackend.VmException("QEMU is not running");
        if (spiceViewer != null) return spiceViewer;
        if (dataDirectory == null) throw new VmBackend.VmException("VM directory is not configured");
        QemuProcessBackend activeBackend = backend;
        SpiceTextureViewer viewer = new SpiceTextureViewer(dataDirectory, activeBackend.spicePort(),
                settings().displayFps(), activeBackend::probeGuestState);
        spiceViewer = viewer;
        viewer.start();
        return viewer;
    }

    public synchronized void closeDisplayViewer() {
        if (spiceViewer != null) {
            spiceViewer.close();
            spiceViewer = null;
        }
    }

    public synchronized void wakeDisplayedGuest(SpiceTextureViewer viewer) throws VmBackend.VmException {
        if (spiceViewer != viewer || !isVmRunning()) return;
        backend.ensureVmRunning();
    }

    public void saveSettings() throws IOException {
        settings().save();
    }

    public synchronized void createDisk(int capacityGiB) throws VmBackend.VmException {
        requireConfigured();
        recoverBackend();
        if (isVmRunning()) throw new VmBackend.VmException(tr("Сначала выключи Linux"));
        if (capacityGiB < 8 || capacityGiB > 256)
            throw new VmBackend.VmException("Disk capacity must be 8–256 GiB");
        BundledQemu bundle = BundledQemu.install(dataDirectory);
        Path disk = VmDisks.nextAvailable(diskDirectory());
        new QemuDiskManager(bundle.imageTool()).create(disk, capacityGiB + "G");
        settings().setDiskGiB(capacityGiB);
        settings().setDefaultDisk(disk.getFileName().toString());
        saveSettingsForVm();
        lifecycleStatus = "Virtual disk created";
    }

    public synchronized void startInstall(Path iso, int diskGiB, int memoryMiB, int vcpus)
            throws VmBackend.VmException {
        requireConfigured();
        recoverBackend();
        if (backend != null && backend.isRunning()) throw new VmBackend.VmException("VM is already running");
        if (iso == null || !Files.isRegularFile(iso)) throw new VmBackend.VmException("Installer ISO does not exist");
        FoxBookSettings current = settings();
        current.setDiskGiB(diskGiB);
        current.setMemoryMiB(memoryMiB);
        current.setVcpus(vcpus);
        current.setSelectedIso(iso.toAbsolutePath().normalize().toString());
        saveSettingsForVm();

        Path disk = checkedDiskPath(true);
        BundledQemu bundle = BundledQemu.install(dataDirectory);
        if (!Files.exists(disk)) new QemuDiskManager(bundle.imageTool()).create(disk, current.diskGiB() + "G");
        Path[] firmware = firmwareFiles(bundle, disk);
        QemuConfig qemuConfig = new QemuConfig(
                bundle.systemEmulator(), disk, iso, firmware[0], firmware[1], dataDirectory,
                current.memoryMiB(), current.vcpus(), 1280, 800, true, true);
        backend = new QemuProcessBackend(qemuConfig, current.forceSoftwareEmulation());
        backend.start(new VmBackend.VmConfig(disk, current.memoryMiB(), current.vcpus(), 1280, 800));
        lifecycleStatus = backend.accelerator().equals("tcg")
                ? softwareWarning()
                : "Installer started";
    }

    public synchronized void startInstalledSystem(int memoryMiB, int vcpus) throws VmBackend.VmException {
        requireConfigured();
        recoverBackend();
        if (backend != null && backend.isRunning()) {
            backend.ensureVmRunning();
            return;
        }
        Path disk = checkedDiskPath(false);
        settings().setMemoryMiB(memoryMiB);
        settings().setVcpus(vcpus);
        saveSettingsForVm();
        BundledQemu bundle = BundledQemu.install(dataDirectory);
        Path[] firmware = firmwareFiles(bundle, disk);
        backend = new QemuProcessBackend(new QemuConfig(bundle.systemEmulator(), disk, null,
                firmware[0], firmware[1], dataDirectory, settings().memoryMiB(), settings().vcpus(),
                1280, 800, true, false), settings().forceSoftwareEmulation());
        backend.start(new VmBackend.VmConfig(disk, settings().memoryMiB(), settings().vcpus(), 1280, 800));
        lifecycleStatus = backend.accelerator().equals("tcg")
                ? softwareWarning()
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

    public synchronized void applyLaptopCloseAction() throws VmBackend.VmException {
        if (!isVmRunning()) return;
        switch (settings().closeAction()) {
            case NOTHING -> lifecycleStatus = "Laptop closed; Linux and QEMU keep running";
            case SLEEP -> pauseVm();
            case SHUTDOWN -> shutdownVmGracefully();
        }
    }

    public synchronized void pauseVm() throws VmBackend.VmException {
        if (!isVmRunning() || isVmPaused()) return;
        backend.pause();
        lifecycleStatus = "VM paused in host RAM";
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
            lifecycleStatus = tr("Linux не завершил работу за отведённое время. Открой ноутбук и выключи Linux из меню гостя.");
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

    public void emergencyStopVm() throws VmBackend.VmException {
        QemuProcessBackend target = backend;
        if (target == null) return;
        target.emergencyStop();
        synchronized (this) {
            if (backend == target) {
                closeDisplayViewer();
                backend = null;
                lifecycleStatus = "QEMU was stopped by the player.";
            }
        }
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

    private void recoverBackend() throws VmBackend.VmException {
        if (isVmRunning()) return;
        QemuProcessBackend recovered = QemuProcessBackend.recover(dataDirectory);
        if (recovered != null) {
            backend = recovered;
            lifecycleStatus = tr("Подключён ранее запущенный QEMU");
        }
    }

    private Path checkedDiskPath(boolean allowNew) throws VmBackend.VmException {
        if (settings().diskUnmounted())
            throw new VmBackend.VmException(tr("Загрузочный диск отключён. Выбери диск через F10 или mount."));
        try {
            Path directory = diskDirectory();
            String name = settings().defaultDisk();
            Path disk = VmDisks.selected(directory, name, VmDisks.scan(directory));
            if (!Files.isRegularFile(disk) && (!allowNew || !name.isBlank()))
                throw new VmBackend.VmException(tr("Выбери доступный диск Linux в F10 → Диски."));
            return disk;
        } catch (IOException error) {
            throw new VmBackend.VmException(tr("Не удалось прочитать папку дисков: ") + error.getMessage(), error);
        }
    }

    private Path[] firmwareFiles(BundledQemu bundle, Path disk) throws VmBackend.VmException {
        Path code = bundle.firmwareCode();
        Path varsTemplate = bundle.firmwareVarsTemplate();
        String diskName = disk.getFileName().toString();
        Path vars = diskName.equalsIgnoreCase(VmDisks.LEGACY_IMAGE) ? dataDirectory.resolve("uefi-vars.fd")
                : dataDirectory.resolve("uefi").resolve(diskName + ".fd");
        if (!Files.isRegularFile(code) || !Files.isRegularFile(varsTemplate))
            throw new VmBackend.VmException("Bundled QEMU x86_64 UEFI firmware files are missing");
        try {
            if (!Files.isRegularFile(vars) || Files.size(vars) != Files.size(varsTemplate)) {
                Files.createDirectories(vars.getParent());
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
