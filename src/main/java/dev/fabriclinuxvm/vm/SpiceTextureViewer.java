package dev.fabriclinuxvm.vm;

import static dev.fabriclinuxvm.FoxBookText.tr;

import dev.fabriclinuxvm.bridge.SpiceBridgeMain;
import dev.fabriclinuxvm.bridge.SpiceFrameMap;
import dev.fabriclinuxvm.platform.HostPlatform;
import dev.fabriclinuxvm.vm.QemuProcessBackend.GuestState;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.lang.invoke.VarHandle;
import java.nio.ByteBuffer;
import java.nio.file.Path;
import java.io.File;
import java.util.concurrent.LinkedBlockingDeque;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;
import java.util.function.Supplier;

import static dev.fabriclinuxvm.bridge.SpiceBridgeProtocol.*;

/** Manages the windowless SPICE process independently of QEMU. */
public final class SpiceTextureViewer implements AutoCloseable {
    private static final Logger LOGGER = LoggerFactory.getLogger("FoxBook VM");
    private static final int MAX_ATTEMPTS = 3;
    private final Path dataDirectory;
    private final int port;
    private final int displayFps;
    private final Supplier<GuestState> guestStateProbe;
    private final AtomicBoolean closed = new AtomicBoolean();
    private final Object frameLock = new Object();
    private volatile Attempt current;
    private volatile String status = tr("Подключение SPICE…");
    private volatile boolean guestStopped;
    private volatile boolean guestSuspended;
    private volatile long suspensionGeneration;
    private Frame pending;

    SpiceTextureViewer(Path dataDirectory, int port, int displayFps, Supplier<GuestState> guestStateProbe) {
        this.dataDirectory = dataDirectory;
        this.port = port;
        this.displayFps = displayFps;
        this.guestStateProbe = guestStateProbe;
    }

    void start() {
        daemon("SPICE session", this::run);
        daemon("SPICE monitor", this::monitor);
    }

    public String status() {
        return guestSuspended ? tr("Linux спит · разбуди ВМ для продолжения") : status;
    }

    public boolean guestStopped() { return guestStopped; }
    public boolean guestSuspended() { return guestSuspended; }

    public boolean inputReady() {
        Attempt attempt = current;
        return !closed.get() && !guestSuspended && attempt != null && attempt.inputReady && attempt.hasFrame;
    }

    public boolean hasCurrentFrame() {
        Attempt attempt = current;
        return !closed.get() && !guestSuspended && attempt != null && attempt.displayedFrame;
    }

    /** The frame bytes are valid only during the consumer call. */
    public void consumeFrame(Consumer<Frame> consumer) {
        synchronized (frameLock) {
            Attempt attempt = current;
            if (pending == null || attempt == null || closed.get() || guestSuspended) return;
            Frame frame = pending;
            pending = null;
            try {
                consumer.accept(frame);
                attempt.displayedFrame = true;
            } finally {
                VarHandle.fullFence();
                attempt.enqueue(new Command(FRAME_CONSUMED));
            }
        }
    }

    public void key(int code, boolean pressed) { input(new Command(KEY, code, pressed ? 1 : 0, 0, 0)); }
    public void move(int x, int y) { input(new Command(MOVE, x, y, 0, 0)); }
    public void button(int button, boolean pressed, int x, int y) {
        input(new Command(BUTTON, button, pressed ? 1 : 0, x, y));
    }
    public void wheel(int button, int steps, int x, int y) { input(new Command(WHEEL, button, steps, x, y)); }
    public void releaseInput() { input(new Command(RELEASE_INPUT)); }

    private void input(Command command) {
        Attempt attempt = current;
        if (!closed.get() && !guestSuspended && attempt != null && attempt.inputReady) attempt.enqueue(command);
    }

    private void run() {
        try {
            BundledSpice runtime = BundledSpice.install(dataDirectory);
            long displayGeneration = suspensionGeneration;
            int failures = 0;
            while (!closed.get()) {
                if (displayGeneration != suspensionGeneration) {
                    displayGeneration = suspensionGeneration;
                    failures = 0;
                }
                if (guestSuspended || failures >= MAX_ATTEMPTS) {
                    Thread.sleep(250);
                    continue;
                }
                if (failures > 0) {
                    status = tr("Переподключение экрана SPICE…");
                    Thread.sleep(800L * failures);
                }
                if (closed.get()) return;
                if (guestSuspended || displayGeneration != suspensionGeneration) continue;
                try {
                    connect(runtime);
                } catch (NativeRuntimeMissing error) {
                    if (!closed.get()) {
                        status = HostPlatform.current() == HostPlatform.LINUX
                                ? tr("Не загрузилась SPICE GLib. Пакеты для Linux указаны в справке FoxBook.")
                                : tr("Не загрузились библиотеки SPICE. См. spice-viewer.log в папке ВМ.");
                    }
                    return;
                } catch (IOException error) {
                    if (!closed.get() && displayGeneration == suspensionGeneration && !guestSuspended)
                        LOGGER.warn("SPICE bridge attempt {} failed: {}", failures + 1, error.toString());
                }
                if (displayGeneration == suspensionGeneration && !guestSuspended && ++failures >= MAX_ATTEMPTS)
                    status = tr("Экран SPICE отключён. См. spice-viewer.log в папке ВМ");
            }
        } catch (IOException | LinkageError error) {
            if (!closed.get()) {
                status = tr("Не удалось запустить SPICE. См. журнал Minecraft");
                LOGGER.error("Could not start the FoxBook SPICE bridge", error);
            }
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        }
    }

    private void connect(BundledSpice runtime) throws IOException, InterruptedException {
        try (SpiceFrameMap mapping = SpiceFrameMap.create(dataDirectory)) {
            Attempt attempt = new Attempt(launch(runtime, mapping.descriptor()));
            synchronized (frameLock) {
                current = attempt;
            }
            daemon("SPICE input pipe", attempt::write);
            try (DataInputStream in = new DataInputStream(new BufferedInputStream(attempt.process.getInputStream()))) {
                while (!closed.get()) {
                    int type = in.read();
                    if (type < 0) {
                        if (attempt.process.waitFor(250, TimeUnit.MILLISECONDS)
                                && attempt.process.exitValue() == NATIVE_RUNTIME_MISSING) throw new NativeRuntimeMissing();
                        throw new IOException("SPICE bridge exited");
                    }
                    mapping.unlinkFile();
                    attempt.lastMessage = System.nanoTime();
                    switch (type) {
                        case HEARTBEAT -> { }
                        case INPUT_READY -> attempt.inputReady = true;
                        case INPUT_LOST -> attempt.inputReady = false;
                        case FRAME -> readFrame(in, mapping, attempt);
                        default -> throw new IOException("Unknown SPICE bridge message " + type);
                    }
                }
            } finally {
                synchronized (frameLock) {
                    current = null;
                    pending = null;
                }
                attempt.stop();
            }
        }
    }

    private void readFrame(DataInputStream in, SpiceFrameMap mapping, Attempt attempt) throws IOException {
        int width = in.readInt(), height = in.readInt();
        Region region = new Region(in.readInt(), in.readInt(), in.readInt(), in.readInt());
        if (!region.fits(width, height)) throw new IOException("Invalid SPICE frame bounds");
        VarHandle.fullFence();
        synchronized (frameLock) {
            if (pending != null) throw new IOException("Unacknowledged SPICE frame overwritten");
            pending = new Frame(width, height, region, mapping.bytes().slice(0, region.bytes()));
        }
        attempt.hasFrame = true;
        status = tr("SPICE подключён");
    }

    private Process launch(BundledSpice runtime, String mapName) throws IOException {
        boolean windows = HostPlatform.current() == HostPlatform.WINDOWS;
        Path java = Path.of(System.getProperty("java.home"), "bin", windows ? "javaw.exe" : "java");
        ProcessBuilder builder = new ProcessBuilder(java.toString(), "-Xms8m", "-Xmx64m",
                "-XX:+UseSerialGC", "--enable-native-access=ALL-UNNAMED", "-Djna.nosys=true",
                "-Djna.library.path=" + runtime.bin(), "-cp", runtime.bridgeJar().toString(),
                SpiceBridgeMain.class.getName(), Integer.toString(port), mapName, Integer.toString(displayFps));
        builder.directory(runtime.bin().toFile());
        builder.redirectError(ProcessBuilder.Redirect.appendTo(dataDirectory.resolve("spice-viewer.log").toFile()));
        if (windows) {
            var env = builder.environment();
            env.put("PATH", runtime.bin() + File.pathSeparator + env.getOrDefault("PATH", ""));
            env.put("GIO_EXTRA_MODULES", runtime.root().resolve("lib/gio/modules").toString());
            String plugins = runtime.root().resolve("lib/gstreamer-1.0").toString();
            env.put("GST_PLUGIN_PATH", plugins);
            env.put("GST_PLUGIN_SYSTEM_PATH", plugins);
            env.put("GST_REGISTRY", dataDirectory.resolve("spice-gstreamer-registry.bin").toString());
        }
        return builder.start();
    }

    private void monitor() {
        try {
            while (!closed.get()) {
                GuestState state = guestStateProbe.get();
                if (state == GuestState.SHUTDOWN) {
                    guestStopped = true;
                    close();
                    return;
                }
                Attempt attempt = current;
                if (state == GuestState.SUSPENDED) {
                    if (!guestSuspended) {
                        guestSuspended = true;
                        suspensionGeneration++;
                        LOGGER.info("Linux entered ACPI sleep. Holding the SPICE connection until wakeup");
                    }
                    if (attempt != null) attempt.stop();
                } else if (guestSuspended && state == GuestState.RUNNING) {
                    status = tr("Подключение экрана после сна…");
                    guestSuspended = false;
                } else if (!guestSuspended && attempt != null) {
                    long now = System.nanoTime();
                    if (attempt.overloaded || now - attempt.lastMessage > TimeUnit.SECONDS.toNanos(12)
                            || (!attempt.hasFrame && now - attempt.started > TimeUnit.SECONDS.toNanos(30))) {
                        LOGGER.warn("SPICE bridge stopped responding. Restarting its display connection");
                        attempt.stop();
                    }
                }
                Thread.sleep(1500);
            }
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        }
    }

    @Override public void close() {
        if (!closed.compareAndSet(false, true)) return;
        Attempt attempt = current;
        if (attempt != null) daemon("SPICE close", attempt::stop);
    }

    private static void daemon(String name, Runnable work) {
        Thread thread = new Thread(work, "FoxBook " + name);
        thread.setDaemon(true);
        thread.start();
    }

    public record Frame(int width, int height, Region region, ByteBuffer rgba) {}

    private static final class NativeRuntimeMissing extends IOException {}

    private static final class Attempt {
        final Process process;
        final long started = System.nanoTime();
        private final LinkedBlockingDeque<Command> queue = new LinkedBlockingDeque<>(256);
        private final AtomicBoolean stopping = new AtomicBoolean();
        volatile long lastMessage = started;
        volatile boolean inputReady, hasFrame, displayedFrame, overloaded;

        Attempt(Process process) { this.process = process; }

        synchronized void enqueue(Command command) {
            if (stopping.get()) return;
            Command last = queue.peekLast();
            if (command.type() == MOVE && last != null && last.type() == MOVE) queue.removeLastOccurrence(last);
            if (!queue.offerLast(command)) overloaded = true;
        }

        void write() {
            try (DataOutputStream out = new DataOutputStream(new BufferedOutputStream(process.getOutputStream()))) {
                while (!stopping.get()) {
                    Command command = queue.pollFirst(100, TimeUnit.MILLISECONDS);
                    if (command == null || stopping.get()) continue;
                    command.write(out);
                    out.flush();
                }
                new Command(RELEASE_INPUT).write(out);
                out.flush();
                // Closing stdin lets the bridge exit after releasing guest input.
            } catch (IOException ignored) {
                // The bridge may have exited first.
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
            }
        }

        void stop() {
            if (!stopping.compareAndSet(false, true)) return;
            inputReady = false;
            try {
                if (!process.waitFor(750, TimeUnit.MILLISECONDS)) process.destroyForcibly();
            } catch (InterruptedException interrupted) {
                process.destroyForcibly();
                Thread.currentThread().interrupt();
            }
        }
    }
}
