package dev.fabriclinuxvm.vm;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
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
import com.sun.jna.Native;
import com.sun.jna.win32.StdCallLibrary;
import com.sun.jna.win32.W32APIOptions;

/** Starts and supervises QEMU with its SPICE display exposed only on loopback. */
public final class QemuProcessBackend implements VmBackend {
    private final QemuConfig config;
    private Process process;
    private int qmpPort = -1;
    private int spicePort = -1;
    private volatile boolean paused;
    private volatile String accelerator = "whpx";

    public QemuProcessBackend(QemuConfig config) {
        this.config = config;
    }

    @Override
    public synchronized void start(VmConfig requested) throws VmException {
        if (process != null && process.isAlive()) throw new VmException("QEMU is already running");
        validateFiles();
        if (!requested.diskImage().toAbsolutePath().normalize()
                .equals(config.diskImage().toAbsolutePath().normalize()))
            throw new VmException("Requested disk image does not match configured QEMU disk");
        qmpPort = availableLoopbackPort();
        spicePort = availableSpicePort();
        while (spicePort == qmpPort) spicePort = availableSpicePort();
        try {
            process = launch(buildCommand("whpx"));
            accelerator = "whpx";
            if (process.waitFor(2500, java.util.concurrent.TimeUnit.MILLISECONDS)) {
                int exit = process.exitValue();
                process = null;
                Files.writeString(config.workingDirectory().resolve("qemu.log"),
                        System.lineSeparator() + "WHPX startup failed (exit " + exit + "); retrying with software TCG." + System.lineSeparator(),
                        java.nio.file.StandardOpenOption.CREATE, java.nio.file.StandardOpenOption.APPEND);
                process = launch(buildCommand("tcg,thread=multi"));
                accelerator = "tcg";
                if (process.waitFor(2500, java.util.concurrent.TimeUnit.MILLISECONDS))
                    throw new VmException("QEMU exited during WHPX and TCG startup; see " + config.workingDirectory().resolve("qemu.log"));
            }
        } catch (IOException e) {
            throw new VmException("Could not start QEMU: " + e.getMessage(), e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new VmException("Interrupted while starting QEMU", e);
        }
    }

    private Process launch(List<String> command) throws IOException {
        return new ProcessBuilder(command).directory(config.workingDirectory().toFile())
                .redirectErrorStream(true)
                .redirectOutput(ProcessBuilder.Redirect.appendTo(config.workingDirectory().resolve("qemu.log").toFile()))
                .start();
    }

    public synchronized int spicePort() { return spicePort; }
    public String accelerator() { return accelerator; }
    public synchronized boolean hasExited() { return process == null || !process.isAlive(); }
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
    public List<String> buildCommand() { return buildCommand("whpx"); }

    private List<String> buildCommand(String accelerator) {
        List<String> args = new ArrayList<>();
        args.add(config.executable().toAbsolutePath().toString());
        args.addAll(List.of("-name", "FoxBook VM", "-machine", "q35",
                "-L", config.firmwareCode() == null
                        ? config.executable().getParent().resolve("..\share").normalize().toString()
                        : qemuDirectoryPath(config.firmwareCode().getParent()),
                "-accel", accelerator, "-cpu", "qemu64,-tsc-deadline", "-smp", Integer.toString(config.vcpus()),
                "-m", Integer.toString(config.memoryMiB()), "-display", "none",
                "-serial", "file:qemu-serial.log", "-monitor", "none",
                // QXL is the guest adapter intended for SPICE. The client scales
                // the guest framebuffer into the Minecraft viewport.
                "-device", "qxl-vga,xres=" + config.displayWidth() + ",yres=" + config.displayHeight()
                        + ",vgamem_mb=64,max_outputs=1", "-device", "qemu-xhci",
                "-device", "usb-tablet", "-netdev", "user,id=net0",
                "-device", "virtio-net-pci,netdev=net0",
                // Play guest audio directly through the Windows host backend.
                // The SPICE client playback channel defaults to a 200 ms minimum buffer.
                "-audiodev", "dsound,id=vm-audio,latency=5000",
                "-device", "ich9-intel-hda",
                "-device", "hda-output,audiodev=vm-audio",
                "-drive", "file=" + qemuPath(config.diskImage()) + ",if=none,id=osdisk,format=qcow2",
                "-device", "virtio-blk-pci,drive=osdisk,bootindex=1"));
        args.addAll(List.of("-device", "virtio-rng-pci"));
        if (config.installerIso() != null) {
            args.addAll(List.of("-drive", "file=" + qemuPath(config.installerIso())
                            + ",media=cdrom,readonly=on,format=raw,if=none,id=installiso",
                    "-device", "ide-cd,drive=installiso,bootindex=0"));
        }
        if (config.bootInstaller() && config.installerIso() != null)
            args.addAll(List.of("-boot", "order=d,menu=on"));
        else
            args.addAll(List.of("-boot", "order=c,menu=on"));
        if (qmpPort > 0) args.addAll(List.of("-qmp", "tcp:127.0.0.1:" + qmpPort + ",server=on,wait=off"));
        if (spicePort > 0) args.addAll(List.of("-spice", "addr=127.0.0.1,port=" + spicePort + ",disable-ticketing=on"));
        if (config.firmwareCode() != null) {
            args.addAll(List.of("-drive", "if=pflash,format=raw,unit=0,readonly=on,file="
                            + qemuPath(config.firmwareCode()),
                    "-drive", "if=pflash,format=raw,unit=1,file="
                            + qemuPath(config.firmwareVars())));
        }
        return List.copyOf(args);
    }

    /** Prefer the Windows 8.3 alias: some packaged QEMU/GLib builds mishandle UTF-8 paths. */
    private static String qemuPath(Path path) {
        String absolute = path.toAbsolutePath().toString();
        if (!System.getProperty("os.name", "").toLowerCase().contains("win")) return absolute;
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
        if (!System.getProperty("os.name", "").toLowerCase().contains("win")) return absolute;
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

    @Override public synchronized boolean isRunning() {
        return process != null && process.isAlive();
    }

    public synchronized void pause() throws VmException {
        if (!isRunning()) throw new VmException("QEMU is not running");
        executeQmp("stop");
        paused = true;
    }

    public synchronized void resume() throws VmException {
        if (!isRunning()) throw new VmException("QEMU is not running");
        if (!paused) return;
        executeQmp("cont");
        paused = false;
    }

    /** Reconcile our cached pause flag with QEMU and unpause a VM left stopped in RAM. */
    public synchronized void ensureVmRunning() throws VmException {
        if (!isRunning()) throw new VmException("QEMU is not running");
        String reply = executeQmp("query-status");
        if (reply.matches("(?s).*\\\"status\\\"\\s*:\\s*\\\"paused\\\".*")) {
            executeQmp("cont");
            paused = false;
        } else if (reply.matches("(?s).*\\\"status\\\"\\s*:\\s*\\\"running\\\".*")) {
            paused = false;
        }
    }

    /** True when QMP reports guest poweroff, even if QEMU is still exiting. */
    public synchronized boolean isGuestShuttingDown() throws VmException {
        if (!isRunning()) return true;
        try {
            String reply = executeQmpOnce("query-status", 1000);
            return reply.matches("(?s).*\\\"status\\\"\\s*:\\s*\\\"shutdown\\\".*");
        } catch (IOException transientQmpFailure) {
            // A single missed poll must not block Minecraft input or trigger
            // viewer recovery; the process state is checked again shortly.
            return false;
        }
    }

    /** Ask the guest to shut down through ACPI and wait without killing QEMU. */
    public boolean shutdownGracefully(Duration timeout) throws VmException {
        Process current;
        synchronized (this) { current = process; }
        if (current == null || !current.isAlive()) {
            clearExitedProcess(current);
            return true;
        }

        if (paused) resume();
        executeQmp("system_powerdown");
        long deadline = System.nanoTime() + timeout.toNanos();
        try {
            while (current.isAlive()) {
                long remaining = deadline - System.nanoTime();
                if (remaining <= 0) return false;
                long waitMillis = Math.max(1, Math.min(500, java.util.concurrent.TimeUnit.NANOSECONDS.toMillis(remaining)));
                if (current.waitFor(waitMillis, java.util.concurrent.TimeUnit.MILLISECONDS)) break;
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
        clearExitedProcess(current);
        paused = false;
        return true;
    }

    private void clearExitedProcess(Process expected) {
        synchronized (this) {
            if (expected == null || process == expected && !expected.isAlive()) process = null;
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
