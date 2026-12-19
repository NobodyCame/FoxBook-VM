package dev.fabriclinuxvm.bridge;

import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;

/** Control messages travel over private child-process pipes. Pixels travel through shared memory. */
public final class SpiceBridgeProtocol {
    public static final int NATIVE_RUNTIME_MISSING = 78;
    public static final int MAX_WIDTH = 3840;
    public static final int MAX_HEIGHT = 2160;
    public static final int MAP_BYTES = MAX_WIDTH * MAX_HEIGHT * 4;
    public static final int FRAME = 1, INPUT_READY = 2, INPUT_LOST = 3, HEARTBEAT = 4;
    public static final int FRAME_CONSUMED = 1, KEY = 2, MOVE = 3, BUTTON = 4, WHEEL = 5, RELEASE_INPUT = 6;

    private SpiceBridgeProtocol() {}

    public record Command(int type, int a, int b, int c, int d) {
        public Command(int type) { this(type, 0, 0, 0, 0); }

        public static Command read(DataInputStream in) throws IOException {
            return new Command(in.readUnsignedByte(), in.readInt(), in.readInt(), in.readInt(), in.readInt());
        }

        public void write(DataOutputStream out) throws IOException {
            out.writeByte(type);
            out.writeInt(a);
            out.writeInt(b);
            out.writeInt(c);
            out.writeInt(d);
        }
    }

    public record Region(int x, int y, int width, int height) {
        public Region union(Region other) {
            int left = Math.min(x, other.x);
            int top = Math.min(y, other.y);
            return new Region(left, top, Math.max(x + width, other.x + other.width) - left,
                    Math.max(y + height, other.y + other.height) - top);
        }

        public boolean fits(int surfaceWidth, int surfaceHeight) {
            return surfaceWidth > 0 && surfaceWidth <= MAX_WIDTH
                    && surfaceHeight > 0 && surfaceHeight <= MAX_HEIGHT
                    && x >= 0 && y >= 0 && width > 0 && height > 0
                    && x <= surfaceWidth - width && y <= surfaceHeight - height;
        }

        public int bytes() { return width * height * 4; }
    }
}
