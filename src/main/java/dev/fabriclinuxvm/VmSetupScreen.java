package dev.fabriclinuxvm;

import dev.fabriclinuxvm.vm.FoxBookSettings;
import dev.fabriclinuxvm.vm.VmController;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.EditBox;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.Component;

import javax.swing.JFileChooser;
import javax.swing.filechooser.FileNameExtensionFilter;
import java.awt.EventQueue;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;

/** First-run wizard and VM control panel. */
final class VmSetupScreen extends Screen {
    private final VmController controller;
    private EditBox diskField, ramField, cpuField, isoField;
    private Button createDiskButton, chooseIsoButton, bootInstallerButton, bootDiskButton, stopButton;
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
        int top = Math.max(12, (height - 344) / 2);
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
        int top = Math.max(12, (height - 344) / 2);
        graphics.fill(left - 10, top - 8, left + panelWidth + 10, top + 336, 0xE8101420);
        graphics.outline(left - 10, top - 8, panelWidth + 20, 344, 0xFF58677F);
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
        graphics.text(font, "Ctrl+Alt+Q закрывает ноутбук · F10 открывает эту панель", left, top + 286, 0xFFABB6C7);
        graphics.textWithWordWrap(font, Component.literal(status), left, top + 306, panelWidth, 0xFFFFFFFF);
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
    }

    @Override public boolean isPauseScreen() { return false; }

    @Override public void onClose() {
        Minecraft.getInstance().setScreenAndShow(null);
    }

    @FunctionalInterface private interface CheckedAction { void run() throws Exception; }
}
