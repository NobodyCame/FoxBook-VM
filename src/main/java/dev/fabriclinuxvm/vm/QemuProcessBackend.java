package dev.fabriclinuxvm.vm;

import static dev.fabriclinuxvm.FoxBookText.tr;

import dev.fabriclinuxvm.platform.HostPlatform;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.channels.FileChannel;
import java.nio.file.StandardOpenOption;
import java.time.Instant;
import java.util.Properties;
import java.util.UUID;
import java.net.InetAddress;
import java.net.ConnectException;
import java.net.ServerSocket;
import java.net.Socket;
import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.net.InetSocketAddress;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.TimeUnit;
import com.sun.jna.Native;
import com.sun.jna.win32.StdCallLibrary;
import com.sun.jna.win32.W32APIOptions;

/** Starts and supervises QEMU with its SPICE display exposed only on loopback. */
public final class QemuProcessBackend implements VmBackend {
    enum GuestState { RUNNING, PAUSED, SUSPENDED, SHUTDOWN, OTHER, UNAVAILABLE }

    private static final java.util.regex.Pattern RUN_STATE = java.util.regex.Pattern.compile("\"status\"\\s*:\\s*\"([a-z-]+)\"");
    private static final java.util.regex.Pattern WAKEUP_SUPPORT =
            java.util.regex.Pattern.compile("\"wakeup-suspend-support\"\\s*:\\s*true");
    private final QemuConfig config;
    private final HostPlatform host = HostPlatform.current();
    private final boolean forceSoftwareEmulation;
    private volatile Process process;
    private volatile ProcessHandle retained;
    private String sessionName = "FoxBook VM";
    private int qmpPort = -1;
    private int spicePort = -1;
    private volatile boolean paused;
    private volatile String accelerator = host.accelerator();
    private String linuxAudio = "none";

    public QemuProcessBackend(QemuConfig config) {
        this(config, false);
    }

    QemuProcessBackend(QemuConfig config, boolean forceSoftwareEmulation) {
        this.config = config;
        this.forceSoftwareEmulation = forceSoftwareEmulation;
    }

    @Override
    public synchronized void start(VmConfig requested) throws VmException {
        try (FileChannel gate = FileChannel.open(config.workingDirectory().resolve("qemu-start.lock"),
                StandardOpenOption.CREATE, StandardOpenOption.WRITE)) {
            try (var lock = gate.tryLock()) {
                if (lock == null) throw new VmException(tr("Другой экземпляр Minecraft уже запускает эту ВМ."));
                if (recover(config.workingDirectory()) != null)
                    throw new VmException(tr("Эта ВМ уже работает. Открой ноутбук ещё раз для подключения."));
                startLocked(requested);
            }
        } catch (IOException | java.nio.channels.OverlappingFileLockException error) {
            throw new VmException(tr("Не удалось получить доступ к запуску QEMU: ") + error.getMessage(), error);
        }
    }

    private void startLocked(VmConfig requested) throws VmException {
        if (isRunning()) throw new VmException("QEMU is already running");
        validateFiles();
        if (host == HostPlatform.UNSUPPORTED) throw new VmException(tr("FoxBook поддерживает Windows и Linux x86-64."));
        if (!requested.diskImage().toAbsolutePath().normalize()
                .equals(config.diskImage().toAbsolutePath().normalize()))
            throw new VmException("Requested disk image does not match configured QEMU disk");
        qmpPort = availableLoopbackPort();
        spicePort = availableSpicePort();
        while (spicePort == qmpPort) spicePort = availableSpicePort();
        sessionName = "FoxBook-VM-" + UUID.randomUUID();
        try {
            if (host == HostPlatform.LINUX) linuxAudio = findLinuxAudio();
            if (!forceSoftwareEmulation) {
                accelerator = host.accelerator();
                startAndRecord(accelerator);
                if (!process.waitFor(2500, TimeUnit.MILLISECONDS)) return;
                appendLog(accelerator.toUpperCase(java.util.Locale.ROOT) + " startup failed (exit "
                        + process.exitValue() + "); retrying with software TCG.");
            }
            accelerator = "tcg";
            startAndRecord("tcg,thread=multi");
            if (process.waitFor(2500, TimeUnit.MILLISECONDS)) {
                String hint = host == HostPlatform.LINUX ? tr(". Проверь наличие модулей QXL и SPICE в системе") : "";
                throw new VmException(tr("QEMU завершился при старте") + hint + tr(". Журнал: ")
                        + config.workingDirectory().resolve("qemu.log"));
            }
        } catch (IOException e) {
            throw new VmException("Could not start QEMU: " + e.getMessage(), e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new VmException("Interrupted while starting QEMU", e);
        }
    }

    private void startAndRecord(String options) throws IOException {
        process = launch(buildCommand(options));
        var started = process.info().startInstant();
        if (started.isEmpty() && !process.isAlive()) return;
        Properties record = new Properties();
        record.setProperty("pid", Long.toString(process.pid()));
        record.setProperty("started", started.orElseThrow(() -> new IOException(tr("Не удалось определить время запуска QEMU"))).toString());
        record.setProperty("name", sessionName);
        record.setProperty("exe", config.executable().toAbsolutePath().toString());
        record.setProperty("disk", config.diskImage().toAbsolutePath().toString());
        record.setProperty("qmp", Integer.toString(qmpPort));
        record.setProperty("spice", Integer.toString(spicePort));
        record.setProperty("accel", accelerator);
        Path temporary = Files.createTempFile(config.workingDirectory(), "qemu-session-", ".tmp");
        try {
            try (var out = Files.newOutputStream(temporary)) { record.store(out, "FoxBook VM"); }
            try {
                Files.move(temporary, sessionFile(config.workingDirectory()), java.nio.file.StandardCopyOption.REPLACE_EXISTING,
                        java.nio.file.StandardCopyOption.ATOMIC_MOVE);
            } catch (java.nio.file.AtomicMoveNotSupportedException unsupported) {
                Files.move(temporary, sessionFile(config.workingDirectory()), java.nio.file.StandardCopyOption.REPLACE_EXISTING);
            }
        } finally {
            Files.deleteIfExists(temporary);
        }
    }

    static QemuProcessBackend recover(Path directory) throws VmException {
        Path file = sessionFile(directory);
        if (!Files.isRegularFile(file)) return recoverLegacy(directory);
        try {
            Properties record = new Properties();
            try (var in = Files.newInputStream(file)) { record.load(in); }
            var handle = ProcessHandle.of(Long.parseLong(record.getProperty("pid")));
            var started = Instant.parse(record.getProperty("started"));
            if (handle.isEmpty() || !handle.get().isAlive()
                    || handle.get().info().startInstant().filter(started::equals).isEmpty()) return recoverLegacy(directory);
            return reconnect(directory, handle.get(), Path.of(record.getProperty("exe")), Path.of(record.getProperty("disk")),
                    record.getProperty("name"), Integer.parseInt(record.getProperty("qmp")),
                    Integer.parseInt(record.getProperty("spice")), record.getProperty("accel"));
        } catch (IOException | RuntimeException error) {
            throw new VmException(tr("Не удалось восстановить связь с прежним QEMU: ") + error.getMessage(), error);
        }
    }

    private static Path sessionFile(Path directory) { return directory.resolve("qemu-session.properties"); }

    private static QemuProcessBackend recoverLegacy(Path directory) throws VmException {
        if (HostPlatform.current() != HostPlatform.WINDOWS) return null;
        // Older Windows builds used a QEMU executable extracted under this instance.
        Path runtime = directory.toAbsolutePath().normalize().resolve("qemu-runtime");
        try (var processes = ProcessHandle.allProcesses()) {
            for (var candidate : processes.toList()) {
                var executable = candidate.info().command().map(Path::of).orElse(null);
                if (executable == null || !executable.normalize().startsWith(runtime)
                        || !executable.getFileName().toString().equalsIgnoreCase("qemu-system-x86_64.exe")) continue;
                Process query = new ProcessBuilder("powershell.exe", "-NoProfile", "-NonInteractive", "-Command",
                        "[Console]::OutputEncoding=[Text.Encoding]::UTF8;"
                                + "(Get-CimInstance Win32_Process -Filter 'ProcessId=" + candidate.pid() + "').CommandLine")
                        .redirectErrorStream(true).start();
                String line;
                try {
                    if (!query.waitFor(4, TimeUnit.SECONDS)) throw new IOException(tr("Истекло время проверки прежнего процесса"));
                    line = new String(query.getInputStream().readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
                } finally {
                    if (query.isAlive()) query.destroyForcibly();
                    query.getInputStream().close();
                }
                if (!candidate.isAlive()) continue;
                int qmp = Integer.parseInt(argument(line, "-qmp\\s+\"?tcp:127\\.0\\.0\\.1:(\\d+),server=on"));
                int spice = Integer.parseInt(argument(line, "-spice\\s+\"?addr=127\\.0\\.0\\.1,port=(\\d+),"));
                String name = argument(line, "-name\\s+\"?(FoxBook VM|FoxBook-VM-[0-9a-f-]{36})(?=[\"\\s])");
                String accelerator = argument(line, "-accel\\s+\"?(whpx|tcg)(?=[,\"\\s])");
                Path disk = Path.of(argument(line, "-drive\\s+\"?file=([^\r\n\"]+?),if=none,id=osdisk,format=qcow2")
                        .replace(",,", ","));
                return reconnect(directory, candidate, executable, disk, name, qmp, spice, accelerator);
            }
            return null;
        } catch (IOException | RuntimeException error) {
            throw new VmException(tr("Прежний QEMU ещё работает. Не удалось подключиться: ") + error.getMessage(), error);
        } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
            throw new VmException(tr("Проверка прежнего QEMU прервана."), error);
        }
    }

    private static String argument(String line, String pattern) throws IOException {
        var match = java.util.regex.Pattern.compile(pattern).matcher(line);
        if (!match.find()) throw new IOException(tr("Не удалось прочитать параметры сеанса"));
        return match.group(1);
    }

    private static QemuProcessBackend reconnect(Path directory, ProcessHandle handle, Path exe, Path disk,
                                                 String name, int qmp, int spice, String accel) throws IOException {
        if (!handle.info().command().map(Path::of).filter(command -> sameFile(command, exe)).isPresent()
                || qmp < 1 || qmp > 65535 || spice < 1 || spice > 65535
                || !name.matches("FoxBook VM|FoxBook-VM-[0-9a-f-]{36}")) throw new IOException(tr("Личность процесса QEMU не подтверждена"));
        var backend = new QemuProcessBackend(new QemuConfig(exe, disk, null, null, null, directory,
                1024, 1, 1280, 800, false, false));
        backend.retained = handle;
        backend.qmpPort = qmp;
        backend.spicePort = spice;
        backend.accelerator = accel;
        String identity = backend.executeQmpOnce("query-name", 2000);
        if (!java.util.regex.Pattern.compile("\"name\"\\s*:\\s*\"" + name + "\"").matcher(identity).find())
            throw new IOException(tr("Имя сеанса QEMU не совпадает"));
        backend.paused = backend.probeGuestState() == GuestState.PAUSED;
        return backend;
    }

    private static boolean sameFile(Path first, Path second) {
        try { return Files.isSameFile(first, second); }
        catch (IOException ignored) { return false; }
    }

    private String findLinuxAudio() throws InterruptedException, IOException {
        Process probe = new ProcessBuilder(config.executable().toAbsolutePath().toString(), "-audiodev", "help")
                .redirectErrorStream(true).start();
        try {
            if (probe.waitFor(3, TimeUnit.SECONDS) && probe.exitValue() == 0) {
                List<String> drivers = new String(probe.getInputStream().readAllBytes(),
                        java.nio.charset.StandardCharsets.UTF_8).lines().map(String::strip).toList();
                String runtime = System.getenv("XDG_RUNTIME_DIR");
                if (drivers.contains("pa") && (System.getenv("PULSE_SERVER") != null
                        || (runtime != null && Files.exists(Path.of(runtime, "pulse/native"))))) return "pa";
                if (drivers.contains("pipewire") && runtime != null && Files.exists(Path.of(runtime, "pipewire-0")))
                    return "pipewire";
                if (drivers.contains("alsa") && Files.isDirectory(Path.of("/dev/snd"))) return "alsa";
            }
            appendLog("No supported Linux audio service found; starting without sound.");
            return "none";
        } finally {
            if (probe.isAlive()) probe.destroyForcibly();
            probe.getInputStream().close();
        }
    }

    private void appendLog(String line) throws IOException {
        Files.writeString(config.workingDirectory().resolve("qemu.log"),
                System.lineSeparator() + line + System.lineSeparator(),
                java.nio.file.StandardOpenOption.CREATE, java.nio.file.StandardOpenOption.APPEND);
    }

    private Process launch(List<String> command) throws IOException {
        return new ProcessBuilder(command).directory(config.workingDirectory().toFile())
                .redirectErrorStream(true)
                .redirectOutput(ProcessBuilder.Redirect.appendTo(config.workingDirectory().resolve("qemu.log").toFile()))
                .start();
    }

    public synchronized int spicePort() { return spicePort; }
    public Path diskImage() { return config.diskImage(); }
    public String accelerator() { return accelerator; }
    public synchronized boolean hasExited() { return !isRunning(); }
    public synchronized String exitDiagnostic() {
        try { return Files.readString(config.workingDirectory().resolve("qemu.log")); }
        catch (IOException ignored) { return "qemu.log is unavailable"; }
    }
    public boolean isPaused() { return paused; }

    private void validateFiles() throws VmException {
        if (!Files.isRegularFile(config.executable()))
            throw new VmException("QEMU executable is missing: " + config.executable());
        if (!Files.isRegularFile(config.diskImage()))
            throw new VmException("VM disk image does not exist: " + config.diskImage());
        if (config.installerIso() != null && !Files.isRegularFile(config.installerIso()))
            throw new VmException("Installer ISO does not exist: " + config.installerIso());
        if (!Files.isDirectory(config.workingDirectory()))
            throw new VmException("VM working directory does not exist: " + config.workingDirectory());
        if (config.firmwareCode() != null
                && (!Files.isRegularFile(config.firmwareCode()) || !Files.isRegularFile(config.firmwareVars())))
            throw new VmException("Configured UEFI firmware file is missing");
    }

    /** Exposed for review/diagnostics; each option is a separate process argument. */
    public List<String> buildCommand() {
        return buildCommand(forceSoftwareEmulation ? "tcg,thread=multi" : host.accelerator());
    }

    private List<String> buildCommand(String accelerator) {
        List<String> args = new ArrayList<>();
        args.add(config.executable().toAbsolutePath().toString());
        args.addAll(List.of("-name", sessionName, "-machine", "q35"));
        if (host == HostPlatform.WINDOWS) {
            Path share = config.firmwareCode() == null ? config.executable().getParent().resolve("../share").normalize()
                    : config.firmwareCode().getParent();
            args.addAll(List.of("-L", qemuDirectoryPath(share)));
        }
        String cpu = accelerator.equals("kvm") ? "host" : "qemu64,-tsc-deadline";
        String audio = host == HostPlatform.WINDOWS ? "dsound,id=vm-audio,latency=5000" : linuxAudio + ",id=vm-audio";
        args.addAll(List.of("-accel", accelerator, "-cpu", cpu, "-smp", Integer.toString(config.vcpus()),
                "-m", Integer.toString(config.memoryMiB()), "-display", "none",
                "-serial", "none", "-monitor", "none",
                // QXL is the guest adapter intended for SPICE. The client scales
                // the guest framebuffer into the Minecraft viewport.
                "-device", "qxl-vga,xres=" + config.displayWidth() + ",yres=" + config.displayHeight()
                        + ",vgamem_mb=64,max_outputs=1", "-device", "qemu-xhci",
                "-device", "usb-tablet", "-netdev", "user,id=net0",
                "-device", "virtio-net-pci,netdev=net0",
                "-audiodev", audio,
                "-device", "ich9-intel-hda",
                "-device", "hda-output,audiodev=vm-audio",
                "-drive", "file=" + qemuFileOption(config.diskImage()) + ",if=none,id=osdisk,format=qcow2",
                "-device", "virtio-blk-pci,drive=osdisk,bootindex=1"));
        args.addAll(List.of("-device", "virtio-rng-pci"));
        if (config.installerIso() != null) {
            args.addAll(List.of("-drive", "file=" + qemuFileOption(config.installerIso())
                            + ",media=cdrom,readonly=on,format=raw,if=none,id=installiso",
                    "-device", "ide-cd,drive=installiso,bootindex=0"));
        }
        if (config.bootInstaller() && config.installerIso() != null)
            args.addAll(List.of("-boot", "order=d,menu=on"));
        else
            args.addAll(List.of("-boot", "order=c,menu=on"));
        if (qmpPort > 0) args.addAll(List.of("-qmp", "tcp:127.0.0.1:" + qmpPort + ",server=on,wait=off"));
        if (spicePort > 0) args.addAll(List.of("-spice", "addr=127.0.0.1,port=" + spicePort
                + ",disable-ticketing=on,streaming-video=off"));
        if (config.firmwareCode() != null) {
            args.addAll(List.of("-drive", "if=pflash,format=raw,unit=0,readonly=on,file="
                            + qemuFileOption(config.firmwareCode()),
                    "-drive", "if=pflash,format=raw,unit=1,file="
                            + qemuFileOption(config.firmwareVars())));
        }
        return List.copyOf(args);
    }

    private static String qemuFileOption(Path path) {
        return qemuPath(path).replace(",", ",,");
    }

    /** Prefer the Windows 8.3 alias: some packaged QEMU/GLib builds mishandle UTF-8 paths. */
    private static String qemuPath(Path path) {
        String absolute = path.toAbsolutePath().toString();
        if (HostPlatform.current() != HostPlatform.WINDOWS) return absolute;
        try {
            Path original = path.toAbsolutePath().normalize();
            Path root = original.getRoot();
            if (root != null && Files.isRegularFile(original)) {
                String key = java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256")
                        .digest(original.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8))).substring(0, 20);
                Path aliases = root.resolve("FoxBookVM").resolve("qemu-paths");
                Files.createDirectories(aliases);
                Path alias = aliases.resolve(key + original.getFileName().toString().replaceAll("[^A-Za-z0-9._-]", "_").replaceAll("^.*(?=\\.)", ""));
                if (Files.exists(alias)) {
                    if (Files.isSameFile(original, alias)) return alias.toString();
                    throw new IOException("QEMU ASCII alias is occupied: " + alias);
                }
                Files.createLink(alias, original);
                return alias.toString();
            }
            char[] buffer = new char[32768];
            int length = Kernel32.INSTANCE.GetShortPathName(absolute, buffer, buffer.length);
            if (length > 0 && length < buffer.length) return new String(buffer, 0, length);
        } catch (Throwable ignored) {
            try {
                char[] buffer = new char[32768];
                int length = Kernel32.INSTANCE.GetShortPathName(absolute, buffer, buffer.length);
                if (length > 0 && length < buffer.length) return new String(buffer, 0, length);
            } catch (Throwable ignoredAgain) { }
        }
        return absolute;
    }

    private interface Kernel32 extends StdCallLibrary {
        Kernel32 INSTANCE = Native.load("kernel32", Kernel32.class, W32APIOptions.UNICODE_OPTIONS);
        int GetShortPathName(String longPath, char[] shortPath, int bufferLength);
    }

    /** QEMU opens ROM files relative to -L; hard-link the small share tree under an ASCII path. */
    private static String qemuDirectoryPath(Path path) {
        String absolute = path.toAbsolutePath().toString();
        if (HostPlatform.current() != HostPlatform.WINDOWS) return absolute;
        try {
            Path original = path.toAbsolutePath().normalize();
            Path root = original.getRoot();
            if (root == null || !Files.isDirectory(original)) return absolute;
            String key = java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256")
                    .digest(original.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8))).substring(0, 20);
            Path alias = root.resolve("FoxBookVM").resolve("qemu-share").resolve(key);
            Files.createDirectories(alias);
            try (var entries = Files.walk(original)) {
                for (Path item : entries.toList()) {
                    Path relative = original.relativize(item);
                    if (relative.toString().isEmpty()) continue;
                    Path target = alias.resolve(relative);
                    if (Files.isDirectory(item)) Files.createDirectories(target);
                    else if (Files.isRegularFile(item)) {
                        Files.createDirectories(target.getParent());
                        if (!Files.exists(target)) Files.createLink(target, item);
                        else if (!Files.isSameFile(target, item)) throw new IOException("QEMU ROM alias is occupied: " + target);
                    }
                }
            }
            return alias.toString();
        } catch (Throwable ignored) {
            try {
                char[] buffer = new char[32768];
                int length = Kernel32.INSTANCE.GetShortPathName(absolute, buffer, buffer.length);
                if (length > 0 && length < buffer.length) return new String(buffer, 0, length);
            } catch (Throwable ignoredAgain) { }
            return absolute;
        }
    }

    private static int availableLoopbackPort() throws VmException {
        try (ServerSocket socket = new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))) {
            return socket.getLocalPort();
        } catch (IOException e) {
            throw new VmException("Could not reserve a local QMP port", e);
        }
    }

    private static int availableSpicePort() throws VmException {
        try {
            InetAddress loopback = InetAddress.getByName("127.0.0.1");
            for (int port = 6100; port < 6200; port++) {
                try (ServerSocket socket = new ServerSocket(port, 1, loopback)) {
                    return socket.getLocalPort();
                } catch (IOException occupied) {
                    // Keep the unauthenticated SPICE listener on loopback only.
                }
            }
        } catch (IOException e) {
            throw new VmException("Could not find a loopback SPICE port", e);
        }
        throw new VmException("All local SPICE ports (6100–6199) are occupied");
    }

    @Override public void sendInput(VmInput input) throws VmException {
        throw new VmException("Use the embedded SPICE client for keyboard and mouse input");
    }

    @Override public Optional<VmFrame> pollFrame() { return Optional.empty(); }

    @Override public boolean isRunning() {
        Process current = process;
        return current != null ? current.isAlive() : retained != null && retained.isAlive();
    }

    public synchronized void pause() throws VmException {
        if (!isRunning()) throw new VmException("QEMU is not running");
        if (probeGuestState() == GuestState.SUSPENDED) return;
        executeQmp("stop");
        paused = true;
    }

    public synchronized void resume() throws VmException {
        if (!isRunning()) throw new VmException("QEMU is not running");
        if (!paused) return;
        executeQmp("cont");
        paused = false;
    }

    /** ACPI sleep requires system_wakeup. A pause requested through QMP requires cont. */
    public synchronized void ensureVmRunning() throws VmException {
        if (!isRunning()) throw new VmException("QEMU is not running");
        GuestState state = parseGuestState(executeQmp("query-status"));
        if (state == GuestState.SUSPENDED) {
            if (!WAKEUP_SUPPORT.matcher(executeQmp("query-current-machine")).find())
                throw new VmException(tr("Эта конфигурация QEMU не поддерживает выход из сна Linux."));
            executeQmp("system_wakeup");
            long deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(5);
            do {
                state = probeGuestState();
                if (state == GuestState.RUNNING) break;
                if (state == GuestState.SHUTDOWN) throw new VmException(tr("Linux выключился во время пробуждения."));
                try { Thread.sleep(120); }
                catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    throw new VmException(tr("Пробуждение Linux прервано."), interrupted);
                }
            } while (System.nanoTime() < deadline);
            if (state != GuestState.RUNNING)
                throw new VmException(tr("QEMU ещё не подтвердил пробуждение Linux. Попробуй открыть ноутбук снова."));
        } else if (state == GuestState.PAUSED) {
            executeQmp("cont");
            state = GuestState.RUNNING;
        }
        if (state == GuestState.RUNNING) {
            paused = false;
        } else if (state == GuestState.SHUTDOWN) {
            throw new VmException(tr("Linux завершает работу."));
        }
    }

    /** A transient probe failure leaves the display's last confirmed state intact. */
    synchronized GuestState probeGuestState() {
        if (!isRunning()) return GuestState.SHUTDOWN;
        if (qmpPort < 0) return GuestState.UNAVAILABLE;
        try {
            return parseGuestState(executeQmpOnce("query-status", 1000));
        } catch (IOException transientQmpFailure) {
            return isRunning() ? GuestState.UNAVAILABLE : GuestState.SHUTDOWN;
        }
    }

    private static GuestState parseGuestState(String reply) {
        var match = RUN_STATE.matcher(reply);
        if (!match.find()) return GuestState.UNAVAILABLE;
        return switch (match.group(1)) {
            case "running" -> GuestState.RUNNING;
            case "paused" -> GuestState.PAUSED;
            case "suspended" -> GuestState.SUSPENDED;
            case "shutdown" -> GuestState.SHUTDOWN;
            default -> GuestState.OTHER;
        };
    }

    /** Ask the guest to shut down through ACPI and wait without killing QEMU. */
    public boolean shutdownGracefully(Duration timeout) throws VmException {
        ProcessHandle current;
        synchronized (this) { current = process != null ? process.toHandle() : retained; }
        if (current == null || !current.isAlive()) {
            clearExitedProcess(current);
            return true;
        }

        try {
            GuestState before = probeGuestState();
            if (before != GuestState.SHUTDOWN) {
                ensureVmRunning();
                if (before == GuestState.SUSPENDED || before == GuestState.PAUSED) {
                    // ACPI power-button handlers need time to resume after the vCPUs start.
                    Thread.sleep(2000);
                }
                executeQmp("system_powerdown");
            }
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            return false;
        } catch (VmException failure) {
            if (current.isAlive()) throw failure;
        }
        long deadline = System.nanoTime() + timeout.toNanos();
        try {
            while (current.isAlive()) {
                long remaining = deadline - System.nanoTime();
                if (remaining <= 0) return false;
                long waitMillis = Math.max(1, Math.min(500, java.util.concurrent.TimeUnit.NANOSECONDS.toMillis(remaining)));
                Thread.sleep(waitMillis);
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
        clearExitedProcess(current);
        paused = false;
        return true;
    }

    void emergencyStop() throws VmException {
        Process child = process;
        ProcessHandle target = child == null ? retained : child.toHandle();
        if (target == null || !target.isAlive()) return;
        if (!target.destroyForcibly() && target.isAlive()) throw new VmException("Could not terminate QEMU.");
        try {
            target.onExit().get(6, TimeUnit.SECONDS);
        } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
            throw new VmException("Emergency stop was interrupted.", error);
        } catch (java.util.concurrent.ExecutionException | java.util.concurrent.TimeoutException error) {
            throw new VmException("QEMU has not exited.", error);
        }
    }

    private void clearExitedProcess(ProcessHandle expected) {
        synchronized (this) {
            if (expected == null || !expected.isAlive()) {
                process = null;
                retained = null;
            }
        }
        paused = false;
    }

    private synchronized String executeQmp(String command) throws VmException {
        if (qmpPort < 0) throw new VmException("QMP is not available");
        long deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(6);
        IOException lastFailure = null;
        do {
            try {
                return executeQmpOnce(command);
            } catch (ConnectException refused) {
                lastFailure = refused;
                if (!isRunning()) break;
                try { Thread.sleep(120); }
                catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    throw new VmException("Interrupted while waiting for QMP", interrupted);
                }
            } catch (IOException failure) {
                throw new VmException("QMP command failed (" + command + "): " + failure.getMessage(), failure);
            }
        } while (System.nanoTime() < deadline);
        throw new VmException("QMP command failed (" + command + "): "
                + (lastFailure == null ? "QEMU is not running" : lastFailure.getMessage()), lastFailure);
    }

    private String executeQmpOnce(String command) throws IOException {
        return executeQmpOnce(command, 3000);
    }

    private String executeQmpOnce(String command, int timeoutMillis) throws IOException {
        try (Socket socket = new Socket()) {
            socket.connect(new InetSocketAddress(InetAddress.getByName("127.0.0.1"), qmpPort), timeoutMillis);
            socket.setSoTimeout(timeoutMillis);
            try (BufferedReader reader = new BufferedReader(new InputStreamReader(socket.getInputStream()));
                 BufferedWriter writer = new BufferedWriter(new OutputStreamWriter(socket.getOutputStream()))) {
                if (reader.readLine() == null) throw new IOException("QMP closed before greeting");
                writer.write("{\"execute\":\"qmp_capabilities\"}\n");
                writer.flush();
                readQmpReply(reader);
                writer.write("{\"execute\":\"" + command + "\"}\n");
                writer.flush();
                return readQmpReply(reader);
            }
        }
    }

    private static String readQmpReply(BufferedReader reader) throws IOException {
        String line;
        while ((line = reader.readLine()) != null) {
            if (line.contains("\"return\"")) return line;
            if (line.contains("\"error\"")) throw new IOException("QMP rejected command: " + line);
        }
        throw new IOException("QMP disconnected before replying");
    }

    @Override public void close() {
        try {
            if (!shutdownGracefully(Duration.ofSeconds(60))) {
                Files.writeString(config.workingDirectory().resolve("qemu.log"),
                        System.lineSeparator() + "FoxBook VM: graceful shutdown timed out; QEMU left running to protect guest data."
                                + System.lineSeparator(), java.nio.file.StandardOpenOption.CREATE,
                        java.nio.file.StandardOpenOption.APPEND);
            }
        } catch (Exception e) {
            try {
                Files.writeString(config.workingDirectory().resolve("qemu.log"),
                        System.lineSeparator() + "FoxBook VM: graceful shutdown request failed: " + e.getMessage()
                                + System.lineSeparator(), java.nio.file.StandardOpenOption.CREATE,
                        java.nio.file.StandardOpenOption.APPEND);
            } catch (IOException ignored) { }
        }
    }
}
