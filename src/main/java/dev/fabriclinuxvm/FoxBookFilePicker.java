package dev.fabriclinuxvm;

import static dev.fabriclinuxvm.FoxBookText.tr;

import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.components.EditBox;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.input.KeyEvent;
import net.minecraft.network.chat.Component;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CompletableFuture;
import java.util.function.Consumer;

import static com.mojang.blaze3d.platform.InputConstants.KEY_RETURN;
import static dev.fabriclinuxvm.FoxBookTheme.*;

/** In-game file picker for Linux desktops, including sessions without a dialog portal. */
final class FoxBookFilePicker extends Screen {
    private static final int ROW_HEIGHT = 20;
    private final Screen parent;
    private final boolean chooseFolder;
    private final Consumer<FoxBookFileDialogs.Result> callback;
    private final Path home = Path.of(System.getProperty("user.home", "/")).toAbsolutePath();
    private Path folder;
    private List<Entry> entries = List.of();
    private EditBox path;
    private String error;
    private int x, y, w, h, visibleRows, offset, scanId;
    private boolean loading, finished;

    FoxBookFilePicker(Screen parent, Path start, boolean chooseFolder, Consumer<FoxBookFileDialogs.Result> callback) {
        super(Component.literal(chooseFolder ? tr("Выбрать папку дисков") : tr("Выбрать установочный ISO")));
        this.parent = parent;
        this.folder = start == null ? home : start.toAbsolutePath().normalize();
        this.chooseFolder = chooseFolder;
        this.callback = callback;
    }

    @Override protected void init() {
        w = Math.min(544, width - 12);
        h = Math.min(310, height - 12);
        x = (width - w) / 2;
        y = (height - h) / 2;
        visibleRows = Math.max(0, (h - 126) / ROW_HEIGHT);
        goTo(folder);
    }

    private void goTo(Path target) {
        folder = target;
        offset = 0;
        entries = List.of();
        loading = true;
        error = null;
        int request = ++scanId;
        layout(folder.toString());
        CompletableFuture.supplyAsync(() -> {
            try (var files = Files.list(target)) {
                List<Entry> result = files.map(file -> new Entry(file, Files.isDirectory(file)))
                        .filter(entry -> entry.directory() || (!chooseFolder && isIso(entry.path())))
                        .sorted(Comparator.comparing(Entry::directory).reversed().thenComparing(entry -> entry.name().toLowerCase(Locale.ROOT)))
                        .toList();
                return new Scan(result, null);
            } catch (IOException | RuntimeException failure) {
                return new Scan(List.of(), tr("Не удалось прочитать папку."));
            }
        }).thenAccept(result -> Minecraft.getInstance().execute(() -> {
            if (request != scanId || finished) return;
            entries = result.entries();
            error = result.error();
            loading = false;
            // The user can keep typing while the listing loads.
            layout(path.getValue());
        }));
    }

    private void layout(String value) {
        boolean keepFocus = path != null && getFocused() == path;
        clearWidgets();
        setFocused(null);
        path = new EditBox(font, x + 12, y + 28, w - 80, 20, Component.literal(tr("Путь")));
        path.setMaxLength(4096);
        path.setValue(value);
        addRenderableWidget(path);
        if (keepFocus) setInitialFocus(path);
        button(x + w - 64, y + 28, 52, tr("Открыть"), false, this::openPath);
        button(x + 12, y + 52, 48, tr("Вверх"), false, () -> goTo(folder.getParent()))
                .active = folder.getParent() != null;
        button(x + 64, y + 52, 53, tr("Домой"), false, () -> goTo(home));
        button(x + 121, y + 52, 44, "/", false, () -> goTo(folder.getRoot()));
        for (int row = 0; row < visibleRows && offset + row < entries.size(); row++) {
            Entry entry = entries.get(offset + row);
            button(x + 12, y + 77 + row * ROW_HEIGHT, w - 24,
                    entry.name() + (entry.directory() ? "/" : ""), false, () -> {
                        if (entry.directory()) goTo(entry.path());
                        else select(entry.path());
                    }).help(entry.name());
        }
        int footer = y + h - 26;
        button(x + 12, footer, 28, "↑", false, () -> scroll(-visibleRows)).active = offset > 0;
        button(x + 44, footer, 28, "↓", false, () -> scroll(visibleRows)).active = offset < maxOffset();
        button(x + w - 70, footer, 58, tr("Отмена"), false, this::onClose);
        if (chooseFolder) button(x + w - 179, footer, 105, tr("Выбрать папку"), true, () -> select(folder))
                .active = !loading && Files.isDirectory(folder);
    }

    private Action button(int left, int top, int size, String label, boolean primary, Runnable click) {
        Action button = addRenderableWidget(new Action(size, 20, label, primary, click));
        button.setPosition(left, top);
        return button;
    }

    private void openPath() {
        try {
            String value = path.getValue().strip();
            Path entered = value.equals("~") ? home : value.startsWith("~/")
                    ? home.resolve(value.substring(2)) : folder.resolve(value).normalize();
            if (Files.isDirectory(entered)) goTo(entered);
            else if (!chooseFolder && isIso(entered)) select(entered);
            else error = chooseFolder ? tr("Папка не найдена.") : tr("Укажи существующую папку или ISO.");
        } catch (InvalidPathException invalid) {
            error = tr("Проверь путь.");
        }
    }

    private static boolean isIso(Path file) {
        Path name = file.getFileName();
        return name != null && name.toString().toLowerCase(Locale.ROOT).endsWith(".iso") && Files.isRegularFile(file);
    }

    private void select(Path selected) {
        if (chooseFolder ? Files.isDirectory(selected) : isIso(selected)) finish(selected);
        else error = tr("Выбранный путь недоступен.");
    }

    private void scroll(int delta) {
        int next = Math.clamp(offset + delta, 0, maxOffset());
        if (next != offset) {
            offset = next;
            layout(path.getValue());
        }
    }

    private int maxOffset() { return Math.max(0, entries.size() - visibleRows); }

    @Override public boolean mouseScrolled(double mouseX, double mouseY, double horizontal, double vertical) {
        if (vertical != 0 && mouseX >= x && mouseX < x + w && mouseY >= y + 77 && mouseY < y + h - 30) {
            scroll(vertical > 0 ? -3 : 3);
            return true;
        }
        return super.mouseScrolled(mouseX, mouseY, horizontal, vertical);
    }

    @Override public boolean keyPressed(KeyEvent event) {
        if (event.key() == KEY_RETURN && path.isFocused()) {
            openPath();
            return true;
        }
        return super.keyPressed(event);
    }

    @Override public void extractBackground(GuiGraphicsExtractor graphics, int mouseX, int mouseY, float delta) {}

    @Override public void extractRenderState(GuiGraphicsExtractor graphics, int mouseX, int mouseY, float delta) {
        graphics.fill(0, 0, width, height, 0xe1111015);
        tile(graphics, x, y, x + w, y + h, PANEL);
        graphics.text(font, getTitle(), x + 12, y + 11, TEXT);
        String status = error != null ? error : loading ? tr("Читаю папку…") : entries.isEmpty() ? tr("Нет подходящих файлов или папок.")
                : (offset + 1) + "–" + Math.min(offset + visibleRows, entries.size()) + " / " + entries.size();
        graphics.text(font, fit(font, status, w - 24), x + 12, y + h - 40, error != null ? ALERT : MUTED);
        super.extractRenderState(graphics, mouseX, mouseY, delta);
    }

    @Override public void onClose() { finish(null); }
    @Override public boolean isPauseScreen() { return false; }

    @Override public void removed() {
        if (!finished) {
            finished = true;
            Minecraft.getInstance().schedule(() -> callback.accept(new FoxBookFileDialogs.Result(null, null)));
        }
    }

    private void finish(Path selected) {
        if (finished) return;
        finished = true;
        Minecraft.getInstance().setScreenAndShow(parent);
        callback.accept(new FoxBookFileDialogs.Result(selected, null));
    }

    private record Entry(Path path, boolean directory) {
        String name() { return path.getFileName().toString(); }
    }
    private record Scan(List<Entry> entries, String error) {}
}
