package dev.fabriclinuxvm;

import dev.fabriclinuxvm.vm.FoxBookSettings;
import dev.fabriclinuxvm.vm.DefaultDiskDownload;
import dev.fabriclinuxvm.vm.VmController;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.EditBox;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.Component;

import javax.swing.JFileChooser;
import javax.swing.JDialog;
import javax.swing.filechooser.FileNameExtensionFilter;
import javax.swing.JOptionPane;
import java.awt.EventQueue;
import java.awt.Frame;
import java.awt.event.WindowAdapter;
import java.awt.event.WindowEvent;
import java.util.concurrent.atomic.AtomicInteger;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.io.IOException;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;

/** First-run wizard and VM control panel. */
final class VmSetupScreen extends Screen {
    private final VmController controller;
    private EditBox diskField, ramField, cpuField, isoField;
    private Button createDiskButton, chooseIsoButton, bootInstallerButton, bootDiskButton, stopButton;
    private Button downloadDiskButton, chooseDiskDirectoryButton;
    // Shared across screen instances: closing/reopening this screen must not lose download state.
    private static volatile DefaultDiskDownload defaultDiskDownload;
    private Path selectedIso;
    private String status = "Выбери ISO Arch Linux; пустой виртуальный диск создастся при запуске установщика.";
    private boolean busy;

    VmSetupScreen(VmController controller) {
        super(Component.literal("FoxBook VM — первая настройка"));
        this.controller = controller;
        this.selectedIso = controller.selectedIso();
    }

    /** Scale the whole layout to the available GUI area (Minecraft GUI coordinates). */
    private double layoutScale() {
        double byWidth = Math.max(0.40, (width - 24.0) / 520.0);
        double byHeight = Math.max(0.40, (height - 16.0) / 390.0);
        return Math.min(1.0, Math.min(byWidth, byHeight));
    }

    private int u(int value) { return Math.max(1, (int) Math.round(value * layoutScale())); }
    private int buttonHeight() { return Math.max(16, u(22)); }

    @Override protected void init() {
        double scale = layoutScale();
        int panelWidth = Math.min(u(500), Math.max(1, width - 24));
        int left = (width - panelWidth) / 2;
        int panelHeight = u(390);
        int top = Math.max(4, (height - panelHeight) / 2);
        int labelWidth = u(128);
        int fieldHeight = Math.max(16, u(20));
        FoxBookSettings settings = controller.settings();

        diskField = field(left + labelWidth, top + u(48), u(76), "Размер диска GiB", Integer.toString(settings.diskGiB()));
        ramField = field(left + labelWidth, top + u(74), u(76), "ОЗУ гостя MiB", Integer.toString(settings.memoryMiB()));
        cpuField = field(left + labelWidth, top + u(100), u(76), "Ядра CPU", Integer.toString(settings.vcpus()));
        isoField = field(left, top + u(136), Math.max(70, panelWidth - u(92)), "Путь к ISO", selectedIso == null ? "" : selectedIso.toString());
        isoField.setMaxLength(320);

        chooseIsoButton = addRenderableWidget(Button.builder(Component.literal("Обзор…"), b -> chooseIso())
                .bounds(left + panelWidth - u(84), top + u(136), u(84), fieldHeight).build());
        createDiskButton = addRenderableWidget(Button.builder(Component.literal("Создать диск"), b -> createDisk())
                .bounds(left, top + u(196), u(142), buttonHeight()).build());
        bootInstallerButton = addRenderableWidget(Button.builder(Component.literal("Запустить установщик"), b -> bootInstaller())
                .bounds(left + u(150), top + u(196), u(166), buttonHeight()).build());
        bootDiskButton = addRenderableWidget(Button.builder(Component.empty(), b -> bootInstalled())
                .bounds(left, top + u(226), u(176), buttonHeight()).build());
        stopButton = addRenderableWidget(Button.builder(Component.literal("Выключить Linux"), b -> stopVm())
                .bounds(left + u(184), top + u(226), u(132), buttonHeight()).build());
        addRenderableWidget(Button.builder(Component.literal("Настройки"), b ->
                        Minecraft.getInstance().setScreenAndShow(new VmPreferencesScreen(controller, this)))
                .bounds(left, top + u(256), u(112), buttonHeight()).build());
        addRenderableWidget(Button.builder(Component.literal("Закрыть"), b -> onClose())
                .bounds(left + panelWidth - u(82), top + u(256), u(82), buttonHeight()).build());
        downloadDiskButton = addRenderableWidget(Button.builder(Component.literal("Скачать готовый Linux"), b -> downloadDefaultDisk())
                .bounds(left, top + u(286), u(190), buttonHeight()).build());
        chooseDiskDirectoryButton = addRenderableWidget(Button.builder(Component.literal("Папка дисков…"), b -> chooseDiskDirectory())
                .bounds(left + u(198), top + u(286), u(150), buttonHeight()).build());
        refreshButtons();
    }

    private EditBox field(int x, int y, int width, String hint, String initial) {
        EditBox box = addRenderableWidget(new EditBox(font, x, y, width, Math.max(16, u(20)), Component.literal(hint)));
        box.setValue(initial);
        return box;
    }

    @Override public void extractRenderState(GuiGraphicsExtractor graphics, int mouseX, int mouseY, float delta) {
        int panelWidth = Math.min(u(500), Math.max(1, width - 24));
        int left = (width - panelWidth) / 2;
        int panelHeight = u(390);
        int top = Math.max(4, (height - panelHeight) / 2);
        graphics.fill(left - u(10), top - u(8), left + panelWidth + u(10), top + u(382), 0xE8101420);
        graphics.outline(left - u(10), top - u(8), panelWidth + u(20), panelHeight, 0xFF58677F);
        super.extractRenderState(graphics, mouseX, mouseY, delta);
        graphics.centeredText(font, "FoxBook VM", width / 2, top + u(3), 0xFFFFFFFF);
        graphics.text(font, "Linux внутри Minecraft · QEMU + SPICE", left, top + u(25), 0xFFB7C7E0);
        graphics.text(font, "Размер диска", left, top + u(53), 0xFFFFFFFF);
        graphics.text(font, "Память VM", left, top + u(79), 0xFFFFFFFF);
        graphics.text(font, "Процессоры", left, top + u(105), 0xFFFFFFFF);
        graphics.text(font, "ISO установщика", left, top + u(122), 0xFFFFFFFF);

        boolean diskExists = controller.diskExists();
        String diskState = diskExists ? "qcow2-диск готов" : "диск ещё не создан";
        String vmState = controller.isVmPaused() ? "QEMU приостановлен в RAM"
                : controller.isVmRunning() ? "QEMU работает" : "QEMU выключен";
        graphics.text(font, diskState + "   ·   " + vmState, left, top + u(165), 0xFF91D4A8);
        graphics.text(font, diskExists
                ? "После установки Arch выбирай «Загрузить Linux с диска»."
                : "Первый запуск: ISO → установщик (диск создастся сам).",
                left, top + u(179), 0xFFABB6C7);
        graphics.textWithWordWrap(font, Component.literal("Диски: " + controller.diskDirectory()), left, top + u(314), panelWidth, 0xFFABB6C7);
        graphics.text(font, "Ctrl+Alt+Q — закрыть · F10 — панель", left, top + u(334), 0xFFABB6C7);
        graphics.textWithWordWrap(font, Component.literal(status), left, top + u(350), panelWidth, 0xFFFFFFFF);
        DefaultDiskDownload task = defaultDiskDownload;
        if (task != null) {
            boolean successful = task.done() && task.failure() == null;
            double fraction = successful ? 1.0
                    : task.total() > 0
                    ? Math.max(0.0, Math.min(1.0, (double) task.completed() / task.total()))
                    : 0.0;
            String progressText = task.stage() + (task.total() > 0
                    ? String.format(java.util.Locale.ROOT, "  %.1f%%", fraction * 100.0)
                    : "");
            graphics.textWithWordWrap(font, Component.literal(progressText), left, top + u(366), panelWidth, 0xFFFFFFFF);
            int barY = top + u(376);
            graphics.fill(left, barY, left + panelWidth, barY + Math.max(3, u(6)), 0xFF202938);
            int fillColor = task.failure() != null ? 0xFFE06C75
                    : task.isCancelled() ? 0xFF8A96A8 : 0xFF69C184;
            graphics.fill(left, barY, left + (int) (panelWidth * fraction), barY + Math.max(3, u(6)), fillColor);
        }
    }

    @Override public void onFilesDrop(List<Path> paths) {
        paths.stream().filter(p -> p.toString().toLowerCase().endsWith(".iso")).findFirst().ifPresent(path -> {
            selectedIso = path.toAbsolutePath().normalize();
            isoField.setValue(selectedIso.toString());
            status = "Выбран ISO: " + selectedIso.getFileName();
            controller.setSelectedIso(selectedIso);
        });
    }

    private void chooseIso() {
        if (busy || downloadInProgress()) return;
        chooseIsoButton.active = false;
        status = "Открываю выбор ISO…";
        EventQueue.invokeLater(() -> {
            try {
                JFileChooser chooser = new JFileChooser();
                chooser.setDialogTitle("Выберите ISO Linux");
                chooser.setFileSelectionMode(JFileChooser.FILES_ONLY);
                chooser.setFileFilter(new FileNameExtensionFilter("Образ ISO (*.iso)", "iso"));
                int result = showChooserOnTop(chooser);
                Path chosen = result == JFileChooser.APPROVE_OPTION && chooser.getSelectedFile() != null
                        ? chooser.getSelectedFile().toPath() : null;
                Minecraft.getInstance().execute(() -> {
                    chooseIsoButton.active = !busy && !downloadInProgress();
                    if (chosen != null) {
                        selectedIso = chosen.toAbsolutePath().normalize();
                        isoField.setValue(selectedIso.toString());
                        controller.setSelectedIso(selectedIso);
                        status = "Выбран ISO: " + selectedIso.getFileName();
                    } else status = "Выбор ISO отменён.";
                });
            } catch (Throwable error) {
                Minecraft.getInstance().execute(() -> {
                    chooseIsoButton.active = !busy && !downloadInProgress();
                    status = "Не удалось открыть обзор ISO: " + error.getClass().getSimpleName()
                            + (error.getMessage() == null ? "" : " — " + error.getMessage());
                });
            }
        });
    }

    private void createDisk() {
        int size;
        try { size = Integer.parseInt(diskField.getValue().trim()); }
        catch (NumberFormatException e) { status = "Размер диска должен быть числом от 8 до 256 GiB."; return; }
        run("Создаю виртуальный диск…", () -> controller.createDisk(size), "Виртуальный диск создан.");
    }

    private void bootInstaller() {
        Path iso = currentIso();
        if (iso == null) { status = "Выбери ISO, перетащи его на окно или вставь полный путь."; return; }
        int size, ram, cpus;
        try {
            size = Integer.parseInt(diskField.getValue().trim());
            ram = Integer.parseInt(ramField.getValue().trim());
            cpus = Integer.parseInt(cpuField.getValue().trim());
        } catch (NumberFormatException e) { status = "Размер диска, память и CPU должны быть целыми числами."; return; }
        selectedIso = iso;
        controller.setSelectedIso(iso);
        run("Запускаю установщик Arch Linux…", () -> controller.startInstall(iso, size, ram, cpus),
                "Установщик запущен. Установи Linux на виртуальный диск.");
    }

    private void bootInstalled() {
        int ram, cpus;
        try { ram = Integer.parseInt(ramField.getValue().trim()); cpus = Integer.parseInt(cpuField.getValue().trim()); }
        catch (NumberFormatException e) { status = "Память и число CPU должны быть целыми числами."; return; }
        controller.settings().setMemoryMiB(ram);
        controller.settings().setVcpus(cpus);
        try { controller.saveSettings(); }
        catch (java.io.IOException e) { status = "Не удалось сохранить параметры VM: " + e.getMessage(); return; }
        run("Запускаю или возобновляю Linux…", () -> controller.startOrResumeFromNotebook(),
                "Linux запущен с постоянного диска.");
    }

    private Path currentIso() {
        String value = isoField.getValue().trim();
        if (value.isEmpty()) return selectedIso;
        try {
            Path path = Path.of(value).toAbsolutePath().normalize();
            if (!Files.isRegularFile(path) || !path.toString().toLowerCase().endsWith(".iso")) {
                status = "Путь ISO неверный или файл не найден.";
                return null;
            }
            return path;
        } catch (RuntimeException e) { status = "Путь ISO неверный."; return null; }
    }

    private void stopVm() {
        run("Отправляю Linux запрос штатного выключения…", controller::stopVm,
                "Linux выключен штатно.");
    }

    private void downloadDefaultDisk() {
        DefaultDiskDownload existing = defaultDiskDownload;
        if (existing != null && !existing.done()) {
            if (existing.isCancelRequested()) {
                status = "Отмена загрузки уже выполняется…";
            } else {
                existing.cancel();
                status = "Отменяю загрузку…";
            }
            refreshButtons();
            return;
        }

        if (busy) {
            status = "Сейчас выполняется другая операция.";
            return;
        }
        if (controller.diskExists()) {
            status = "Диск уже существует; он не будет перезаписан.";
            return;
        }

        status = "Скачивание и распаковка выполняются в фоне…";
        DefaultDiskDownload task = new DefaultDiskDownload(controller.diskDirectory());
        defaultDiskDownload = task;
        refreshButtons();

        Thread worker = new Thread(() -> {
            task.run();
            Minecraft.getInstance().execute(() -> {
                status = task.stage();
                refreshButtons();
            });
        }, "FoxBook-Default-Disk-Download");
        worker.setDaemon(true);
        worker.start();
        refreshButtons();
    }

    private static boolean downloadInProgress() {
        DefaultDiskDownload task = defaultDiskDownload;
        return task != null && !task.done();
    }

    /** Opens JFileChooser in a real modal AWT dialog, explicitly owned and kept above Minecraft. */
    private static int showChooserOnTop(JFileChooser chooser) {
        if (java.awt.GraphicsEnvironment.isHeadless()) {
            throw new IllegalStateException("Java запущена в headless-режиме; системный обзор недоступен.");
        }

        Frame owner = new Frame();
        owner.setUndecorated(true);
        owner.setSize(1, 1);
        owner.setLocationRelativeTo(null);
        owner.setAlwaysOnTop(true);
        owner.setVisible(true);

        AtomicInteger result = new AtomicInteger(JFileChooser.CANCEL_OPTION);
        // JFileChooser.createDialog(...) is protected, so build the dialog ourselves.
        JDialog dialog = new JDialog(owner, chooser.getDialogTitle(), true);
        dialog.setDefaultCloseOperation(JDialog.DISPOSE_ON_CLOSE);
        dialog.setContentPane(chooser);
        dialog.setAlwaysOnTop(true);
        dialog.setResizable(true);
        dialog.pack();
        dialog.setLocationRelativeTo(null);

        chooser.addActionListener(event -> {
            String command = event.getActionCommand();
            if (JFileChooser.APPROVE_SELECTION.equals(command)) {
                result.set(JFileChooser.APPROVE_OPTION);
                dialog.setVisible(false);
            } else if (JFileChooser.CANCEL_SELECTION.equals(command)) {
                result.set(JFileChooser.CANCEL_OPTION);
                dialog.setVisible(false);
            }
        });
        dialog.addWindowListener(new WindowAdapter() {
            @Override public void windowClosing(WindowEvent event) {
                result.set(JFileChooser.CANCEL_OPTION);
            }
        });

        try {
            dialog.setVisible(true);
            return result.get();
        } finally {
            dialog.dispose();
            owner.dispose();
        }
    }

    private static int showWarningOptionsOnTop(
            String message, String title, Object[] choices, Object initialChoice) {
        Frame owner = new Frame();
        owner.setUndecorated(true);
        owner.setSize(1, 1);
        owner.setLocationRelativeTo(null);
        owner.setAlwaysOnTop(true);
        owner.setVisible(true);
        try {
            JOptionPane pane = new JOptionPane(
                    message, JOptionPane.WARNING_MESSAGE, JOptionPane.DEFAULT_OPTION,
                    null, choices, initialChoice);
            JDialog dialog = pane.createDialog(owner, title);
            dialog.setAlwaysOnTop(true);
            dialog.setModal(true);
            dialog.setLocationRelativeTo(null);
            dialog.setVisible(true);
            Object selected = pane.getValue();
            dialog.dispose();
            if (selected == null) return -1;
            for (int i = 0; i < choices.length; i++) {
                if (java.util.Objects.equals(choices[i], selected)) return i;
            }
            return -1;
        } finally {
            owner.dispose();
        }
    }

    private void chooseDiskDirectory() {
        if (busy || downloadInProgress() || controller.isVmRunning()) {
            status = "Сначала дождись завершения загрузки и штатно выключи Linux.";
            return;
        }
        chooseDiskDirectoryButton.active = false;
        EventQueue.invokeLater(() -> {
            try {
                JFileChooser chooser = new JFileChooser();
                Path current = controller.diskDirectory();
                if (current != null && Files.isDirectory(current)) chooser.setCurrentDirectory(current.toFile());
                chooser.setDialogTitle("Выберите папку для виртуальных дисков");
                chooser.setFileSelectionMode(JFileChooser.DIRECTORIES_ONLY);
                chooser.setAcceptAllFileFilterUsed(false);
                int result = showChooserOnTop(chooser);
                Path target = result == JFileChooser.APPROVE_OPTION && chooser.getSelectedFile() != null
                        ? chooser.getSelectedFile().toPath().toAbsolutePath().normalize() : null;
                int decision = 2;
                if (target != null) {
                    Object[] choices = {"Продолжить без переноса", "Сделать бэкап и перенести", "Отмена"};
                    decision = showWarningOptionsOnTop(
                            "Смена папки может сделать существующие диски недоступными. При ошибке переноса не прерывайте Minecraft. Выберите действие.",
                            "Предупреждение о виртуальных дисках", choices, choices[2]);
                }
                int selected = decision;
                Minecraft.getInstance().execute(() -> {
                    chooseDiskDirectoryButton.active = !busy && !downloadInProgress();
                    if (target == null || selected == 2 || selected < 0) { status = "Смена папки отменена."; return; }
                    boolean backup = selected == 1;
                    run(backup ? "Создаю резервную копию дисков…" : "Меняю папку дисков…", () -> {
                        Path previous = controller.diskDirectory();
                        if (backup && Files.isDirectory(previous)) {
                            Files.createDirectories(target);
                            try (var files = Files.list(previous)) {
                                for (Path source : files.filter(p -> p.getFileName().toString().toLowerCase().endsWith(".qcow2")).toList()) {
                                    Path copy = target.resolve(source.getFileName());
                                    if (Files.exists(copy)) throw new IOException("В выбранной папке уже есть " + copy.getFileName());
                                    Path temp = copy.resolveSibling(copy.getFileName() + ".backup.tmp");
                                    Files.copy(source, temp);
                                    if (Files.size(source) != Files.size(temp)) { Files.deleteIfExists(temp); throw new IOException("Размер резервной копии не совпал."); }
                                    moveAtomically(temp, copy);
                                }
                            }
                        }
                        controller.setDiskDirectory(target);
                    }, backup ? "Копия дисков создана; оригиналы сохранены в прежней папке." : "Папка изменена; старые файлы остались на прежнем месте.");
                });
            } catch (Throwable error) {
                Minecraft.getInstance().execute(() -> {
                    chooseDiskDirectoryButton.active = !busy && !downloadInProgress();
                    status = "Не удалось открыть обзор папки: " + error.getClass().getSimpleName()
                            + (error.getMessage() == null ? "" : " — " + error.getMessage());
                });
            }
        });
    }

    private static void moveAtomically(Path source, Path target) throws IOException {
        try { Files.move(source, target, StandardCopyOption.ATOMIC_MOVE); }
        catch (java.nio.file.AtomicMoveNotSupportedException ignored) { Files.move(source, target); }
    }

    private void run(String progress, CheckedAction action, String success) {
        if (busy) return;
        busy = true;
        status = progress;
        refreshButtons();
        boolean openViewer = progress.startsWith("Запускаю");
        CompletableFuture.runAsync(() -> {
            try { action.run(); }
            catch (Exception e) { throw new CompletionException(e); }
        }).whenComplete((ignored, error) -> Minecraft.getInstance().execute(() -> {
            busy = false;
            if (error == null) {
                status = success;
                if (openViewer && controller.isVmRunning()) {
                    Minecraft.getInstance().setScreenAndShow(new VmViewerScreen(controller));
                    return;
                }
            } else {
                Throwable cause = error.getCause() == null ? error : error.getCause();
                status = "Ошибка: " + cause.getMessage();
            }
            refreshButtons();
        }));
    }

    private void refreshButtons() {
        boolean locked = busy || downloadInProgress();
        if (createDiskButton != null) createDiskButton.active = !locked && !controller.diskExists() && !controller.isVmRunning();
        if (chooseIsoButton != null) chooseIsoButton.active = !locked;
        if (bootInstallerButton != null) bootInstallerButton.active = !locked && !controller.isVmRunning();
        if (bootDiskButton != null) {
            boolean running = controller.isVmRunning();
            bootDiskButton.active = !locked && (running || controller.diskExists());
            bootDiskButton.setMessage(Component.literal(controller.isVmPaused() ? "Возобновить Linux"
                    : running ? "Открыть экран VM" : "Загрузить Linux с диска"));
        }
        if (stopButton != null) stopButton.active = !locked && controller.isVmRunning();
        DefaultDiskDownload task = defaultDiskDownload;
        boolean downloading = task != null && !task.done();
        if (downloadDiskButton != null) {
            downloadDiskButton.setMessage(Component.literal(
                    downloading ? (task.isCancelRequested() ? "Отмена…" : "Отменить загрузку")
                            : "Скачать готовый Linux"));
            downloadDiskButton.active = downloading ? !task.isCancelRequested()
                    : !busy && !controller.diskExists();
        }
        if (chooseDiskDirectoryButton != null) chooseDiskDirectoryButton.active = !locked && !controller.isVmRunning();
    }

    @Override public boolean isPauseScreen() { return false; }

    @Override public void onClose() {
        Minecraft.getInstance().setScreenAndShow(null);
    }

    @FunctionalInterface private interface CheckedAction { void run() throws Exception; }
}
