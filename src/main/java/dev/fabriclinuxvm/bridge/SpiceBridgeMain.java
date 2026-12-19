package dev.fabriclinuxvm.bridge;

import com.sun.jna.Callback;
import com.sun.jna.Library;
import com.sun.jna.Native;
import com.sun.jna.NativeLong;
import com.sun.jna.Pointer;
import com.sun.jna.Structure;
import com.sun.jna.ptr.IntByReference;
import dev.fabriclinuxvm.platform.HostPlatform;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.lang.invoke.VarHandle;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.IntBuffer;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.TimeUnit;

import static dev.fabriclinuxvm.bridge.SpiceBridgeProtocol.*;

/** Entry point of the isolated, windowless SpiceClientGLib process. */
public final class SpiceBridgeMain {
    private static final int OPENED = 10, CLOSED = 12, ERROR_CONNECT = 20;
    private static final int XRGB32 = 32, ARGB32 = 96, RGB555 = 16, RGB565 = 80;
    private static final int SERVER_MOUSE = 1;

    private final Spice spice;
    private final GObject objects;
    private final GLib glib;
    private final IntBuffer pixels;
    private final long frameInterval;
    private final DataOutputStream output = new DataOutputStream(new BufferedOutputStream(System.out));
    private final ArrayBlockingQueue<Command> commands = new ArrayBlockingQueue<>(256);
    private final List<Callback> callbacks = new ArrayList<>();
    private final Set<Integer> pressedKeys = new HashSet<>();
    private volatile boolean parentGone;
    private Pointer session, display, inputs;
    private ByteBuffer surface;
    private Pointer surfaceAddress;
    private final DisplayPrimary primary = new DisplayPrimary();
    private Region dirty;
    private int width, height, stride, format, buttonMask;
    private int mouseMode, lastX = -1, lastY = -1;
    private boolean inputReady, frameOutstanding;
    private long nextFrame, nextHeartbeat;
    private String failure;

    private SpiceBridgeMain(SpiceFrameMap mapping, int displayFps) {
        boolean windows = HostPlatform.current() == HostPlatform.WINDOWS;
        spice = Native.load(windows ? "libspice-client-glib-2.0-8" : "libspice-client-glib-2.0.so.8", Spice.class);
        objects = Native.load(windows ? "libgobject-2.0-0" : "libgobject-2.0.so.0", GObject.class);
        glib = Native.load(windows ? "libglib-2.0-0" : "libglib-2.0.so.0", GLib.class);
        pixels = mapping.bytes().order(ByteOrder.LITTLE_ENDIAN).asIntBuffer();
        frameInterval = TimeUnit.SECONDS.toNanos(1) / Math.clamp(displayFps, 15, 60);
    }

    public static void main(String[] args) throws IOException {
        if (args.length != 3) throw new IllegalArgumentException("Expected SPICE port, frame map name and frame rate");
        int port = Integer.parseInt(args[0]);
        if (port < 1 || port > 65535) throw new IllegalArgumentException("Invalid SPICE port");
        try (SpiceFrameMap mapping = SpiceFrameMap.openForWriting(args[1])) {
            new SpiceBridgeMain(mapping, Integer.parseInt(args[2])).run(port);
        } catch (LinkageError error) {
            error.printStackTrace(System.err);
            System.exit(NATIVE_RUNTIME_MISSING);
        }
    }

    private void run(int port) throws IOException {
        Thread reader = new Thread(this::readCommands, "FoxBook bridge input");
        reader.setDaemon(true);
        reader.start();
        session = spice.spice_session_new();
        objects.g_object_set(session, "uri", "spice://127.0.0.1:" + port, null);
        objects.g_object_set(session, "enable-audio", 0, null);
        objects.g_object_set(session, "enable-usbredir", 0, null);
        connect(session, "channel-new", (ChannelCallback) this::channelAdded);
        connect(session, "channel-destroy", (ChannelCallback) this::channelRemoved);
        Pointer loop = glib.g_main_loop_new(null, 0);
        TimerCallback timer = ignored -> {
            try {
                if (!parentGone && failure == null) {
                    pump();
                    return 1;
                }
            } catch (RuntimeException | IOException error) {
                failure = error.toString();
            }
            glib.g_main_loop_quit(loop);
            return 0;
        };
        try {
            if (spice.spice_session_connect(session) == 0) throw new IOException("SPICE connection could not start");
            glib.g_timeout_add(4, timer, null);
            glib.g_main_loop_run(loop);
            if (failure != null && !parentGone) throw new IOException(failure);
        } finally {
            releaseInput();
            spice.spice_session_disconnect(session);
            objects.g_object_unref(session);
            glib.g_main_loop_unref(loop);
            java.lang.ref.Reference.reachabilityFence(timer);
            java.lang.ref.Reference.reachabilityFence(callbacks);
        }
    }

    private void readCommands() {
        try (DataInputStream input = new DataInputStream(new BufferedInputStream(System.in))) {
            while (commands.offer(Command.read(input), 2, TimeUnit.SECONDS)) {
                // The GLib thread applies commands to the session in pipe order.
            }
        } catch (IOException ignored) {
            // Closing the Minecraft end of the pipe asks the helper to exit.
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        } finally {
            parentGone = true;
        }
    }

    private void channelAdded(Pointer ignoredSession, Pointer channel, Pointer ignoredData) {
        if (isA(channel, spice.spice_main_channel_get_type())) {
            connect(channel, "channel-event", (EventCallback) this::channelEvent);
            connect(channel, "main-mouse-update", (ObjectCallback) this::updateMouseMode);
        } else if (display == null && isA(channel, spice.spice_display_channel_get_type())) {
            display = channel;
            connect(channel, "channel-event", (EventCallback) this::channelEvent);
            connect(channel, "display-primary-create", (PrimaryCallback) this::primaryCreated);
            connect(channel, "display-primary-destroy", (ObjectCallback) (sender, data) -> clearSurface());
            connect(channel, "display-invalidate", (InvalidateCallback) this::invalidated);
            spice.spice_channel_connect(channel);
        } else if (inputs == null && isA(channel, spice.spice_inputs_channel_get_type())) {
            inputs = channel;
            connect(channel, "channel-event", (EventCallback) this::channelEvent);
            spice.spice_channel_connect(channel);
        }
    }

    private void channelRemoved(Pointer ignoredSession, Pointer channel, Pointer ignoredData) {
        if (channel.equals(display)) {
            display = null;
            clearSurface();
        }
        if (channel.equals(inputs)) {
            inputs = null;
            inputReady = false;
            pressedKeys.clear();
            buttonMask = 0;
        }
    }

    private void channelEvent(Pointer channel, int event, Pointer ignored) {
        if (event == OPENED && channel.equals(inputs)) inputReady = true;
        if (event == CLOSED || event >= ERROR_CONNECT) failure = "SPICE channel closed (event " + event + ")";
    }

    private void primaryCreated(Pointer channel, int pixelFormat, int w, int h, int rowStride,
                                int ignoredShmid, Pointer data, Pointer ignored) {
        clearSurface();
        bindPrimary(pixelFormat, w, h, rowStride, data);
    }

    private void bindPrimary(int pixelFormat, int w, int h, int rowStride, Pointer data) {
        Region full = new Region(0, 0, w, h);
        int pixelBytes = pixelFormat == RGB555 || pixelFormat == RGB565 ? 2 : 4;
        long rowBytes = Math.abs((long) rowStride);
        if (!full.fits(w, h) || data == null || rowBytes < w * pixelBytes || rowBytes > MAX_WIDTH * 4L
                || (pixelFormat != XRGB32 && pixelFormat != ARGB32 && pixelFormat != RGB555 && pixelFormat != RGB565)) {
            failure = "Unsupported SPICE primary surface " + w + "x" + h + " (format " + pixelFormat + ", stride " + rowStride + ")";
            return;
        }
        width = w;
        height = h;
        stride = rowStride;
        format = pixelFormat;
        surfaceAddress = data;
        long lastRowOffset = (long) rowStride * (h - 1);
        surface = data.getByteBuffer(Math.min(0, lastRowOffset), Math.abs(lastRowOffset) + (long) w * pixelBytes)
                .order(ByteOrder.LITTLE_ENDIAN);
        dirty = full;
    }

    private void clearSurface() {
        surface = null;
        surfaceAddress = null;
        dirty = null;
        lastX = lastY = -1;
    }

    private void invalidated(Pointer channel, int x, int y, int w, int h, Pointer ignored) {
        if (surface == null) {
            if (display != null) refreshPrimary();
            if (surface == null) return;
        }
        int left = Math.max(0, x), top = Math.max(0, y);
        int right = (int) Math.min(width, (long) x + w), bottom = (int) Math.min(height, (long) y + h);
        if (right <= left || bottom <= top) return;
        Region changed = new Region(left, top, right - left, bottom - top);
        dirty = dirty == null ? changed : dirty.union(changed);
    }

    private boolean reportedInputReady;

    private void pump() throws IOException {
        if (inputReady != reportedInputReady) {
            output.writeByte(inputReady ? INPUT_READY : INPUT_LOST);
            output.flush();
            reportedInputReady = inputReady;
        }
        for (int i = 0; i < 128; i++) {
            Command command = commands.poll();
            if (command == null) break;
            if (command.type() == FRAME_CONSUMED) frameOutstanding = false;
            else if (inputReady) handleInput(command);
        }
        long now = System.nanoTime();
        if (now >= nextHeartbeat) {
            output.writeByte(HEARTBEAT);
            output.flush();
            nextHeartbeat = now + TimeUnit.SECONDS.toNanos(1);
        }
        if (dirty != null && !frameOutstanding && now >= nextFrame) {
            // Mode switches can replace the primary buffer while the window size is unchanged.
            if (!refreshPrimary()) return;
            publish(new Region(0, 0, width, height));
            dirty = null;
            frameOutstanding = true;
            nextFrame = now + frameInterval;
        }
    }

    private boolean refreshPrimary() {
        if (spice.spice_display_get_primary(display, 0, primary) == 0) {
            clearSurface();
            return false;
        }
        if (!java.util.Objects.equals(surfaceAddress, primary.data) || primary.width != width
                || primary.height != height || primary.stride != stride || primary.format != format) {
            bindPrimary(primary.format, primary.width, primary.height, primary.stride, primary.data);
        }
        return surface != null && failure == null;
    }

    private void publish(Region region) throws IOException {
        int index = 0;
        int right = region.x() + region.width(), bottom = region.y() + region.height();
        boolean rgb16 = format == RGB555 || format == RGB565;
        for (int y = region.y(); y < bottom; y++) {
            int row = stride < 0 ? (height - 1 - y) * -stride : y * stride;
            for (int x = region.x(); x < right; x++) {
                int rgba = rgb16 ? expand16(surface.getShort(row + x * 2))
                        : (Integer.reverseBytes(surface.getInt(row + x * 4)) >>> 8) | 0xff000000;
                pixels.put(index++, rgba);
            }
        }
        VarHandle.fullFence();
        output.writeByte(FRAME);
        output.writeInt(width);
        output.writeInt(height);
        output.writeInt(region.x());
        output.writeInt(region.y());
        output.writeInt(region.width());
        output.writeInt(region.height());
        output.flush();
    }

    private int expand16(int color) {
        boolean rgb565 = format == RGB565;
        int red = (color >> (rgb565 ? 11 : 10)) & 31;
        int green = (color >> 5) & (rgb565 ? 63 : 31);
        int blue = color & 31;
        red = (red << 3) | (red >> 2);
        green = rgb565 ? (green << 2) | (green >> 4) : (green << 3) | (green >> 2);
        blue = (blue << 3) | (blue >> 2);
        return red | (green << 8) | (blue << 16) | 0xff000000;
    }

    private void handleInput(Command command) {
        switch (command.type()) {
            case KEY -> {
                if (command.b() != 0) {
                    if (pressedKeys.add(command.a())) spice.spice_inputs_key_press(inputs, command.a());
                } else if (pressedKeys.remove(command.a())) {
                    spice.spice_inputs_key_release(inputs, command.a());
                }
            }
            case MOVE -> position(command.a(), command.b());
            case BUTTON -> {
                position(command.c(), command.d());
                int mask = 1 << (command.a() - 1);
                if (command.b() != 0) {
                    buttonMask |= mask;
                    spice.spice_inputs_button_press(inputs, command.a(), buttonMask);
                } else {
                    buttonMask &= ~mask;
                    spice.spice_inputs_button_release(inputs, command.a(), buttonMask);
                }
            }
            case WHEEL -> {
                position(command.c(), command.d());
                for (int i = 0; i < command.b(); i++) {
                    spice.spice_inputs_button_press(inputs, command.a(), buttonMask);
                    spice.spice_inputs_button_release(inputs, command.a(), buttonMask);
                }
            }
            case RELEASE_INPUT -> releaseInput();
            default -> { }
        }
    }

    private void position(int x, int y) {
        if (surface == null) return;
        x = Math.clamp(x, 0, width - 1);
        y = Math.clamp(y, 0, height - 1);
        if (mouseMode == SERVER_MOUSE) {
            if (lastX >= 0) spice.spice_inputs_motion(inputs, x - lastX, y - lastY, buttonMask);
        } else {
            spice.spice_inputs_position(inputs, x, y, 0, buttonMask);
        }
        lastX = x;
        lastY = y;
    }

    private void updateMouseMode(Pointer channel, Pointer ignored) {
        IntByReference mode = new IntByReference();
        objects.g_object_get(channel, "mouse-mode", mode, null);
        mouseMode = mode.getValue();
        lastX = lastY = -1;
    }

    private void releaseInput() {
        if (!inputReady || inputs == null) return;
        lastX = lastY = -1;
        for (int key : pressedKeys) spice.spice_inputs_key_release(inputs, key);
        pressedKeys.clear();
        for (int button = 1; button <= 3; button++) {
            int mask = 1 << (button - 1);
            if ((buttonMask & mask) == 0) continue;
            buttonMask &= ~mask;
            spice.spice_inputs_button_release(inputs, button, buttonMask);
        }
    }

    private boolean isA(Pointer channel, long type) {
        return objects.g_type_check_instance_is_a(channel, type) != 0;
    }

    private void connect(Pointer object, String signal, Callback callback) {
        callbacks.add(callback);
        if (objects.g_signal_connect_data(object, signal, callback, null, null, 0).longValue() == 0)
            throw new IllegalStateException("Could not register SPICE signal " + signal);
    }

    public interface ObjectCallback extends Callback { void invoke(Pointer object, Pointer data); }
    public interface ChannelCallback extends Callback { void invoke(Pointer session, Pointer channel, Pointer data); }
    public interface EventCallback extends Callback { void invoke(Pointer channel, int event, Pointer data); }
    public interface PrimaryCallback extends Callback {
        void invoke(Pointer channel, int format, int width, int height, int stride, int shmid, Pointer pixels, Pointer data);
    }
    public interface InvalidateCallback extends Callback {
        void invoke(Pointer channel, int x, int y, int width, int height, Pointer data);
    }
    public interface TimerCallback extends Callback { int invoke(Pointer data); }

    @Structure.FieldOrder({"format", "width", "height", "stride", "shmid", "data", "marked"})
    public static final class DisplayPrimary extends Structure {
        public int format, width, height, stride, shmid;
        public Pointer data;
        public int marked;
    }

    private interface Spice extends Library {
        int spice_display_get_primary(Pointer channel, int surfaceId, DisplayPrimary primary);
        Pointer spice_session_new();
        int spice_session_connect(Pointer session);
        void spice_session_disconnect(Pointer session);
        long spice_main_channel_get_type();
        long spice_display_channel_get_type();
        long spice_inputs_channel_get_type();
        int spice_channel_connect(Pointer channel);
        void spice_inputs_key_press(Pointer channel, int scancode);
        void spice_inputs_key_release(Pointer channel, int scancode);
        void spice_inputs_position(Pointer channel, int x, int y, int display, int buttonMask);
        void spice_inputs_motion(Pointer channel, int x, int y, int buttonMask);
        void spice_inputs_button_press(Pointer channel, int button, int buttonMask);
        void spice_inputs_button_release(Pointer channel, int button, int buttonMask);
    }

    private interface GObject extends Library {
        NativeLong g_signal_connect_data(Pointer instance, String signal, Callback callback,
                                         Pointer userData, Pointer destroy, int flags);
        int g_type_check_instance_is_a(Pointer instance, long type);
        void g_object_set(Pointer object, String property, int value, Pointer terminator);
        void g_object_set(Pointer object, String property, String value, Pointer terminator);
        void g_object_get(Pointer object, String property, IntByReference value, Pointer terminator);
        void g_object_unref(Pointer object);
    }

    private interface GLib extends Library {
        Pointer g_main_loop_new(Pointer context, int running);
        void g_main_loop_run(Pointer loop);
        void g_main_loop_quit(Pointer loop);
        void g_main_loop_unref(Pointer loop);
        int g_timeout_add(int interval, TimerCallback callback, Pointer data);
    }
}
