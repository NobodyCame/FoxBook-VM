package dev.fabriclinuxvm.bridge;

import com.sun.jna.Native;
import com.sun.jna.Pointer;
import com.sun.jna.WString;
import com.sun.jna.win32.StdCallLibrary;
import dev.fabriclinuxvm.platform.HostPlatform;

import java.io.Closeable;
import java.io.IOException;
import java.lang.foreign.Arena;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.UUID;

/** Shared pixels backed by a Windows pagefile mapping or a private Linux mmap file. */
public final class SpiceFrameMap implements Closeable {
    private static final int PAGE_READWRITE = 4;
    private static final int FILE_MAP_WRITE = 2;
    private static final int FILE_MAP_READ = 4;
    private final String descriptor;
    private final ByteBuffer bytes;
    private final Closeable unmap;
    private Path temporaryFile;

    private SpiceFrameMap(String descriptor, ByteBuffer bytes, Closeable unmap) {
        this.descriptor = descriptor;
        this.bytes = bytes;
        this.unmap = unmap;
    }

    private static SpiceFrameMap windowsMap(String name, Pointer handle, int access) throws IOException {
        if (handle == null) throw failure("Open SPICE frame map");
        Pointer address = Win32.INSTANCE.MapViewOfFile(handle, access, 0, 0, SpiceBridgeProtocol.MAP_BYTES);
        if (address == null) {
            IOException error = failure("Map SPICE frame buffer");
            Win32.INSTANCE.CloseHandle(handle);
            throw error;
        }
        return new SpiceFrameMap(name, address.getByteBuffer(0, SpiceBridgeProtocol.MAP_BYTES), () -> {
            Win32.INSTANCE.UnmapViewOfFile(address);
            Win32.INSTANCE.CloseHandle(handle);
        });
    }

    public static SpiceFrameMap create(Path workingDirectory) throws IOException {
        return HostPlatform.current() == HostPlatform.WINDOWS ? createWindows() : createLinux(workingDirectory);
    }

    private static SpiceFrameMap createWindows() throws IOException {
        String name = "Local\\FoxBookVM-" + UUID.randomUUID();
        Pointer handle = Win32.INSTANCE.CreateFileMappingW(Pointer.createConstant(-1L), null,
                PAGE_READWRITE, 0, SpiceBridgeProtocol.MAP_BYTES, new WString(name));
        if (handle != null && Native.getLastError() == 183) {
            Win32.INSTANCE.CloseHandle(handle);
            throw new IOException("SPICE frame map already exists");
        }
        return windowsMap(name, handle, FILE_MAP_READ);
    }

    private static SpiceFrameMap createLinux(Path workingDirectory) throws IOException {
        Path sharedMemory = Path.of("/dev/shm");
        try {
            if (Files.isWritable(sharedMemory) && Files.getFileStore(sharedMemory).getUsableSpace() >= SpiceBridgeProtocol.MAP_BYTES)
                return createLinuxFile(sharedMemory);
        } catch (IOException ignored) {
            // Fall back to the instance directory when /dev/shm is unavailable.
        }
        return createLinuxFile(workingDirectory.toAbsolutePath());
    }

    private static SpiceFrameMap createLinuxFile(Path directory) throws IOException {
        Path file = Files.createTempFile(directory, "foxbook-frame-", ".map",
                PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")));
        try {
            SpiceFrameMap mapping = linuxMap(file, true);
            mapping.temporaryFile = file;
            return mapping;
        } catch (IOException | RuntimeException error) {
            Files.deleteIfExists(file);
            throw error;
        }
    }

    private static SpiceFrameMap linuxMap(Path file, boolean owner) throws IOException {
        Arena arena = Arena.ofShared();
        try (FileChannel channel = FileChannel.open(file, StandardOpenOption.READ, StandardOpenOption.WRITE)) {
            if (!owner && channel.size() != SpiceBridgeProtocol.MAP_BYTES)
                throw new IOException("SPICE shared memory is the wrong size");
            ByteBuffer bytes = channel.map(FileChannel.MapMode.READ_WRITE, 0, SpiceBridgeProtocol.MAP_BYTES, arena)
                    .asByteBuffer();
            return new SpiceFrameMap(file.toString(), owner ? bytes.asReadOnlyBuffer() : bytes, arena::close);
        } catch (IOException | RuntimeException error) {
            arena.close();
            throw error;
        }
    }

    public static SpiceFrameMap openForWriting(String name) throws IOException {
        if (HostPlatform.current() == HostPlatform.LINUX) return linuxMap(Path.of(name), false);
        return windowsMap(name, Win32.INSTANCE.OpenFileMappingW(FILE_MAP_WRITE, false, new WString(name)),
                FILE_MAP_WRITE);
    }

    public ByteBuffer bytes() { return bytes; }
    public String descriptor() { return descriptor; }

    /** Linux mappings remain valid after unlinking once both processes have opened the file. */
    public void unlinkFile() throws IOException {
        if (temporaryFile == null) return;
        Files.deleteIfExists(temporaryFile);
        temporaryFile = null;
    }

    @Override public void close() throws IOException {
        try {
            unmap.close();
        } finally {
            unlinkFile();
        }
    }

    private static IOException failure(String action) {
        return new IOException(action + " failed (Win32 " + Native.getLastError() + ")");
    }

    private interface Win32 extends StdCallLibrary {
        Win32 INSTANCE = Native.load("kernel32", Win32.class);
        Pointer CreateFileMappingW(Pointer file, Pointer attributes, int protect, int high, int low, WString name);
        Pointer OpenFileMappingW(int access, boolean inherit, WString name);
        Pointer MapViewOfFile(Pointer handle, int access, int offsetHigh, int offsetLow, long bytes);
        boolean UnmapViewOfFile(Pointer view);
        boolean CloseHandle(Pointer handle);
    }
}
