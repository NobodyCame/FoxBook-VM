package dev.fabriclinuxvm.vm;

import com.sun.jna.Native;
import com.sun.jna.Pointer;
import com.sun.jna.ptr.IntByReference;
import com.sun.jna.win32.StdCallLibrary;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/** Runs remote-viewer as an owned native popup over the Minecraft display area. */
public final class SpiceEmbeddedViewer implements AutoCloseable {
    private static final Logger LOGGER = LoggerFactory.getLogger("FoxBook VM");
    private static final int GWL_STYLE = -16;
    private static final int GWL_EXSTYLE = -20;
    private static final int GWLP_HWNDPARENT = -8;
    private static final long WS_POPUP = 0x80000000L;
    private static final long WS_CAPTION = 0x00C00000L;
    private static final long WS_THICKFRAME = 0x00040000L;
    private static final long WS_SYSMENU = 0x00080000L;
    private static final long WS_MINIMIZEBOX = 0x00020000L;
    private static final long WS_MAXIMIZEBOX = 0x00010000L;
    private static final long WS_EX_TOOLWINDOW = 0x00000080L;
    private static final long WS_EX_APPWINDOW = 0x00040000L;
    private static final int SWP_FRAMECHANGED = 0x0020;
    private static final int SWP_SHOWWINDOW = 0x0040;
    private static final int SWP_NOACTIVATE = 0x0010;
    private static final int SWP_NOSIZE = 0x0001;
    private static final int SWP_NOMOVE = 0x0002;
    private static final int SWP_HIDEWINDOW = 0x0080;
    private static final int SW_HIDE = 0;
    private static final int SW_RESTORE = 9;
    private static final int VK_CONTROL = 0x11;
    private static final int VK_MENU = 0x12;
    private static final int VK_Q = 0x51;
    private static final int WM_HOTKEY = 0x0312;
    private static final int WM_QUIT = 0x0012;
    private static final int PM_NOREMOVE = 0x0000;
    private static final int MOD_ALT = 0x0001;
    private static final int MOD_CONTROL = 0x0002;
    private static final int MOD_NOREPEAT = 0x4000;
    private static final int CLOSE_HOTKEY_ID = 0xFB10;
    private static final int MAX_RECOVERIES_PER_MINUTE = 2;

    private final Path dataDirectory;
    private final int port;
    private final long parentHandle;
    private final AtomicBoolean closed = new AtomicBoolean();
    private final AtomicBoolean startupInProgress = new AtomicBoolean();
    private final AtomicBoolean recoveryInProgress = new AtomicBoolean();
    private final AtomicBoolean recoveryBlocked = new AtomicBoolean();
    private final AtomicBoolean watchdogStarted = new AtomicBoolean();
    private final AtomicBoolean guestStopped = new AtomicBoolean();
    private final Deque<Long> gtkFailureTimes = new ArrayDeque<>();
    private final Deque<Long> recoveryTimes = new ArrayDeque<>();
    private volatile Process process;
    private volatile long viewerHandle;
    private volatile String status = "Preparing SPICE client…";
    private volatile HotkeyCallbacks hotkeyCallbacks;
    private volatile GuestStoppedCallback guestStoppedCallback;
    private volatile GuestStateProbe guestStateProbe;
    private volatile java.util.function.BooleanSupplier qemuAliveProbe;
    private volatile Thread hotkeyThread;
    private volatile Thread hotkeyPollThread;
    private volatile int hotkeyThreadId;
    private volatile long lastHotkeyAtMillis;
    private volatile long viewerLogOffset;
    private volatile long hungSinceMillis;
    private volatile long lastGuestStateCheckMillis;
    private volatile long connectedAtMillis;
    private int lastX = Integer.MIN_VALUE;
    private int lastY = Integer.MIN_VALUE;
    private int lastWidth = -1;
    private int lastHeight = -1;

    public SpiceEmbeddedViewer(Path dataDirectory, int port, long parentHandle) {
        this.dataDirectory = dataDirectory;
        this.port = port;
        this.parentHandle = parentHandle;
    }

    public void start() {
        startHotkeyWatcher();
        launchViewerWorker("initial connection");
    }

    private void launchViewerWorker(String reason) {
        if (closed.get() || !startupInProgress.compareAndSet(false, true)) return;
        Thread starter = new Thread(() -> {
            try { startWorker(reason); }
            finally { startupInProgress.set(false); }
        }, "FoxBook VM SPICE client " + reason);
        starter.setDaemon(true);
        starter.start();
    }

    /** Only the close-laptop chord is global; ordinary keys remain available to Linux. */
    public void setHotkeyCallbacks(HotkeyCallbacks callbacks) {
        hotkeyCallbacks = callbacks;
    }

    /** Called after the guest has powered off and its SPICE listener disappears. */
    public void setGuestStoppedCallback(GuestStoppedCallback callback) {
        guestStoppedCallback = callback;
    }

    /** QMP-backed probe; avoids opening incomplete SPICE TCP connections as a heartbeat. */
    public void setGuestStateProbe(GuestStateProbe probe) {
        guestStateProbe = probe;
    }

    public void setQemuAliveProbe(java.util.function.BooleanSupplier probe) { qemuAliveProbe = probe; }

    private void startHotkeyWatcher() {
        Thread watcher = new Thread(this::runHotkeyLoop, "FoxBook VM global close hotkey");
        watcher.setDaemon(true);
        hotkeyThread = watcher;
        watcher.start();

        // Keep independent key-state polling active even when RegisterHotKey
        // succeeds. Some kiosk/SDL focus transitions consume WM_HOTKEY while
        // the OS still reports the physical Ctrl+Alt+Q chord globally.
        Thread poller = new Thread(this::pollCloseHotkeyFallback, "FoxBook VM close hotkey poller");
        poller.setDaemon(true);
        hotkeyPollThread = poller;
        poller.start();
    }

    private void runHotkeyLoop() {
        hotkeyThreadId = User32.INSTANCE.GetCurrentThreadId();
        Message message = new Message();
        message.write();
        User32.INSTANCE.PeekMessageW(message, null, 0, 0, PM_NOREMOVE);
        message.read();

        boolean registered = User32.INSTANCE.RegisterHotKey(null, CLOSE_HOTKEY_ID,
                MOD_CONTROL | MOD_ALT | MOD_NOREPEAT, VK_Q);
        try {
            if (registered) {
                while (!closed.get()) {
                    int result = User32.INSTANCE.GetMessageW(message, null, 0, 0);
                    if (result <= 0) break;
                    message.read();
                    if (message.message == WM_HOTKEY
                            && Pointer.nativeValue(message.wParam) == CLOSE_HOTKEY_ID) {
                        HotkeyCallbacks callbacks = hotkeyCallbacks;
                        if (callbacks != null && !closed.get()) dispatchCloseHotkey(callbacks);
                    }
                }
            } else {
                LOGGER.warn("Windows could not register Ctrl+Alt+Q; falling back to key-state polling");
                pollCloseHotkeyFallback();
            }
        } catch (Throwable failure) {
            if (!closed.get()) LOGGER.error("Global laptop hotkey listener failed", failure);
        } finally {
            if (registered) User32.INSTANCE.UnregisterHotKey(null, CLOSE_HOTKEY_ID);
            hotkeyThreadId = 0;
        }
    }

    private void pollCloseHotkeyFallback() {
        boolean wasDown = false;
        while (!closed.get()) {
            boolean control = keyDown(VK_CONTROL) || keyDown(0xA2) || keyDown(0xA3);
            boolean alt = keyDown(VK_MENU) || keyDown(0xA4) || keyDown(0xA5);
            boolean down = control && alt && keyDown(VK_Q);
            HotkeyCallbacks callbacks = hotkeyCallbacks;
            if (down && !wasDown && callbacks != null) dispatchCloseHotkey(callbacks);
            wasDown = down;
            try {
                Thread.sleep(8);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                return;
            }
        }
    }

    private synchronized void dispatchCloseHotkey(HotkeyCallbacks callbacks) {
        long now = System.currentTimeMillis();
        if (closed.get() || now - lastHotkeyAtMillis < 750) return;
        lastHotkeyAtMillis = now;
        callbacks.closeLaptop();
    }

    private static boolean keyDown(int key) {
        return (User32.INSTANCE.GetAsyncKeyState(key) & 0x8000) != 0;
    }

    private void startWorker(String reason) {
        try {
            BundledSpice runtime = BundledSpice.install(dataDirectory);
            status = reason.equals("initial connection")
                    ? "Waiting for QEMU SPICE…" : "Reconnecting SPICE display…";
            if (!waitForServer()) return;
            if (closed.get()) return;
            Path viewerLog = dataDirectory.resolve("spice-viewer.log");
            try { viewerLogOffset = Files.exists(viewerLog) ? Files.size(viewerLog) : 0; }
            catch (IOException ignored) { viewerLogOffset = 0; }
            ProcessBuilder builder = new ProcessBuilder(runtime.executable().toString(),
                    // Kiosk hides GTK's titlebar/toolbar and scales the guest
                    // image to the host window. Win32 then embeds that window
                    // as an owned popup inside the Minecraft viewport.
                    "--zoom=100", "--kiosk", "spice://127.0.0.1:" + port);
            builder.directory(runtime.bin().toFile()).redirectErrorStream(true)
                    .redirectOutput(ProcessBuilder.Redirect.appendTo(viewerLog.toFile()));
            Map<String, String> env = builder.environment();
            env.put("PATH", runtime.bin() + ";" + env.getOrDefault("PATH", ""));
            env.put("GTK_DATA_PREFIX", runtime.root().toString());
            env.put("GTK_EXE_PREFIX", runtime.root().toString());
            env.put("GTK_PATH", runtime.root().resolve("lib").toString());
            env.put("FONTCONFIG_PATH", runtime.root().resolve("etc").resolve("fonts").toString());
            env.put("GSETTINGS_SCHEMA_DIR", runtime.root().resolve("share").resolve("glib-2.0").resolve("schemas").toString());
            env.put("GIO_EXTRA_MODULES", runtime.root().resolve("lib").resolve("gio").resolve("modules").toString());
            env.put("GST_PLUGIN_PATH", runtime.root().resolve("lib").resolve("gstreamer-1.0").toString());
            env.put("GST_PLUGIN_SYSTEM_PATH", runtime.root().resolve("lib").resolve("gstreamer-1.0").toString());
            env.put("GST_REGISTRY", dataDirectory.resolve("spice-gstreamer-registry.bin").toString());
            Process launched = builder.start();
            process = launched;
            if (closed.get()) {
                stopViewerProcess(launched, viewerHandle);
                return;
            }
            status = "Starting native SPICE display…";
            long until = System.nanoTime() + TimeUnit.MINUTES.toNanos(3);
            while (!closed.get() && launched.isAlive() && System.nanoTime() < until) {
                long hwnd = findWindow(launched.pid());
                if (hwnd != 0) {
                    if (closed.get()) {
                        stopViewerProcess(launched, hwnd);
                        return;
                    }
                    viewerHandle = hwnd;
                    embed(hwnd);
                    status = "SPICE connected";
                    connectedAtMillis = System.currentTimeMillis();
                    hungSinceMillis = 0;
                    startWatchdog();
                    return;
                }
                Thread.sleep(100);
            }
            if (!closed.get()) status = launched.isAlive()
                    ? "SPICE client window did not appear; see spice-viewer.log"
                    : "SPICE client exited; see spice-viewer.log";
        } catch (Exception e) {
            status = "SPICE startup failed: " + (e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage());
            if (e instanceof InterruptedException) Thread.currentThread().interrupt();
        }
    }

    private void startWatchdog() {
        if (!watchdogStarted.compareAndSet(false, true)) return;
        Thread watchdog = new Thread(this::watchViewer, "FoxBook VM SPICE recovery monitor");
        watchdog.setDaemon(true);
        watchdog.start();
    }

    private void watchViewer() {
        try {
            while (!closed.get()) {
                Thread.sleep(1000);
                if (closed.get() || recoveryBlocked.get() || recoveryInProgress.get()) continue;
                long now = System.currentTimeMillis();
                if (now - lastGuestStateCheckMillis >= 2000) {
                    lastGuestStateCheckMillis = now;
                    GuestStateProbe probe = guestStateProbe;
                    if (probe != null && probe.isGuestStopped()) {
                        handleGuestStopped();
                        return;
                    }
                }
                Process current = process;
                long hwnd = viewerHandle;
                if (current == null || !current.isAlive()) {
                    requestViewerRecovery("SPICE client exited");
                    continue;
                }
                if (hwnd == 0 || !User32.INSTANCE.IsWindow(new Pointer(hwnd))) {
                    requestViewerRecovery("SPICE window was lost");
                    continue;
                }

                if (User32.INSTANCE.IsWindowVisible(new Pointer(hwnd))
                        && User32.INSTANCE.IsHungAppWindow(new Pointer(hwnd))) {
                    if (hungSinceMillis == 0) hungSinceMillis = now;
                    else if (now - hungSinceMillis >= 15_000)
                        requestViewerRecovery("SPICE window stopped responding");
                } else {
                    hungSinceMillis = 0;
                }

                int gtkErrors = readNewGtkWidgetErrors();
                if (gtkErrors > 0) {
                    synchronized (gtkFailureTimes) {
                        for (int i = 0; i < gtkErrors; i++) gtkFailureTimes.addLast(now);
                        while (!gtkFailureTimes.isEmpty() && now - gtkFailureTimes.peekFirst() > 5000)
                            gtkFailureTimes.removeFirst();
                        if (gtkFailureTimes.size() >= 8)
                            requestViewerRecovery("SPICE/GTK input window became corrupted");
                    }
                }

                // Reset old recovery history after a stable minute.
                if (now - connectedAtMillis >= TimeUnit.MINUTES.toMillis(5)) {
                    synchronized (recoveryTimes) { recoveryTimes.clear(); }
                    connectedAtMillis = now;
                }
            }
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        } catch (Throwable failure) {
            if (!closed.get()) LOGGER.warn("SPICE viewer watchdog stopped", failure);
        } finally {
            watchdogStarted.set(false);
        }
    }

    private void handleGuestStopped() {
        if (!guestStopped.compareAndSet(false, true)) return;
        status = "Linux выключен · Esc закрывает экран";
        LOGGER.info("Guest SPICE endpoint went offline; stopping viewer recovery and returning focus to Minecraft");
        close();
        GuestStoppedCallback callback = guestStoppedCallback;
        if (callback != null) callback.guestStopped();
    }

    private int readNewGtkWidgetErrors() {
        Path log = dataDirectory.resolve("spice-viewer.log");
        try {
            long size = Files.size(log);
            if (size <= viewerLogOffset) return 0;
            if (size - viewerLogOffset > 64 * 1024) viewerLogOffset = size - 64 * 1024;
            int length = (int) Math.min(64 * 1024, size - viewerLogOffset);
            ByteBuffer bytes = ByteBuffer.allocate(length);
            try (FileChannel channel = FileChannel.open(log, StandardOpenOption.READ)) {
                channel.position(viewerLogOffset);
                while (bytes.hasRemaining() && channel.read(bytes) > 0) { }
            }
            viewerLogOffset += bytes.position();
            String text = new String(bytes.array(), 0, bytes.position(), StandardCharsets.UTF_8);
            int errors = 0;
            for (String line : text.split("\\R")) {
                if (line.contains("Gtk-CRITICAL") && (line.contains("GTK_IS_WIDGET")
                        || line.contains("gtk_widget_event") || line.contains("gtk_widget_grab_focus"))) errors++;
            }
            return errors;
        } catch (IOException ignored) {
            return 0;
        }
    }

    private void requestViewerRecovery(String reason) {
        if (closed.get() || recoveryBlocked.get()
                || !recoveryInProgress.compareAndSet(false, true)) return;
        synchronized (recoveryTimes) {
            long now = System.currentTimeMillis();
            while (!recoveryTimes.isEmpty() && now - recoveryTimes.peekFirst() > 60_000)
                recoveryTimes.removeFirst();
            if (recoveryTimes.size() >= MAX_RECOVERIES_PER_MINUTE) {
                recoveryBlocked.set(true);
                status = "SPICE recovery limit reached; QEMU is still running";
                recoveryInProgress.set(false);
                LOGGER.error("SPICE viewer recovery limit reached; leaving QEMU running");
                return;
            }
            recoveryTimes.addLast(now);
        }
        LOGGER.warn("Recovering SPICE display without restarting QEMU: {}", reason);
        Thread recovery = new Thread(() -> {
            try {
                status = "Recovering SPICE display…";
                long oldHandle = viewerHandle;
                viewerHandle = 0;
                resetBounds();
                stopViewerProcess(process, oldHandle);
                process = null;
                Thread.sleep(350);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
            } finally {
                recoveryInProgress.set(false);
            }
            if (!closed.get()) launchViewerWorker("recovery");
        }, "FoxBook VM SPICE display recovery");
        recovery.setDaemon(true);
        recovery.start();
    }

    private void stopViewerProcess(Process current, long hwnd) {
        if (hwnd != 0) {
            Pointer window = new Pointer(hwnd);
            if (User32.INSTANCE.IsWindow(window)) {
                User32.INSTANCE.ShowWindow(window, SW_HIDE);
                User32.INSTANCE.SetWindowPos(window, null, 0, 0, 0, 0,
                        SWP_HIDEWINDOW | SWP_NOACTIVATE | SWP_NOMOVE | SWP_NOSIZE);
            }
        }
        if (current == null) return;
        current.destroy();
        try {
            if (!current.waitFor(2, TimeUnit.SECONDS)) current.destroyForcibly();
        } catch (InterruptedException interrupted) {
            current.destroyForcibly();
            Thread.currentThread().interrupt();
        }
    }

    private void resetBounds() {
        lastX = Integer.MIN_VALUE;
        lastY = Integer.MIN_VALUE;
        lastWidth = -1;
        lastHeight = -1;
        hungSinceMillis = 0;
    }

    private boolean waitForServer() throws InterruptedException {
        for (int attempt = 0; attempt < 720 && !closed.get(); attempt++) {
            java.util.function.BooleanSupplier aliveProbe = qemuAliveProbe;
            if (aliveProbe != null && !aliveProbe.getAsBoolean()) {
                status = "QEMU завершился до запуска SPICE. Проверьте fabric-linux-vm/qemu.log";
                return false;
            }
            try (Socket socket = new Socket()) {
                socket.connect(new InetSocketAddress("127.0.0.1", port), 250);
                return true;
            } catch (IOException ignored) {
                Thread.sleep(250);
            }
        }
        if (!closed.get()) status = "QEMU SPICE не открыл порт за 3 минуты. Проверьте fabric-linux-vm/qemu.log";
        return false;
    }

    private long findWindow(long processId) {
        final long[] result = {0};
        User32.INSTANCE.EnumWindows((hwnd, data) -> {
            IntByReference pid = new IntByReference();
            User32.INSTANCE.GetWindowThreadProcessId(hwnd, pid);
            if (Integer.toUnsignedLong(pid.getValue()) == processId && User32.INSTANCE.IsWindowVisible(hwnd)) {
                result[0] = Pointer.nativeValue(hwnd);
                return false;
            }
            return true;
        }, null);
        return result[0];
    }

    private void embed(long hwndValue) {
        Pointer hwnd = new Pointer(hwndValue);
        Pointer parent = new Pointer(parentHandle);
        // Kiosk hides GTK chrome; immediately restore its monitor-wide window
        // state so the viewport manager can size it to Minecraft instead.
        User32.INSTANCE.ShowWindow(hwnd, SW_RESTORE);
        long style = User32.INSTANCE.GetWindowLongPtrW(hwnd, GWL_STYLE);
        style &= ~(WS_CAPTION | WS_THICKFRAME | WS_SYSMENU | WS_MINIMIZEBOX | WS_MAXIMIZEBOX);
        style = (style | WS_POPUP) & ~0x10000000L;
        User32.INSTANCE.SetWindowLongPtrW(hwnd, GWL_STYLE, style);
        long exStyle = User32.INSTANCE.GetWindowLongPtrW(hwnd, GWL_EXSTYLE);
        exStyle = (exStyle | WS_EX_TOOLWINDOW) & ~WS_EX_APPWINDOW;
        User32.INSTANCE.SetWindowLongPtrW(hwnd, GWL_EXSTYLE, exStyle);
        // Keep GTK's own top-level window. Reparenting it as a child of the
        // SDL/OpenGL game window let Minecraft's frame presentation cover it
        // and GTK only repainted after input. An owned popup stays compositor-
        // managed above its owner while retaining a normal GTK paint lifecycle.
        User32.INSTANCE.SetWindowLongPtrW(hwnd, GWLP_HWNDPARENT, parentHandle);
        // Keep the new GTK window hidden at its natural size until Minecraft's
        // first viewport bounds arrive. Forcing it to 1×1 made GTK compute
        // negative widget allocations and caused repeated client recoveries.
        User32.INSTANCE.SetWindowPos(hwnd, null, 0, 0, 0, 0,
                SWP_FRAMECHANGED | SWP_HIDEWINDOW | SWP_NOACTIVATE | SWP_NOMOVE | SWP_NOSIZE);
    }

    public void updateBounds(int x, int y, int width, int height, int guiWidth, int guiHeight,
                             int physicalWidth, int physicalHeight) {
        long value = viewerHandle;
        if (value == 0) return;
        double scaleX = (double) physicalWidth / Math.max(1, guiWidth);
        double scaleY = (double) physicalHeight / Math.max(1, guiHeight);
        Point topLeft = new Point();
        topLeft.x = (int) Math.round(x * scaleX);
        topLeft.y = (int) Math.round(y * scaleY);
        topLeft.write();
        User32.INSTANCE.ClientToScreen(new Pointer(parentHandle), topLeft);
        topLeft.read();
        int screenX = topLeft.x;
        int screenY = topLeft.y;
        int screenWidth = Math.max(1, (int) Math.round(width * scaleX));
        int screenHeight = Math.max(1, (int) Math.round(height * scaleY));
        if (screenX == lastX && screenY == lastY && screenWidth == lastWidth && screenHeight == lastHeight) return;
        lastX = screenX;
        lastY = screenY;
        lastWidth = screenWidth;
        lastHeight = screenHeight;
        User32.INSTANCE.SetWindowPos(new Pointer(value), new Pointer(-1L),
                screenX, screenY, screenWidth, screenHeight,
                SWP_NOACTIVATE | SWP_SHOWWINDOW);
    }

    public String status() { return status; }

    @Override public void close() {
        if (!closed.compareAndSet(false, true)) return;
        int threadId = hotkeyThreadId;
        if (threadId != 0) User32.INSTANCE.PostThreadMessageW(threadId, WM_QUIT, null, null);
        Thread watcher = hotkeyThread;
        if (watcher != null) watcher.interrupt();
        Thread poller = hotkeyPollThread;
        if (poller != null) poller.interrupt();
        long nativeWindow = viewerHandle;
        Process current = process;
        try {
            stopViewerProcess(current, nativeWindow);
        } finally {
            viewerHandle = 0;
            process = null;
            resetBounds();
            restoreMinecraftFocus();
        }
    }

    private void restoreMinecraftFocus() {
        if (parentHandle == 0) return;
        // SetActiveWindow/SetFocus only work reliably from the window's own
        // thread. Closing can originate from the global-hotkey or watchdog
        // worker, so marshal activation to Minecraft's SDL thread.
        net.minecraft.client.Minecraft minecraft = net.minecraft.client.Minecraft.getInstance();
        minecraft.execute(() -> {
            Pointer minecraftWindow = new Pointer(parentHandle);
            User32.INSTANCE.ReleaseCapture();
            User32.INSTANCE.ClipCursor(null);
            org.lwjgl.sdl.SDLVideo.SDL_RaiseWindow(minecraft.getWindow().handle());
            User32.INSTANCE.BringWindowToTop(minecraftWindow);
            User32.INSTANCE.SetForegroundWindow(minecraftWindow);
            User32.INSTANCE.SetActiveWindow(minecraftWindow);
            User32.INSTANCE.SetFocus(minecraftWindow);
        });
    }

    public interface HotkeyCallbacks {
        void closeLaptop();
    }

    public interface GuestStoppedCallback {
        void guestStopped();
    }

    public interface GuestStateProbe {
        boolean isGuestStopped();
    }

    private interface EnumWindowsProc extends StdCallLibrary.StdCallCallback {
        boolean invoke(Pointer hwnd, Pointer data);
    }

    @com.sun.jna.Structure.FieldOrder({"x", "y"})
    public static final class Point extends com.sun.jna.Structure {
        public int x;
        public int y;
    }

    private interface User32 extends StdCallLibrary {
        User32 INSTANCE = Native.load("user32", User32.class);
        boolean EnumWindows(EnumWindowsProc callback, Pointer data);
        int GetWindowThreadProcessId(Pointer hwnd, IntByReference processId);
        boolean IsWindow(Pointer hwnd);
        boolean IsWindowVisible(Pointer hwnd);
        boolean IsHungAppWindow(Pointer hwnd);
        boolean ReleaseCapture();
        boolean ClipCursor(Pointer rect);
        boolean ShowWindow(Pointer hwnd, int command);
        boolean BringWindowToTop(Pointer hwnd);
        boolean SetForegroundWindow(Pointer hwnd);
        Pointer SetActiveWindow(Pointer hwnd);
        Pointer SetFocus(Pointer hwnd);
        long GetWindowLongPtrW(Pointer hwnd, int index);
        long SetWindowLongPtrW(Pointer hwnd, int index, long value);
        boolean ClientToScreen(Pointer hwnd, Point point);
        boolean SetWindowPos(Pointer hwnd, Pointer insertAfter, int x, int y, int width, int height, int flags);
        short GetAsyncKeyState(int key);
        int GetCurrentThreadId();
        boolean PeekMessageW(Message message, Pointer hwnd, int minFilter, int maxFilter, int remove);
        int GetMessageW(Message message, Pointer hwnd, int minFilter, int maxFilter);
        boolean RegisterHotKey(Pointer hwnd, int id, int modifiers, int virtualKey);
        boolean UnregisterHotKey(Pointer hwnd, int id);
        boolean PostThreadMessageW(int threadId, int message, Pointer wParam, Pointer lParam);
    }

    @com.sun.jna.Structure.FieldOrder({"hwnd", "message", "wParam", "lParam", "time", "point", "lPrivate"})
    public static final class Message extends com.sun.jna.Structure {
        public Pointer hwnd;
        public int message;
        public Pointer wParam;
        public Pointer lParam;
        public int time;
        public Point point;
        public int lPrivate;
    }
}
