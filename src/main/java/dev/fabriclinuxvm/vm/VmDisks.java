package dev.fabriclinuxvm.vm;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;

/** Persistent images owned by a FoxBook profile. */
public final class VmDisks {
    public static final String NEW_IMAGE = "linux.qcow2";
    public static final String READY_IMAGE = "linux-ready.qcow2";
    static final String LEGACY_IMAGE = "arch-linux.qcow2";

    private VmDisks() {}

    public static boolean validName(String name) {
        return name != null && name.length() > ".qcow2".length() && name.indexOf('/') < 0
                && name.indexOf('\\') < 0 && name.indexOf(':') < 0
                && name.indexOf('\0') < 0 && name.toLowerCase(Locale.ROOT).endsWith(".qcow2");
    }

    public static List<Path> scan(Path directory) throws IOException {
        if (Files.notExists(directory)) return List.of();
        try (var files = Files.list(directory)) {
            return files.filter(file -> validName(file.getFileName().toString()) && Files.isRegularFile(file))
                    .sorted(Comparator.comparing(file -> file.getFileName().toString(), String.CASE_INSENSITIVE_ORDER))
                    .toList();
        }
    }

    static Path selected(Path directory, String name, List<Path> disks) {
        if (validName(name)) return directory.resolve(name);
        for (Path disk : disks) {
            if (disk.getFileName().toString().equalsIgnoreCase(LEGACY_IMAGE)) return disk;
        }
        for (Path disk : disks) {
            if (disk.getFileName().toString().equalsIgnoreCase(NEW_IMAGE)) return disk;
        }
        return disks.isEmpty() ? directory.resolve(NEW_IMAGE) : disks.getFirst();
    }

    static Path nextAvailable(Path directory) {
        Path disk = directory.resolve(NEW_IMAGE);
        for (int index = 2; Files.exists(disk); index++) disk = directory.resolve("linux-" + index + ".qcow2");
        return disk;
    }
}
