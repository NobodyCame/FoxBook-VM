package dev.fabriclinuxvm.vm;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.CookieManager;
import java.net.CookiePolicy;
import java.net.HttpCookie;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;
import java.util.zip.ZipFile;

/** Downloads and safely extracts the preinstalled guest disk off the render thread. */
public final class DefaultDiskDownload implements Runnable {
    public static final String DOWNLOAD_URL =
        "https://drive.google.com/uc?export=download&id=1Ba0O3F7VlRvG9ZzA467KKVwUuErfd5-a";

    private static final String USER_AGENT = "Mozilla/5.0 FoxBook-VM";
    private static final int MAX_CONFIRMATION_HTML = 2_000_000;

    private final Path destination;
    private volatile String stage = "Подготовка загрузки…";
    private volatile long completed;
    private volatile long total;
    private volatile boolean done;
    private volatile Throwable failure;
    private volatile boolean cancelRequested;
    private volatile Thread workerThread;
    private volatile InputStream activeInput;

    public DefaultDiskDownload(Path destination) {
        this.destination = destination.toAbsolutePath().normalize();
    }

    public String stage() { return stage; }
    public long completed() { return completed; }
    public long total() { return total; }
    public boolean done() { return done; }
    public Throwable failure() { return failure; }
    public boolean isCancelled() { return cancelRequested && done; }
    public boolean isCancelRequested() { return cancelRequested; }

    /** Requests cancellation and interrupts any blocking network read. */
    public void cancel() {
        if (done) return;
        cancelRequested = true;
        stage = "Отмена загрузки…";
        InputStream input = activeInput;
        if (input != null) {
            try { input.close(); } catch (IOException ignored) { }
        }
        Thread thread = workerThread;
        if (thread != null) thread.interrupt();
    }

    private void checkCancelled() throws InterruptedException {
        if (cancelRequested || Thread.currentThread().isInterrupted()) {
            throw new InterruptedException("Загрузка отменена пользователем.");
        }
    }

    @Override
    public void run() {
        workerThread = Thread.currentThread();
        Path zip = destination.resolve("default-linux-disk.zip.part");
        Path staging = destination.resolve("default-linux-disk.extracting");

        try {
            checkCancelled();
            Files.createDirectories(destination);
            Files.deleteIfExists(zip);

            stage = "Скачивание образа…";
            download(zip);
            checkCancelled();

            stage = "Распаковка образа…";
            completed = 0;
            total = uncompressedSize(zip);
            deleteTree(staging);
            Files.createDirectories(staging);

            Path disk = extractDisk(zip, staging);
            checkCancelled();

            Path finalDisk = destination.resolve("arch-linux.qcow2");
            if (Files.exists(finalDisk)) {
                throw new IOException(
                    "В этой папке уже есть arch-linux.qcow2; существующий диск оставлен без изменений."
                );
            }

            checkCancelled();
            try {
                Files.move(disk, finalDisk, StandardCopyOption.ATOMIC_MOVE);
            } catch (java.nio.file.AtomicMoveNotSupportedException ignored) {
                Files.move(disk, finalDisk);
            }

            deleteTree(staging);
            Files.deleteIfExists(zip);
            stage = "Образ готов: " + finalDisk.getFileName();
        } catch (Throwable error) {
            if (cancelRequested || error instanceof InterruptedException) {
                failure = null;
                stage = "Загрузка отменена";
                try { Files.deleteIfExists(zip); } catch (IOException ignored) { }
                try { deleteTree(staging); } catch (IOException ignored) { }
                Thread.interrupted();
            } else {
                failure = error;
                stage = "Ошибка загрузки: " +
                    (error.getMessage() == null
                        ? error.getClass().getSimpleName()
                        : error.getMessage());
                try { deleteTree(staging); } catch (IOException ignored) { }
            }
        } finally {
            activeInput = null;
            workerThread = null;
            done = true;
        }
    }

    /**
     * Downloads a Google Drive file and follows its large-file confirmation form.
     * HttpClient keeps cookies across requests and redirects.
     */
    private void download(Path zip) throws IOException, InterruptedException {
        CookieManager cookies = new CookieManager(null, CookiePolicy.ACCEPT_ALL);
        HttpClient client = HttpClient.newBuilder()
            .cookieHandler(cookies)
            .followRedirects(HttpClient.Redirect.NORMAL)
            .connectTimeout(Duration.ofSeconds(20))
            .build();

        checkCancelled();
        URI requestUri = URI.create(DOWNLOAD_URL);
        HttpResponse<InputStream> response = send(client, requestUri, "GET", null);
        checkCancelled();

        String contentType = response.headers()
            .firstValue("Content-Type").orElse("");

        if (isHtml(contentType)) {
            String html;
            try (InputStream body = response.body()) {
                activeInput = body;
                html = new String(
                    body.readNBytes(MAX_CONFIRMATION_HTML),
                    StandardCharsets.UTF_8
                );
            } finally {
                activeInput = null;
            }
            checkCancelled();

            FormData form = parseConfirmationForm(html, response.uri());
            if (form == null) {
                throw new IOException(
                    "Google Drive показал страницу подтверждения, " +
                    "но форма Download anyway не найдена. " +
                    "Возможно, Google изменил страницу или файл требует доступа."
                );
            }

            stage = "Подтверждение загрузки Google Drive…";
            checkCancelled();
            response = send(client, form.action, form.method, form.fields);
            checkCancelled();
            contentType = response.headers()
                .firstValue("Content-Type").orElse("");
        }

        try (InputStream input = response.body()) {
            activeInput = input;
            if (isHtml(contentType)) {
                String body = new String(
                    input.readNBytes(100_000), StandardCharsets.UTF_8
                );
                throw new IOException(
                    "Google Drive вместо ZIP вернул HTML после подтверждения. " +
                    "Проверьте доступ к файлу. Ответ: " + shorten(body)
                );
            }

            total = response.headers()
                .firstValueAsLong("Content-Length").orElse(-1L);
            completed = 0;

            try (OutputStream output = Files.newOutputStream(zip)) {
                byte[] buffer = new byte[1024 * 1024];
                int read;
                while ((read = input.read(buffer)) != -1) {
                    checkCancelled();
                    output.write(buffer, 0, read);
                    completed += read;
                }
            }
        } catch (IOException error) {
            if (cancelRequested) throw new InterruptedException("Загрузка отменена.");
            throw error;
        } finally {
            activeInput = null;
        }

        checkCancelled();
        verifyZip(zip);
    }

    private static HttpResponse<InputStream> send(
        HttpClient client,
        URI uri,
        String method,
        Map<String, String> fields
    ) throws IOException, InterruptedException {
        HttpRequest.Builder builder = HttpRequest.newBuilder(uri)
            .timeout(Duration.ofMinutes(5))
            .header("User-Agent", USER_AGENT)
            .header("Accept", "text/html,application/octet-stream,*/*");

        if ("POST".equalsIgnoreCase(method)) {
            String body = encodeFields(fields);
            builder.header(
                "Content-Type", "application/x-www-form-urlencoded"
            ).POST(HttpRequest.BodyPublishers.ofString(body));
        } else {
            URI target = uri;
            if (fields != null && !fields.isEmpty()) {
                target = URI.create(appendQuery(uri.toString(), encodeFields(fields)));
                builder.uri(target);
            }
            builder.GET();
        }

        HttpResponse<InputStream> response = client.send(
            builder.build(), HttpResponse.BodyHandlers.ofInputStream()
        );

        int status = response.statusCode();
        if (status < 200 || status >= 300) {
            try { response.body().close(); } catch (IOException ignored) { }
            throw new IOException("Google Drive ответил HTTP " + status);
        }
        return response;
    }

    private static boolean isHtml(String contentType) {
        return contentType != null &&
            contentType.toLowerCase().contains("text/html");
    }

    private static void verifyZip(Path zip) throws IOException {
        byte[] signature = new byte[4];
        try (InputStream input = Files.newInputStream(zip)) {
            if (input.read(signature) != 4 ||
                signature[0] != 'P' || signature[1] != 'K') {
                Files.deleteIfExists(zip);
                throw new IOException(
                    "Google Drive вернул не ZIP-архив. " +
                    "Возможно, подтверждение загрузки не удалось."
                );
            }
        }
        if (Files.size(zip) < 4) {
            Files.deleteIfExists(zip);
            throw new IOException("Загруженный файл слишком мал и не похож на ZIP.");
        }
    }

    private static final class FormData {
        URI action;
        String method;
        final Map<String, String> fields = new LinkedHashMap<>();
    }

    private static FormData parseConfirmationForm(String html, URI pageUri)
        throws IOException {
        Matcher forms = Pattern.compile(
            "(?is)<form\\b([^>]*)>(.*?)</form>"
        ).matcher(html);

        while (forms.find()) {
            String attributes = forms.group(1);
            String contents = forms.group(2);
            String actionValue = getAttribute(attributes, "action");
            if (actionValue == null || actionValue.isBlank()) continue;

            FormData form = new FormData();
            try {
                form.action = pageUri.resolve(htmlDecode(actionValue));
            } catch (IllegalArgumentException ex) {
                continue;
            }

            String method = getAttribute(attributes, "method");
            form.method = method == null ? "GET" : method.toUpperCase();
            if (!form.method.equals("GET") && !form.method.equals("POST")) {
                continue;
            }

            Matcher inputs = Pattern.compile(
                "(?is)<input\\b([^>]*)>"
            ).matcher(contents);
            while (inputs.find()) {
                String input = inputs.group(1);
                String name = getAttribute(input, "name");
                String value = getAttribute(input, "value");
                String type = getAttribute(input, "type");

                if (name == null || name.isBlank()) continue;
                if (type != null &&
                    (type.equalsIgnoreCase("checkbox") ||
                     type.equalsIgnoreCase("radio") ||
                     type.equalsIgnoreCase("file") ||
                     type.equalsIgnoreCase("reset"))) {
                    continue;
                }
                form.fields.put(htmlDecode(name), htmlDecode(value == null ? "" : value));
            }

            // Google Drive confirmation forms normally include confirm/uuid fields.
            // Prefer a form that looks like a download form over unrelated forms.
            String searchable = (form.action + " " + form.fields.keySet()).toLowerCase();
            if (searchable.contains("download") ||
                form.fields.containsKey("confirm") ||
                form.fields.containsKey("uuid") ||
                form.fields.containsKey("id")) {
                return form;
            }
        }
        return null;
    }

    private static String getAttribute(String html, String name) {
        Matcher matcher = Pattern.compile(
            "(?i)\\b" + Pattern.quote(name) +
            "\\s*=\\s*(?:\"([^\"]*)\"|'([^']*)'|([^\\s>]+))"
        ).matcher(html);
        if (!matcher.find()) return null;
        for (int i = 1; i <= 3; i++) {
            if (matcher.group(i) != null) return matcher.group(i);
        }
        return null;
    }

    private static String htmlDecode(String value) {
        if (value == null) return null;
        String decoded = value
            .replace("&amp;", "&")
            .replace("&quot;", "\"")
            .replace("&#39;", "'")
            .replace("&apos;", "'")
            .replace("&lt;", "<")
            .replace("&gt;", ">");

        Matcher numeric = Pattern.compile("&#(x[0-9a-fA-F]+|[0-9]+);").matcher(decoded);
        StringBuffer result = new StringBuffer();
        while (numeric.find()) {
            try {
                String token = numeric.group(1);
                int codePoint = token.startsWith("x") || token.startsWith("X")
                    ? Integer.parseInt(token.substring(1), 16)
                    : Integer.parseInt(token);
                numeric.appendReplacement(
                    result, Matcher.quoteReplacement(new String(Character.toChars(codePoint)))
                );
            } catch (RuntimeException ignored) {
                numeric.appendReplacement(result, Matcher.quoteReplacement(numeric.group()));
            }
        }
        numeric.appendTail(result);
        return result.toString();
    }

    private static String encodeFields(Map<String, String> fields) {
        if (fields == null || fields.isEmpty()) return "";
        StringBuilder result = new StringBuilder();
        for (Map.Entry<String, String> entry : fields.entrySet()) {
            if (result.length() > 0) result.append('&');
            result.append(URLEncoder.encode(entry.getKey(), StandardCharsets.UTF_8));
            result.append('=');
            result.append(URLEncoder.encode(entry.getValue(), StandardCharsets.UTF_8));
        }
        return result.toString();
    }

    private static String appendQuery(String url, String query) {
        if (query.isEmpty()) return url;
        return url + (url.contains("?") ? "&" : "?") + query;
    }

    private static String shorten(String value) {
        String compact = value.replaceAll("\\s+", " ").trim();
        return compact.length() <= 300 ? compact : compact.substring(0, 300) + "…";
    }

    private Path extractDisk(Path zip, Path staging) throws IOException, InterruptedException {
        Path found = null;
        try (ZipInputStream input = new ZipInputStream(Files.newInputStream(zip))) {
            ZipEntry entry;
            byte[] buffer = new byte[1024 * 1024];
            while ((entry = input.getNextEntry()) != null) {
                checkCancelled();
                Path output = staging.resolve(entry.getName()).normalize();
                if (!output.startsWith(staging)) {
                    throw new IOException("Архив содержит небезопасный путь.");
                }
                if (entry.isDirectory()) {
                    Files.createDirectories(output);
                    continue;
                }
                Files.createDirectories(output.getParent());
                try (OutputStream stream = Files.newOutputStream(output)) {
                    int read;
                    while ((read = input.read(buffer)) != -1) {
                        checkCancelled();
                        stream.write(buffer, 0, read);
                        completed += read;
                    }
                }
                if (output.getFileName().toString().toLowerCase().endsWith(".qcow2")) {
                    if (found != null) {
                        throw new IOException("В ZIP найдено больше одного qcow2-диска.");
                    }
                    found = output;
                }
            }
        }

        if (found == null || !Files.isRegularFile(found) ||
            Files.size(found) < 1024 * 1024) {
            throw new IOException("В архиве не найден корректный qcow2-образ.");
        }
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
            for (Path item : files.sorted(Comparator.reverseOrder()).toList()) {
                Files.deleteIfExists(item);
            }
        }
    }
}
