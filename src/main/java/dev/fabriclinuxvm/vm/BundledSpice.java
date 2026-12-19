package dev.fabriclinuxvm.vm;

import dev.fabriclinuxvm.platform.HostPlatform;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;

/** Installs the bridge and, on Windows, its bundled SPICE libraries. */
final class BundledSpice {
    private static final String RESOURCE_ROOT = "/assets/fabric-linux-vm/spice/";
    private static final String VERSION = "virt-viewer-11.0-win64-1";

    private final Path root;
    private final Path bin;
    private final Path bridgeJar;

    private BundledSpice(Path root, String bridgeName) {
        this.root = root;
        this.bin = root.resolve("bin");
        this.bridgeJar = bin.resolve(bridgeName);
    }

    static BundledSpice install(Path dataDirectory) throws IOException {
        boolean windows = HostPlatform.current() == HostPlatform.WINDOWS;
        Path root = dataDirectory.resolve("spice-runtime").resolve(windows ? VERSION : "linux-x64");
        String bridgeName;
        try (InputStream version = openResource("bridge-version.txt")) {
            bridgeName = new String(version.readAllBytes(), StandardCharsets.UTF_8).trim();
        }
        if (!bridgeName.matches("foxbook-spice-bridge-[a-zA-Z0-9._+-]+\\.jar"))
            throw new IOException("Invalid SPICE bridge filename");
        byte[] bridge;
        try (InputStream input = openResource(bridgeName)) {
            bridge = input.readAllBytes();
        }
        String hash;
        try {
            hash = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bridge), 0, 8);
        } catch (NoSuchAlgorithmException error) {
            throw new IllegalStateException("Java SHA-256 provider is unavailable", error);
        }
        String cachedName = bridgeName.substring(0, bridgeName.length() - 4) + "-" + hash + ".jar";
        BundledSpice runtime = new BundledSpice(root, cachedName);
        Path marker = root.resolve(".complete");
        Files.createDirectories(runtime.bin);
        if (windows && (!Files.isRegularFile(marker) || !Files.isRegularFile(runtime.bin.resolve("libspice-client-glib-2.0-8.dll")))) {
            runtime.extractManifest();
            Files.writeString(marker, VERSION, StandardCharsets.UTF_8);
        }
        if (!Files.isRegularFile(runtime.bridgeJar)) {
            Path temporary = Files.createTempFile(runtime.bin, "foxbook-spice-bridge-", ".tmp");
            try {
                Files.write(temporary, bridge);
                Files.move(temporary, runtime.bridgeJar, StandardCopyOption.REPLACE_EXISTING);
            } finally {
                Files.deleteIfExists(temporary);
            }
        }
        return runtime;
    }

    private static InputStream openResource(String name) throws IOException {
        InputStream input = BundledSpice.class.getResourceAsStream(RESOURCE_ROOT + name);
        if (input == null) throw new IOException("Missing SPICE runtime file: " + name);
        return input;
    }

    private void extractManifest() throws IOException {
        try (InputStream input = BundledSpice.class.getResourceAsStream(RESOURCE_ROOT + "bin-files.txt")) {
            if (input == null) throw new IOException("SPICE runtime manifest is missing");
            try (BufferedReader reader = new BufferedReader(new InputStreamReader(input, StandardCharsets.UTF_8))) {
                String name;
                while ((name = reader.readLine()) != null) {
                    if (name.isBlank()) continue;
                    Path relative = Path.of(name);
                    String normalizedName = name.replace('\\', '/');
                    boolean runtimeData = normalizedName.startsWith("lib/")
                            || normalizedName.startsWith("etc/") || normalizedName.startsWith("share/");
                    Path base = runtimeData ? root : bin;
                    Path target = base.resolve(relative).normalize();
                    if (relative.isAbsolute() || !target.startsWith(base) || name.contains(".."))
                        throw new IOException("Invalid SPICE runtime filename: " + name);
                    Files.createDirectories(target.getParent());
                    String resourceName = runtimeData ? name : "bin/" + name;
                    try (InputStream file = BundledSpice.class.getResourceAsStream(RESOURCE_ROOT + resourceName)) {
                        if (file == null) throw new IOException("Missing SPICE runtime file: " + name);
                        Files.copy(file, target, StandardCopyOption.REPLACE_EXISTING);
                    }
                }
            }
        }
    }

    Path bridgeJar() { return bridgeJar; }
    Path root() { return root; }
    Path bin() { return bin; }
}
