package dev.fabriclinuxvm.vm;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.Comparator;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;
import java.util.zip.ZipFile;

/** Downloads and safely extracts the preinstalled guest disk off the render thread. */
public final class DefaultDiskDownload implements Runnable {
    public static final String DOWNLOAD_URL = "https://drive.google.com/uc?export=download&id=1Ba0O3F7VlRvG9ZzA467KKVwUuErfd5-a";
    private final Path destination;
    private volatile String stage = "Подготовка загрузки…";
    private volatile long completed;
    private volatile long total;
    private volatile boolean done;
    private volatile Throwable failure;

    public DefaultDiskDownload(Path destination) { this.destination = destination.toAbsolutePath().normalize(); }
    public String stage() { return stage; }
    public long completed() { return completed; }
    public long total() { return total; }
    public boolean done() { return done; }
    public Throwable failure() { return failure; }

    @Override public void run() {
        Path zip = destination.resolve("default-linux-disk.zip.part");
        Path staging = destination.resolve("default-linux-disk.extracting");
        try {
            Files.createDirectories(destination);
            Files.deleteIfExists(zip);
            stage = "Скачивание образа…";
            download(zip);
            stage = "Распаковка образа…";
            completed = 0;
            total = uncompressedSize(zip);
            deleteTree(staging);
            Files.createDirectories(staging);
            Path disk = extractDisk(zip, staging);
            Path finalDisk = destination.resolve("arch-linux.qcow2");
            if (Files.exists(finalDisk)) throw new IOException("В этой папке уже есть arch-linux.qcow2; существующий диск оставлен без изменений.");
            try { Files.move(disk, finalDisk, StandardCopyOption.ATOMIC_MOVE); }
            catch (java.nio.file.AtomicMoveNotSupportedException ignored) { Files.move(disk, finalDisk); }
            deleteTree(staging);
            Files.deleteIfExists(zip);
            stage = "Образ готов: " + finalDisk.getFileName();
        } catch (Throwable error) {
            failure = error;
            stage = "Ошибка загрузки: " + (error.getMessage() == null ? error.getClass().getSimpleName() : error.getMessage());
            try { deleteTree(staging); } catch (IOException ignored) { }
        } finally { done = true; }
    }

    private void download(Path zip) throws IOException {
        HttpURLConnection connection = (HttpURLConnection) URI.create(DOWNLOAD_URL).toURL().openConnection();
        connection.setInstanceFollowRedirects(true);
        connection.setConnectTimeout(20_000);
        connection.setReadTimeout(60_000);
        connection.setRequestProperty("User-Agent", "FoxBook-VM/0.1.0");
        try {
            int statusCode = connection.getResponseCode();
            if (statusCode < 200 || statusCode >= 300) throw new IOException("Google Drive ответил HTTP " + statusCode);
            String type = connection.getContentType();
            if (type != null && type.toLowerCase().contains("text/html"))
                throw new IOException("Google Drive вернул страницу подтверждения вместо ZIP. Проверьте, что ссылка открыта для скачивания.");
            total = connection.getContentLengthLong();
            try (InputStream input = connection.getInputStream(); OutputStream output = Files.newOutputStream(zip)) {
                byte[] buffer = new byte[1024 * 1024];
                int read;
                while ((read = input.read(buffer)) != -1) { output.write(buffer, 0, read); completed += read; }
            }
            if (Files.size(zip) < 4) throw new IOException("Загруженный файл слишком мал и не похож на ZIP.");
        } finally { connection.disconnect(); }
    }

    private Path extractDisk(Path zip, Path staging) throws IOException {
        Path found = null;
        try (ZipInputStream input = new ZipInputStream(Files.newInputStream(zip))) {
            ZipEntry entry;
            byte[] buffer = new byte[1024 * 1024];
            while ((entry = input.getNextEntry()) != null) {
                Path output = staging.resolve(entry.getName()).normalize();
                if (!output.startsWith(staging)) throw new IOException("Архив содержит небезопасный путь.");
                if (entry.isDirectory()) { Files.createDirectories(output); continue; }
                Files.createDirectories(output.getParent());
                try (OutputStream stream = Files.newOutputStream(output)) {
                    int read;
                    while ((read = input.read(buffer)) != -1) { stream.write(buffer, 0, read); completed += read; }
                }
                if (output.getFileName().toString().toLowerCase().endsWith(".qcow2")) {
                    if (found != null) throw new IOException("В ZIP найдено больше одного qcow2-диска.");
                    found = output;
                }
            }
        }
        if (found == null || !Files.isRegularFile(found) || Files.size(found) < 1024 * 1024)
            throw new IOException("В архиве не найден корректный qcow2-образ.");
        return found;
    }

    private static long uncompressedSize(Path zip) throws IOException {
        long size = 0;
        try (ZipFile archive = new ZipFile(zip.toFile())) {
            var entries = archive.entries();
            while (entries.hasMoreElements()) {
                long entrySize = entries.nextElement().getSize();
                if (entrySize > 0) size = Math.addExact(size, entrySize);
            }
        }
        return size;
    }

    private static void deleteTree(Path path) throws IOException {
        if (!Files.exists(path)) return;
        try (var files = Files.walk(path)) {
            for (Path item : files.sorted(Comparator.reverseOrder()).toList()) Files.deleteIfExists(item);
        }
    }
}
