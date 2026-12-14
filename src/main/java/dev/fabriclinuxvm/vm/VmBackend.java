package dev.fabriclinuxvm.vm;

import java.nio.ByteBuffer;
import java.util.Optional;

/** Transport-neutral boundary between Minecraft and an external VM/display process. */
public interface VmBackend extends AutoCloseable {
    void start(VmConfig config) throws VmException;
    void sendInput(VmInput input) throws VmException;
    Optional<VmFrame> pollFrame();
    boolean isRunning();
    @Override void close();

    record VmFrame(int width, int height, long sequence, ByteBuffer rgba) {
        public VmFrame {
            if (width <= 0 || height <= 0) throw new IllegalArgumentException("Invalid frame size");
            if (rgba.remaining() != Math.multiplyExact(Math.multiplyExact(width, height), 4))
                throw new IllegalArgumentException("Expected tightly packed RGBA8 pixels");
        }
    }

    sealed interface VmInput permits KeyInput, PointerInput, TextInput {}
    record KeyInput(int keyCode, boolean pressed) implements VmInput {}
    record PointerInput(double x, double y, int button, boolean pressed, double wheel) implements VmInput {}
    record TextInput(String text) implements VmInput {}

    record VmConfig(java.nio.file.Path diskImage, int memoryMiB, int vcpus,
                    int displayWidth, int displayHeight) {
        public VmConfig {
            java.util.Objects.requireNonNull(diskImage, "diskImage");
            if (memoryMiB < 1024 || vcpus < 1 || displayWidth < 640 || displayHeight < 480)
                throw new IllegalArgumentException("VM resources/display below supported minimum");
        }
    }

    final class VmException extends Exception {
        public VmException(String message, Throwable cause) { super(message, cause); }
        public VmException(String message) { super(message); }
    }
}
