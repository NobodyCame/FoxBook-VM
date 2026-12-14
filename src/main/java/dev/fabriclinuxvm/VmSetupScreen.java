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
import javax.swing.filechooser.FileNameExtensionFilter;
import javax.swing.JOptionPane;
import java.awt.EventQueue;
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
    private volatile DefaultDiskDownload defaultDiskDownload;
    private Path selectedIso;
    private String status = "Выбери ISO Arch Linux; пустой виртуальный диск создастся при запуске установщика.";
    private boolean busy;

    VmSetupScreen(VmController controller) {
        super(Component.literal("FoxBook VM — первая настройка"));
        this.controller = controller;
        this.selectedIso = controller.selectedIso();
    }

    @Override protected void init() {
        int panelWidth = Math.min(500, width - 24);
        int left = (width - panelWidth) / 2;
        int top = Math.max(8, (height - 390) / 2);
        int labelWidth = 128;
        FoxBookSettings settings = controller.settings();

        diskField = field(left + labelWidth, top + 48, 76, "Размер диска GiB", Integer.toString(settings.diskGiB()));
        ramField = field(left + labelWidth, top + 74, 76, "ОЗУ гостя MiB", Integer.toString(settings.memoryMiB()));
        cpuField = field(left + labelWidth, top + 100, 76, "Ядра CPU", Integer.toString(settings.vcpus()));
        isoField = field(left, top + 136, panelWidth - 92, "Путь к ISO", selectedIso == null ? "" : selectedIso.toString());
        isoField.setMaxLength(320);

        chooseIsoButton = addRenderableWidget(Button.builder(Component.literal("Обзор…"), b -> chooseIso())
                .bounds(left + panelWidth - 84, top + 136, 84, 20).build());
        createDiskButton = addRenderableWidget(Button.builder(Component.literal("Создать диск"), b -> createDisk())
                .bounds(left, top + 196, 142, 22).build());
        bootInstallerButton = addRenderableWidget(Button.builder(Component.literal("Запустить установщик"), b -> bootInstaller())
                .bounds(left + 150, top + 196, 166, 22).build());
        bootDiskButton = addRenderableWidget(Button.builder(Component.empty(), b -> bootInstalled())
                .bounds(left, top + 226, 176, 22).build());
        stopButton = addRenderableWidget(Button.builder(Component.literal("Выключить Linux"), b -> stopVm())
                .bounds(left + 184, top + 226, 132, 22).build());
        addRenderableWidget(Button.builder(Component.literal("Настройки"), b ->
                        Minecraft.getInstance().setScreenAndShow(new VmPreferencesScreen(controller, this)))
                .bounds(left, top + 256, 112, 22).build());
        addRenderableWidget(Button.builder(Component.literal("Закрыть"), b -> onClose())
                .bounds(left + panelWidth - 82, top + 256, 82, 22).build());
        downloadDiskButton = addRenderableWidget(Button.builder(Component.literal("Скачать готовый Linux"), b -> downloadDefaultDisk())
                .bounds(left, top + 286, 190, 22).build());
        chooseDiskDirectoryButton = addRenderableWidget(Button.builder(Component.literal("Папка дисков…"), b -> chooseDiskDirectory())
                .bounds(left + 198, top + 286, 150, 22).build());
        refreshButtons();
    }

    private EditBox field(int x, int y, int width, String hint, String initial) {
        EditBox box = addRenderableWidget(new EditBox(font, x, y, width, 20, Component.literal(hint)));
        box.setValue(initial);
        return box;
    }

    @Override public void extractRenderState(GuiGraphicsExtractor graphics, int mouseX, int mouseY, float delta) {
        int panelWidth = Math.min(500, width - 24);
        int left = (width - panelWidth) / 2;
        int top = Math.max(8, (height - 390) / 2);
        graphics.fill(left - 10, top - 8, left + panelWidth + 10, top + 382, 0xE8101420);
        graphics.outline(left - 10, top - 8, panelWidth + 20, 390, 0xFF58677F);
        super.extractRenderState(graphics, mouseX, mouseY, delta);
        graphics.centeredText(font, "FoxBook VM", width / 2, top + 3, 0xFFFFFFFF);
        graphics.text(font, "Linux внутри Minecraft · QEMU + SPICE · диск хранится в папке экземпляра", left, top + 25, 0xFFB7C7E0);
        graphics.text(font, "Размер диска", left, top + 53, 0xFFFFFFFF);
        graphics.text(font, "Память VM", left, top + 79, 0xFFFFFFFF);
        graphics.text(font, "Процессоры", left, top + 105, 0xFFFFFFFF);
        graphics.text(font, "ISO установщика", left, top + 122, 0xFFFFFFFF);

        boolean diskExists = controller.diskExists();
        String diskState = diskExists ? "qcow2-диск готов" : "диск ещё не создан";
        String vmState = controller.isVmPaused() ? "QEMU приостановлен в RAM"
                : controller.isVmRunning() ? "QEMU работает" : "QEMU выключен";
        graphics.text(font, diskState + "   ·   " + vmState, left, top + 165, 0xFF91D4A8);
        graphics.text(font, diskExists
                ? "После установки Arch выбирай «Загрузить Linux с диска»."
                : "Первый запуск: ISO → «Запустить установщик» (диск создастся сам).",
                left, top + 179, 0xFFABB6C7);
        graphics.text(font, "Диски: " + controller.diskDirectory(), left, top + 314, 0xFFABB6C7);
        graphics.text(font, "Ctrl+Alt+Q закрывает ноутбук · F10 открывает эту панель", left, top + 334, 0xFFABB6C7);
        graphics.textWithWordWrap(font, Component.literal(status), left, top + 350, panelWidth, 0xFFFFFFFF);
        DefaultDiskDownload task = defaultDiskDownload;
        if (task != null && !task.done()) {
            double fraction = task.total() > 0 ? Math.min(1.0, (double) task.completed() / task.total()) : 0;
            int barY = top + 376;
            graphics.fill(left, barY, left + panelWidth, barY + 6, 0xFF202938);
            graphics.fill(left, barY, left + (int)(panelWidth * fraction), barY + 6, 0xFF69C184);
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
        chooseIsoButton.active = false;
        status = "Открываю выбор ISO…";
        EventQueue.invokeLater(() -> {
            JFileChooser chooser = new JFileChooser();
            chooser.setDialogTitle("Выберите ISO Linux");
            chooser.setFileFilter(new FileNameExtensionFilter("Образ ISO (*.iso)", "iso"));
            int result = chooser.showOpenDialog(null);
            Path chosen = result == JFileChooser.APPROVE_OPTION ? chooser.getSelectedFile().toPath() : null;
            Minecraft.getInstance().execute(() -> {
                chooseIsoButton.active = !busy;
                if (chosen != null) {
                    selectedIso = chosen.toAbsolutePath().normalize();
                    isoField.setValue(selectedIso.toString());
                    controller.setSelectedIso(selectedIso);
                    status = "Выбран ISO: " + selectedIso.getFileName();
                } else status = "Выбор ISO отменён.";
            });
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
        if (busy || controller.diskExists()) { status = "Диск уже существует; он не будет перезаписан."; return; }
        busy = true;
        status = "Скачивание и распаковка выполняются в фоне…";
        refreshButtons();
        DefaultDiskDownload task = new DefaultDiskDownload(controller.diskDirectory());
        defaultDiskDownload = task;
        CompletableFuture.runAsync(task).whenComplete((ignored, error) -> Minecraft.getInstance().execute(() -> {
            busy = false;
            status = task.failure() == null ? task.stage() : task.stage();
            refreshButtons();
        }));
    }

    private void chooseDiskDirectory() {
        if (busy || controller.isVmRunning()) { status = "Сначала штатно выключи Linux."; return; }
        chooseDiskDirectoryButton.active = false;
        EventQueue.invokeLater(() -> {
            JFileChooser chooser = new JFileChooser(controller.diskDirectory().toFile());
            chooser.setDialogTitle("Выберите папку для виртуальных дисков");
            chooser.setFileSelectionMode(JFileChooser.DIRECTORIES_ONLY);
            int result = chooser.showOpenDialog(null);
            Path target = result == JFileChooser.APPROVE_OPTION ? chooser.getSelectedFile().toPath().toAbsolutePath().normalize() : null;
            int decision = 2;
            if (target != null) {
                Object[] choices = {"Продолжить без переноса", "Сделать бэкап и перенести", "Отмена"};
                decision = JOptionPane.showOptionDialog(null,
                        "Смена папки может сделать существующие диски недоступными. При ошибке переноса не прерывайте Minecraft. Выберите действие.",
                        "Предупреждение о виртуальных дисках", JOptionPane.DEFAULT_OPTION, JOptionPane.WARNING_MESSAGE,
                        null, choices, choices[2]);
            }
            int selected = decision;
            Minecraft.getInstance().execute(() -> {
                chooseDiskDirectoryButton.active = !busy;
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
        if (createDiskButton != null) createDiskButton.active = !busy && !controller.diskExists() && !controller.isVmRunning();
        if (chooseIsoButton != null) chooseIsoButton.active = !busy;
        if (bootInstallerButton != null) bootInstallerButton.active = !busy && !controller.isVmRunning();
        if (bootDiskButton != null) {
            boolean running = controller.isVmRunning();
            bootDiskButton.active = !busy && (running || controller.diskExists());
            bootDiskButton.setMessage(Component.literal(controller.isVmPaused() ? "Возобновить Linux"
                    : running ? "Открыть экран VM" : "Загрузить Linux с диска"));
        }
        if (stopButton != null) stopButton.active = !busy && controller.isVmRunning();
        if (downloadDiskButton != null) downloadDiskButton.active = !busy && !controller.diskExists();
        if (chooseDiskDirectoryButton != null) chooseDiskDirectoryButton.active = !busy && !controller.isVmRunning();
    }

    @Override public boolean isPauseScreen() { return false; }

    @Override public void onClose() {
        Minecraft.getInstance().setScreenAndShow(null);
    }

    @FunctionalInterface private interface CheckedAction { void run() throws Exception; }
}
