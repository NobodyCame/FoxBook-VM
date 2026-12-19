package dev.fabriclinuxvm;

import dev.fabriclinuxvm.platform.HostPlatform;
import dev.fabriclinuxvm.vm.DefaultDiskDownload;
import dev.fabriclinuxvm.vm.FoxBookSettings;
import dev.fabriclinuxvm.vm.VmController;
import dev.fabriclinuxvm.vm.VmDisks;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.components.AbstractWidget;
import net.minecraft.client.gui.components.EditBox;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.input.KeyEvent;
import net.minecraft.network.chat.Component;

import java.awt.Desktop;
import java.awt.EventQueue;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.function.BooleanSupplier;
import java.util.function.IntConsumer;
import java.util.function.IntSupplier;
import java.util.function.Supplier;
import java.util.Arrays;

import static com.mojang.blaze3d.platform.InputConstants.KEY_PAGEDOWN;
import static com.mojang.blaze3d.platform.InputConstants.KEY_PAGEUP;
import static dev.fabriclinuxvm.FoxBookTheme.*;

/** FoxBook's dashboard. File transfers, scans and QEMU operations run off the game thread. */
final class VmSetupScreen extends Screen {
    private enum Page {
        HOME("Главная"), DISKS("Диски"), SYSTEM("Система"), LAPTOP("Ноутбук"), HELP("Помощь");
        final String label;
        Page(String label) { this.label = label; }
    }

    private static final int GAP = 5, BUTTON = 20;
    private static final DateTimeFormatter BACKUP_TIME = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss-SSS");
    private static final Map<String, String> COMMANDS = Map.ofEntries(
            Map.entry("help", "help [команда] — справка."),
            Map.entry("fastfetch", "fastfetch — сводка FoxBook и ASCII-лиса."),
            Map.entry("clear", "clear — очистить вывод; Ctrl+L делает то же."),
            Map.entry("status", "status — состояние гостя и загрузочный диск."),
            Map.entry("ls", "ls [disks|logs] — образы или файлы журналов."),
            Map.entry("rescan", "rescan — обновить список образов."),
            Map.entry("mount", "mount <имя|номер|auto> — выбрать диск для следующей загрузки."),
            Map.entry("umount", "umount — отключить загрузочный диск. Работающая ВМ сохранит свой диск."),
            Map.entry("boot", "boot [iso] — открыть или запустить Linux; boot iso загружает выбранный ISO."),
            Map.entry("resume", "resume — продолжить работу гостя и открыть экран."),
            Map.entry("pause", "pause — приостановить работающую ВМ в RAM."),
            Map.entry("shutdown", "shutdown — штатно выключить Linux после подтверждения."),
            Map.entry("iso", "iso [browse|clear|путь] — ISO для установщика."),
            Map.entry("folder", "folder [open|browse|путь] — папка дисков."),
            Map.entry("mkdisk", "mkdisk [ГиБ] — создать и выбрать новый QCOW2, от 8 до 256 ГиБ."),
            Map.entry("download", "download — скачать готовый Linux в фоне."),
            Map.entry("cancel", "cancel — отменить загрузку готового Linux."),
            Map.entry("backup", "backup — скопировать выбранный диск в папку резервных копий."),
            Map.entry("settings", "settings — значения настроек."),
            Map.entry("set", "set <ram|cpu|accel|fps|disk-size|frame|scaling|autostart|close|timeout> <значение>"),
            Map.entry("profile", "profile <light|balanced|browser> — применить профиль."),
            Map.entry("deps", "deps — команды установки пакетов для Linux."),
            Map.entry("logs", "logs <qemu|spice|backups|open> — открыть журнал или папку."),
            Map.entry("gui", "gui — сохранить и открыть обычную панель."),
            Map.entry("exit", "exit — вернуться в Minecraft.")
    );
    private static final List<String> SETTING_NAMES =
            List.of("ram", "cpu", "accel", "fps", "disk-size", "frame", "scaling", "autostart", "close", "timeout");
    private static final List<LinuxPackages> LINUX_PACKAGES = List.of(
            new LinuxPackages("Debian 13 / Ubuntu 24.04+", "sudo apt update\nsudo apt install qemu-system-x86 qemu-utils "
                    + "qemu-system-modules-spice qemu-system-gui libspice-client-glib-2.0-8"),
            new LinuxPackages("Arch Linux", "sudo pacman -S --needed qemu-system-x86 qemu-img qemu-hw-display-qxl "
                    + "qemu-ui-spice-core qemu-audio-pa spice-gtk"),
            new LinuxPackages("Fedora", "sudo dnf install qemu-system-x86 qemu-img qemu-device-display-qxl "
                    + "qemu-ui-spice-core qemu-audio-pa spice-glib"));
    // A client has one FoxBook controller. Jobs outlive the particular screen used to start them.
    private static DefaultDiskDownload download;
    private static String operation;
    private static boolean pickerOpen;
    private final VmController controller;
    private final FoxBookSettings settings;
    private final List<Row> rows = new ArrayList<>();
    private final List<Placed> controls = new ArrayList<>();
    private final List<Runnable> refreshers = new ArrayList<>();
    private final EnumMap<Page, Integer> offsets = new EnumMap<>(Page.class);
    private Page page = Page.HOME;
    private List<Path> disks = List.of();
    private String isoText;
    private String folderText = "";
    private String status = "";
    private String scanError = "";
    private boolean error, scanning;
    private int ticks, left, top, panelWidth, panelHeight, contentTop, contentBottom, innerLeft, innerWidth;
    private int cursor, scroll;
    private boolean running, paused, software;
    private Path selected, runningDisk, folder;
    private FoxBookTerminal terminal;
    private boolean welcomeVisible;

    static Screen entry(VmController controller) {
        return controller.settings().uiMode() == null ? new FoxBookModeScreen(controller) : new VmSetupScreen(controller);
    }

    VmSetupScreen(VmController controller) {
        super(Component.literal("FoxBook VM"));
        this.controller = controller;
        settings = controller.settings();
        isoText = settings.selectedIso();
        folder = controller.diskDirectory();
        selected = controller.resolveDisk(disks);
    }

    @Override protected void init() {
        panelWidth = Math.min(622, width - 18);
        panelHeight = Math.min(390, height - 14);
        left = (width - panelWidth) / 2;
        top = (height - panelHeight) / 2;
        innerLeft = left + 10;
        innerWidth = panelWidth - 23;
        updateVm();
        rebuild();
        scanDisks();
    }

    private void rebuild() {
        contentTop = top + (terminalMode() ? 64 : 67);
        contentBottom = top + panelHeight - (terminalMode() ? 24 : 33);
        clearWidgets();
        setFocused(null);
        rows.clear();
        controls.clear();
        refreshers.clear();
        cursor = 0;
        Action exit = addRenderableWidget(new Action(20, 20, "×", false, this::onClose));
        exit.setPosition(left + panelWidth - 28, top + 9);
        exit.help("Вернуться в Minecraft");
        if (settings.uiMode() == FoxBookSettings.UiMode.TERMINAL) {
            buildTerminal();
            return;
        }
        int tabWidth = (panelWidth - 20 - GAP * 4) / Page.values().length;
        for (Page tab : Page.values()) {
            Action button = addRenderableWidget(new Action(tabWidth, 20, tab.label, false, () -> open(tab)));
            button.setPosition(left + 10 + tab.ordinal() * (tabWidth + GAP), top + 40);
            button.select(tab == page);
        }
        switch (page) {
            case HOME -> home();
            case DISKS -> disks();
            case SYSTEM -> system();
            case LAPTOP -> laptop();
            case HELP -> help();
        }
        positionControls();
        refreshers.forEach(Runnable::run);
    }

    private void buildTerminal() {
        boolean first = terminal == null;
        if (first) terminal = new FoxBookTerminal(this::runCommand, this::completeCommand);
        int tabWidth = (panelWidth - 20 - 3 * GAP) / 4;
        terminalButton(0, tabWidth, "Обычная панель", () -> changeMode(FoxBookSettings.UiMode.GUI));
        terminalButton(1, tabWidth, "help", () -> runCommand("help"));
        terminalButton(2, tabWidth, "fastfetch", this::fastfetch);
        terminalButton(3, tabWidth, "clear", terminal::clear);
        EditBox input = addRenderableWidget(terminal.init(font, innerLeft, contentTop, innerWidth, contentBottom));
        setInitialFocus(input);
        if (first) {
            welcomeVisible = true;
            fastfetch();
        }
    }

    private void terminalButton(int index, int w, String label, Runnable task) {
        Action button = addRenderableWidget(new Action(w, 20, label, index == 0, task));
        button.setPosition(innerLeft + index * (w + GAP), top + 40);
    }

    private void changeMode(FoxBookSettings.UiMode mode) {
        FoxBookSettings.UiMode previous = settings.uiMode();
        settings.setUiMode(mode);
        try {
            settings.save();
            rebuild();
        } catch (IOException failure) {
            settings.setUiMode(previous);
            notice("Не удалось сохранить интерфейс: " + message(failure), true);
        }
    }

    private boolean terminalMode() { return settings.uiMode() == FoxBookSettings.UiMode.TERMINAL; }

    private void open(Page tab) {
        if (page == tab) return;
        offsets.put(page, scroll);
        page = tab;
        scroll = offsets.getOrDefault(page, 0);
        rebuild();
        if (page == Page.DISKS) scanDisks();
    }

    private void home() {
        int y = row(46, () -> running ? (paused ? "Linux на паузе" : "Linux работает")
                : disks.isEmpty() ? "Подготовь свой ноутбук" : "Диски Linux доступны",
                () -> running ? name(runningDisk) + "  ·  " + controller.acceleratorLabel()
                        : disks.isEmpty() ? "Скачай готовый образ или установи Linux из ISO."
                        : selectedAvailable() ? "Загрузка с " + name(selected) : "Выбери доступный диск во вкладке «Диски».");
        int x = innerLeft + 7, w = (innerWidth - 14 - GAP) / 2;
        Action start = action(x, y + 50, w, "Запустить Linux", true,
                () -> {
                    if (running || selectedAvailable()) boot(false);
                    else if ((disks.isEmpty() && canDownload()) || downloading()) downloadOrCancel();
                    else open(Page.DISKS);
                }, () -> running || selectedAvailable() ? !locked() : operation == null && !pickerOpen);
        Action second = action(x + w + GAP, y + 50, innerWidth - 14 - w - GAP, "Диски и ISO", false,
                () -> { if (running) askToStop(); else open(Page.DISKS); }, () -> !running || !locked());
        refreshers.add(() -> {
            start.label(paused ? "Возобновить Linux" : running ? "Открыть экран" : selectedAvailable() ? "Запустить Linux"
                    : downloading() ? "Отменить загрузку"
                    : disks.isEmpty() && canDownload() ? "Скачать готовый Linux" : "Выбрать диск");
            second.label(running ? "Выключить Linux" : "Диски и ISO");
        });
        cursor = y + 75;
        Action pause = action(x, cursor, w, "Пауза в RAM", false,
                () -> {
                    if (running) run("Ставлю Linux на паузу…", controller::pauseVm, "Linux на паузе.", false);
                    else openPath(folder, true);
                }, () -> !running || !locked() && !paused);
        refreshers.add(() -> pause.label(running ? "Пауза в RAM" : "Открыть папку дисков"));
        action(x + w + GAP, cursor, innerWidth - 14 - w - GAP, "Параметры ВМ", false,
                () -> open(Page.SYSTEM), () -> true);
        cursor += 26;
        downloadRow();
        row(38, () -> "Ресурсы ноутбука", () -> settings.memoryMiB() + " МиБ ОЗУ  ·  " + settings.vcpus()
                + " vCPU  ·  " + settings.displayFps() + " FPS экрана");
    }

    private void disks() {
        int y = row(40, () -> "Папка дисков", () -> folder.toString(), 115);
        action(innerLeft + innerWidth - 110, y + 10, 52, "Открыть", false,
                () -> openPath(folder, true), () -> true);
        action(innerLeft + innerWidth - 55, y + 10, 48, "Обзор…", false,
                () -> choose(true), this::canChangeStorage);
        if (disks.isEmpty()) row(35, () -> "Диски Linux", () -> scanError.isEmpty()
                ? "Добавь файл .qcow2 или создай новый диск." : scanError);
        for (Path disk : disks) {
            int diskY = row(35, () -> name(disk), () -> disk.equals(runningDisk) ? "Подключён к работающей ВМ"
                    : disk.equals(selected) ? "Загрузка по умолчанию" : "QCOW2", 80);
            Action button = action(innerLeft + innerWidth - 77, diskY + 7, 70, "Выбрать", false,
                    () -> chooseDefault(disk), () -> !locked());
            button.help(disk.toString());
            refreshers.add(() -> {
                boolean chosen = disk.equals(selected);
                button.select(chosen);
                button.label(chosen ? "Выбран" : "Выбрать");
                if (chosen) button.active = false;
            });
        }
        pairRow("Найдено дисков: " + disks.size(),
                "Обновить", this::scanDisks, () -> !scanning && operation == null,
                "Бэкап диска", this::backUpSelected, () -> canChangeStorage() && selectedAvailable());
        if (!settings.defaultDisk().isBlank() || settings.diskUnmounted()) {
            single("Выбирать диск автоматически", false, () -> chooseDefault(null), () -> !locked());
        }
        stepRow("Новый диск", "Ёмкость пустого диска",
                () -> settings.diskGiB() + " ГиБ", settings::diskGiB, settings::setDiskGiB, 8, 8, 256);
        single("Создать пустой диск", false, () -> {
            int capacity = settings.diskGiB();
            run("Создаю диск…", () -> controller.createDisk(capacity), "Новый диск создан и выбран.", false);
        }, this::canChangeStorage);
        downloadRow();
        int isoY = row(62, () -> "Установочный ISO", () -> "Вставь путь или перетащи .iso на этот экран.");
        int browseWidth = 58;
        EditBox iso = new EditBox(font, innerLeft + 7, 0, innerWidth - browseWidth - 21, BUTTON, text("Путь к ISO"));
        iso.setMaxLength(1024);
        iso.setValue(isoText);
        iso.setResponder(value -> isoText = value);
        iso.setHint(text("Путь к файлу .iso"));
        place(iso, isoY + 34);
        refreshers.add(() -> iso.setEditable(canChangeStorage()));
        action(innerLeft + innerWidth - browseWidth - 7, isoY + 34, browseWidth, "Обзор…", false,
                () -> choose(false), this::canChangeStorage);
        split(cursor, "Загрузить ISO", () -> boot(true), this::canChangeStorage, "Сбросить ISO",
                () -> updateIso(null), () -> canChangeStorage() && !isoText.isBlank());
        cursor += 26;
        int folderY = row(46, () -> "Указать папку вручную", () -> "");
        EditBox folderField = new EditBox(font, innerLeft + 7, 0, innerWidth - 79, BUTTON, text("Путь к папке"));
        folderField.setMaxLength(1024);
        folderField.setValue(folderText);
        folderField.setResponder(value -> folderText = value);
        folderField.setHint(text("Вставь путь к папке"));
        place(folderField, folderY + 20);
        refreshers.add(() -> folderField.setEditable(canChangeStorage()));
        action(innerLeft + innerWidth - 65, folderY + 20, 58, "Выбрать", false, this::folderFromField,
                () -> canChangeStorage() && !folderText.isBlank());
    }

    private void system() {
        int y = row(70, () -> "Профили производительности",
                () -> "ОЗУ и vCPU применятся при следующем запуске Linux.");
        int w = (innerWidth - 14 - 2 * GAP) / 3;
        for (var profile : FoxBookSettings.PerformanceProfile.values()) {
            Action button = action(innerLeft + 7 + profile.ordinal() * (w + GAP), y + 40, w, profile.label(), false, () -> {
                profile.applyTo(settings);
                save("Профиль сохранён");
            }, () -> operation == null);
            button.help(profile.description());
            refreshers.add(() -> button.select(profile.matches(settings)));
        }
        stepRow("Память Linux", "Оставь часть ОЗУ хосту и Minecraft.",
                () -> settings.memoryMiB() + " МиБ", settings::memoryMiB, settings::setMemoryMiB, 512, 1024, 8192);
        stepRow("Виртуальные ядра", "Больше ядер полезно для браузера и установки пакетов.",
                () -> Integer.toString(settings.vcpus()), settings::vcpus, settings::setVcpus, 1, 1, 6);
        toggleRow("Ускорение", "Применится при следующем запуске. При проблемах с виртуализацией выбери TCG.",
                () -> settings.forceSoftwareEmulation() ? "TCG" : "Авто",
                () -> settings.setForceSoftwareEmulation(!settings.forceSoftwareEmulation()));
        stepRow("Частота экрана", "Применится при следующем открытии ноутбука.",
                () -> settings.displayFps() + " FPS", settings::displayFps, settings::setDisplayFps, 5, 15, 60);
        toggleRow("Масштабирование", "Чёткий режим сохраняет резкие границы пикселей.",
                () -> settings.smoothDisplay() ? "Плавное" : "Чёткое",
                () -> settings.setSmoothDisplay(!settings.smoothDisplay()));
    }

    private void laptop() {
        toggleRow("Запуск по предмету", "Правый клик с предметом «Ноутбук» или Laptop.",
                () -> settings.autoStartFromNotebook() ? "Автозапуск" : "Открыть F10",
                () -> settings.setAutoStartFromNotebook(!settings.autoStartFromNotebook()));
        toggleRow("При закрытии ноутбука", () -> switch (settings.closeAction()) {
            case NOTHING -> "Linux продолжит работать в фоне.";
            case SLEEP -> "ВМ остановится и сохранит сеанс в памяти.";
            case SHUTDOWN -> "Linux получит запрос штатного выключения.";
        }, () -> switch (settings.closeAction()) {
            case NOTHING -> "Оставить";
            case SLEEP -> "Пауза";
            case SHUTDOWN -> "Выключить";
        }, () -> settings.setCloseAction(switch (settings.closeAction()) {
            case NOTHING -> FoxBookSettings.CloseAction.SLEEP;
            case SLEEP -> FoxBookSettings.CloseAction.SHUTDOWN;
            case SHUTDOWN -> FoxBookSettings.CloseAction.NOTHING;
        }));
        stepRow("Рамка экрана", "Толщина чёрной рамки в координатах интерфейса.",
                () -> settings.frameThickness() + " px", settings::frameThickness, settings::setFrameThickness, 1, 1, 8);
        stepRow("Ожидание выключения", "По истечении времени QEMU продолжит завершение.",
                () -> settings.shutdownWaitSeconds() + " с", settings::shutdownWaitSeconds,
                settings::setShutdownWaitSeconds, 15, 15, 180);
        row(38, () -> "Управление", () -> "Ctrl+Alt+G: отпустить ввод  ·  Ctrl+Alt+Q: закрыть ноутбук");
        single("Перейти в терминал", false, () -> changeMode(FoxBookSettings.UiMode.TERMINAL), () -> true);
    }

    private void help() {
        row(42, () -> "Когда Linux открыт", () -> "Клик по экрану передаёт ввод в гостя. F10 и Esc доступны после Ctrl+Alt+G.");
        HostPlatform host = HostPlatform.current();
        row(54, () -> "Запуск и ускорение", () -> (software ? "Сейчас работает TCG. " : "") + host.accelerationHint());
        if (host == HostPlatform.LINUX) {
            row(46, () -> "Пакеты Linux", () -> "Если чего-то не хватает, скопируй команду для своего дистрибутива.");
            for (LinuxPackages packages : LINUX_PACKAGES) {
                single("Копировать · " + packages.distribution(), false, () -> {
                    Minecraft.getInstance().keyboardHandler.setClipboard(packages.command());
                    notice("Команда скопирована.", false);
                }, () -> true);
            }
        }
        pairRow("Диагностика", "Журнал QEMU", () -> openPath(log("qemu.log"), false), () -> true,
                "Журнал SPICE", () -> openPath(log("spice-viewer.log"), false), () -> true);
        pairRow("Данные FoxBook", "Папка данных", () -> openPath(controller.dataDirectory(), true), () -> true,
                "Резервные копии", () -> openPath(log("backups"), true), () -> true);
        single("Скопировать сведения о ВМ", false, this::copyInfo, () -> true);
        single("Перейти в терминал", false, () -> changeMode(FoxBookSettings.UiMode.TERMINAL), () -> true);
    }

    private void downloadRow() {
        int y = row(41, () -> "Готовый Linux", () -> downloading() ? download.stage()
                : disks.stream().anyMatch(path -> name(path).equalsIgnoreCase(VmDisks.READY_IMAGE))
                        ? "Готовый образ уже в папке."
                        : "Скачать и распаковать образ в фоне.", 120);
        Action button = action(innerLeft + innerWidth - 111, y + 10, 104, "Скачать", true,
                this::downloadOrCancel, () -> downloading() ? !download.isCancelRequested()
                        : canDownload());
        refreshers.add(() -> button.label(downloading() ? (download.isCancelRequested() ? "Отмена…" : "Отменить") : "Скачать"));
    }

    private void pairRow(String title, String first, Runnable firstClick, BooleanSupplier firstActive,
                         String second, Runnable secondClick, BooleanSupplier secondActive) {
        int y = row(56, () -> title, () -> "");
        split(y + 26, first, firstClick, firstActive, second, secondClick, secondActive);
    }

    private void toggleRow(String title, String description, Supplier<String> value, Runnable toggle) {
        toggleRow(title, () -> description, value, toggle);
    }

    private void toggleRow(String title, Supplier<String> description, Supplier<String> value, Runnable toggle) {
        int y = row(40, () -> title, description, 106);
        Action button = action(innerLeft + innerWidth - 99, y + 10, 92, value.get(), false, () -> {
            toggle.run();
            save(title + " · сохранено");
        }, () -> operation == null);
        refreshers.add(() -> button.label(value.get()));
    }

    private void stepRow(String title, String description, Supplier<String> value, IntSupplier current,
                         IntConsumer update, int step, int min, int max) {
        int y = row(39, () -> title, () -> description, 129);
        int right = innerLeft + innerWidth - 7;
        action(right - 111, y + 9, 20, "−", false, () -> step(title, current, update, -step),
                () -> operation == null && current.getAsInt() > min);
        Action number = action(right - 87, y + 9, 63, value.get(), false, () -> {}, () -> false);
        refreshers.add(() -> number.label(value.get()));
        action(right - 20, y + 9, 20, "+", false, () -> step(title, current, update, step),
                () -> operation == null && current.getAsInt() < max);
    }

    private void step(String title, IntSupplier current, IntConsumer update, int delta) {
        update.accept(current.getAsInt() + delta);
        save(title + " · сохранено");
    }

    private int row(int height, Supplier<String> title, Supplier<String> description) {
        return row(height, title, description, 0);
    }

    private int row(int height, Supplier<String> title, Supplier<String> description, int reserved) {
        int y = cursor;
        rows.add(new Row(y, height, reserved, title, description));
        cursor += height + GAP;
        return y;
    }

    private void split(int y, String first, Runnable firstClick, BooleanSupplier firstActive,
                       String second, Runnable secondClick, BooleanSupplier secondActive) {
        int x = innerLeft + 7, w = (innerWidth - 14 - GAP) / 2;
        action(x, y, w, first, false, firstClick, firstActive);
        action(x + w + GAP, y, innerWidth - 14 - w - GAP, second, false, secondClick, secondActive);
    }

    private void single(String label, boolean primary, Runnable click, BooleanSupplier enabled) {
        action(innerLeft + 7, cursor, innerWidth - 14, label, primary, click, enabled);
        cursor += BUTTON + GAP;
    }

    private Action action(int x, int y, int width, String label, boolean primary, Runnable click, BooleanSupplier active) {
        Action action = new Action(width, BUTTON, label, primary, click);
        action.setX(x);
        place(action, y);
        refreshers.add(() -> action.active = active.getAsBoolean());
        return action;
    }

    private void place(AbstractWidget widget, int y) {
        controls.add(new Placed(addRenderableWidget(widget), y));
    }

    private void positionControls() {
        scroll = Math.clamp(scroll, 0, Math.max(0, cursor - viewportHeight()));
        for (Placed control : controls) {
            AbstractWidget widget = control.widget();
            int y = contentTop + control.y() - scroll;
            widget.setY(y);
            widget.visible = y >= contentTop && y + widget.getHeight() <= contentBottom;
            if (!widget.visible && widget.isFocused()) setFocused(null);
        }
    }

    private int viewportHeight() { return Math.max(1, contentBottom - contentTop); }

    @Override public boolean mouseScrolled(double x, double y, double horizontal, double vertical) {
        if (x >= left && x <= left + panelWidth && y >= contentTop && y < contentBottom && vertical != 0) {
            if (terminalMode()) {
                terminal.scroll((int) Math.copySign(Math.max(1, Math.min(20, Math.abs(vertical) * 3)), vertical));
                return true;
            }
            scroll -= (int) Math.copySign(Math.max(28, Math.min(100, Math.abs(vertical) * 32)), vertical);
            positionControls();
            return true;
        }
        return super.mouseScrolled(x, y, horizontal, vertical);
    }

    @Override public boolean keyPressed(KeyEvent event) {
        if (terminalMode() && terminal.key(event)) return true;
        if (event.key() == KEY_PAGEUP || event.key() == KEY_PAGEDOWN) {
            scroll += event.key() == KEY_PAGEUP ? -viewportHeight() + 16 : viewportHeight() - 16;
            positionControls();
            return true;
        }
        return super.keyPressed(event);
    }

    @Override public void tick() {
        if (++ticks % 20 == 0) {
            updateVm();
            if (ticks % 40 == 0) scanDisks();
        }
        refreshers.forEach(Runnable::run);
    }

    private void updateVm() {
        if (operation != null) return;
        running = controller.isVmRunning();
        paused = controller.isVmPaused();
        software = controller.usingSoftwareEmulation();
        runningDisk = controller.runningDisk();
    }

    private void scanDisks() {
        if (scanning || operation != null) return;
        scanning = true;
        Path requested = folder;
        CompletableFuture.supplyAsync(() -> {
            try { return VmDisks.scan(requested); }
            catch (IOException failure) { throw new CompletionException(failure); }
        }).whenComplete((files, failure) -> Minecraft.getInstance().execute(() -> {
            scanning = false;
            if (!requested.equals(folder) || operation != null) return;
            scanError = failure == null ? "" : "Папка недоступна · " + message(failure);
            List<Path> found = failure == null ? files : List.of();
            if (!disks.equals(found)) {
                disks = found;
                selected = controller.resolveDisk(disks);
                if (!terminalMode() && page == Page.DISKS && Minecraft.getInstance().gui.screen() == this) rebuild();
            } else if (operation == null) selected = controller.resolveDisk(disks);
            if (welcomeVisible && terminalMode()) {
                welcomeVisible = false;
                terminal.clear();
                fastfetch();
            }
        }));
    }

    private void chooseDefault(Path disk) {
        try {
            controller.setDefaultDisk(disk);
            selected = controller.resolveDisk(disks);
            if (page == Page.DISKS) rebuild();
            notice(disk == null ? "Диск выбирается автоматически." : "Диск по умолчанию: " + name(disk), false);
        } catch (IOException failure) { notice(message(failure), true); }
    }

    private void runCommand(String commandLine) {
        welcomeVisible = false;
        String[] parts = commandLine.split("\\s+", 2);
        String command = parts[0].toLowerCase(Locale.ROOT);
        String argument = parts.length == 2 ? parts[1].strip() : "";
        try {
            switch (command) {
                case "help" -> {
                    if (argument.isEmpty()) terminal.print("""
                            Обзор: fastfetch  status  settings  clear
                            Диски: ls  rescan  mount  umount  mkdisk  backup
                            Установка: folder  iso  download  cancel
                            ВМ: boot  resume  pause  shutdown
                            Настройки: set  profile  deps  logs  gui  exit
                            help <команда> — подробности. Tab — дополнение.
                            """.stripTrailing(), TEXT);
                    else terminal.print(COMMANDS.getOrDefault(argument.toLowerCase(Locale.ROOT), "Команда не найдена."), TEXT);
                }
                case "fastfetch" -> fastfetch();
                case "deps" -> LINUX_PACKAGES.forEach(packages -> {
                    terminal.print(packages.distribution(), ACCENT);
                    terminal.print(packages.command(), TEXT);
                });
                case "clear" -> terminal.clear();
                case "status" -> terminal.print("Linux: " + powerLabel() + ". Диск: " + name(selected)
                        + (running ? ". Сейчас подключён: " + name(runningDisk) : "") + ".", TEXT);
                case "ls" -> listInTerminal(argument);
                case "rescan" -> {
                    require(!scanning && operation == null, "Обновление недоступно во время текущей операции.");
                    scanDisks();
                    terminal.print("Обновляю список. Команда ls покажет результат.", MUTED);
                }
                case "mount" -> mountInTerminal(argument);
                case "umount" -> {
                    require(!locked(), "Дождись завершения текущей операции.");
                    controller.unmountDefaultDisk();
                    selected = null;
                    notice("Загрузочный диск отключён. mount auto вернёт автовыбор.", false);
                }
                case "boot", "resume" -> {
                    require(!locked(), "Дождись завершения текущей операции.");
                    require(argument.isEmpty() || command.equals("boot") && argument.equals("iso"), COMMANDS.get(command));
                    if (argument.equals("iso")) require(!running, "Сначала выключи Linux.");
                    boot(argument.equals("iso"));
                }
                case "pause" -> {
                    require(!locked() && running && !paused, "Для паузы нужна работающая ВМ.");
                    run("Ставлю Linux на паузу…", controller::pauseVm, "Linux на паузе.", false);
                }
                case "shutdown" -> {
                    require(!locked() && running, "Сейчас нет доступной работающей ВМ.");
                    askToStop();
                }
                case "iso" -> {
                    if (argument.isEmpty()) terminal.print(isoText.isBlank() ? "ISO не выбран." : isoText, TEXT);
                    else {
                        require(canChangeStorage(), "Сначала выключи Linux и дождись других операций.");
                        if (argument.equals("browse")) choose(false);
                        else if (argument.equals("clear")) updateIso(null);
                        else {
                            Path iso = parseIso(argument);
                            require(iso != null, "ISO не найден.");
                            updateIso(iso);
                        }
                    }
                }
                case "folder" -> {
                    if (argument.isEmpty()) terminal.print(folder.toString(), TEXT);
                    else if (argument.equals("open")) openPath(folder, true);
                    else {
                        require(canChangeStorage(), "Сначала выключи Linux и дождись других операций.");
                        if (argument.equals("browse")) choose(true);
                        else {
                            folderText = argument;
                            folderFromField();
                        }
                    }
                }
                case "mkdisk" -> {
                    require(canChangeStorage(), "Сначала выключи Linux и дождись других операций.");
                    int capacity = argument.isEmpty() ? settings.diskGiB() : integer(argument, 8, 256);
                    run("Создаю диск…", () -> controller.createDisk(capacity), "Новый диск создан и выбран.", false);
                }
                case "download" -> {
                    require(canDownload(), "Скачивание уже идёт, образ существует или папка занята.");
                    downloadOrCancel();
                }
                case "cancel" -> {
                    require(downloading(), "Активной загрузки нет.");
                    downloadOrCancel();
                }
                case "backup" -> {
                    require(canChangeStorage() && selectedAvailable(), "Для копии нужно выбрать диск и выключить Linux.");
                    backUpSelected();
                }
                case "settings" -> showTerminalSettings();
                case "set" -> setFromTerminal(argument);
                case "profile" -> applyTerminalProfile(argument);
                case "logs" -> {
                    switch (argument) {
                        case "qemu" -> openPath(log("qemu.log"), false);
                        case "spice" -> openPath(log("spice-viewer.log"), false);
                        case "backups" -> openPath(log("backups"), true);
                        case "open" -> openPath(controller.dataDirectory(), true);
                        default -> terminal.print(COMMANDS.get("logs"), MUTED);
                    }
                }
                case "gui" -> changeMode(FoxBookSettings.UiMode.GUI);
                case "exit" -> onClose();
                default -> notice("Неизвестная команда «" + parts[0] + "». Введи help.", true);
            }
        } catch (IOException | IllegalArgumentException failure) {
            notice(message(failure), true);
        }
    }

    private void mountInTerminal(String argument) throws IOException {
        require(!locked(), "Дождись завершения текущей операции.");
        require(!argument.isEmpty(), COMMANDS.get("mount"));
        if (argument.equals("auto")) {
            chooseDefault(null);
            return;
        }
        List<Path> images = VmDisks.scan(folder);
        disks = images;
        String name = cleanPath(argument);
        if (name.matches("[0-9]+")) {
            int position = integer(name, 1, images.size());
            chooseDefault(images.get(position - 1));
            return;
        }
        Path disk = images.stream().filter(file -> name(file).equalsIgnoreCase(name)).findFirst()
                .orElseThrow(() -> new IllegalArgumentException("Диск не найден. Команда ls покажет доступные образы."));
        chooseDefault(disk);
    }

    private void listInTerminal(String argument) {
        if (argument.equals("logs")) {
            terminal.print("qemu.log  ·  spice-viewer.log  ·  backups/\nlogs <имя> — открыть", TEXT);
            return;
        }
        require(argument.isEmpty() || argument.equals("disks"), COMMANDS.get("ls"));
        terminal.print(folder.toString(), MUTED);
        if (disks.isEmpty()) terminal.print("Нет образов .qcow2.", TEXT);
        for (int i = 0; i < disks.size(); i++) {
            Path disk = disks.get(i);
            boolean isDefault = disk.equals(selected);
            terminal.print((isDefault ? "* " : "  ") + (i + 1) + "  " + name(disk), isDefault ? ACCENT : TEXT);
        }
    }

    private void showTerminalSettings() {
        terminal.print("ram " + settings.memoryMiB() + " МиБ · cpu " + settings.vcpus() + " · fps "
                + settings.displayFps() + "\ndisk-size " + settings.diskGiB() + " ГиБ · frame " + settings.frameThickness()
                + " · timeout " + settings.shutdownWaitSeconds() + " с\nscaling "
                + (settings.smoothDisplay() ? "smooth" : "sharp") + " · autostart "
                + (settings.autoStartFromNotebook() ? "on" : "off") + " · close "
                + closeOption() + " · accel " + (settings.forceSoftwareEmulation() ? "tcg" : "auto")
                + "\nhelp set — параметры. ОЗУ, CPU и ускорение применяются при следующем запуске.", TEXT);
    }

    private String closeOption() {
        return switch (settings.closeAction()) {
            case NOTHING -> "keep";
            case SLEEP -> "sleep";
            case SHUTDOWN -> "shutdown";
        };
    }

    private void setFromTerminal(String argument) {
        require(operation == null, "Дождись завершения текущей операции.");
        String[] parts = argument.split("\\s+", 2);
        require(parts.length == 2, COMMANDS.get("set"));
        String key = parts[0].toLowerCase(Locale.ROOT), value = parts[1].toLowerCase(Locale.ROOT);
        switch (key) {
            case "ram" -> settings.setMemoryMiB(integer(value, 1024, 8192));
            case "cpu" -> settings.setVcpus(integer(value, 1, 6));
            case "accel" -> {
                require(value.equals("auto") || value.equals("tcg"), "accel: auto или tcg");
                settings.setForceSoftwareEmulation(value.equals("tcg"));
            }
            case "fps" -> settings.setDisplayFps(integer(value, 15, 60));
            case "disk-size" -> settings.setDiskGiB(integer(value, 8, 256));
            case "frame" -> settings.setFrameThickness(integer(value, 1, 8));
            case "timeout" -> settings.setShutdownWaitSeconds(integer(value, 15, 180));
            case "scaling" -> {
                require(value.equals("smooth") || value.equals("sharp"), "scaling: smooth или sharp");
                settings.setSmoothDisplay(value.equals("smooth"));
            }
            case "autostart" -> {
                require(value.equals("on") || value.equals("off"), "autostart: on или off");
                settings.setAutoStartFromNotebook(value.equals("on"));
            }
            case "close" -> settings.setCloseAction(switch (value) {
                case "keep" -> FoxBookSettings.CloseAction.NOTHING;
                case "sleep" -> FoxBookSettings.CloseAction.SLEEP;
                case "shutdown" -> FoxBookSettings.CloseAction.SHUTDOWN;
                default -> throw new IllegalArgumentException("close: keep, sleep или shutdown");
            });
            default -> throw new IllegalArgumentException(COMMANDS.get("set"));
        }
        save(key + " = " + value + " · сохранено");
    }

    private void applyTerminalProfile(String argument) {
        require(operation == null, "Дождись завершения текущей операции.");
        var profile = Arrays.stream(FoxBookSettings.PerformanceProfile.values())
                .filter(value -> value.name().equalsIgnoreCase(argument)).findFirst()
                .orElseThrow(() -> new IllegalArgumentException(COMMANDS.get("profile")));
        profile.applyTo(settings);
        save(profile.label() + " · " + profile.description());
    }

    private static void require(boolean valid, String error) {
        if (!valid) throw new IllegalArgumentException(error);
    }

    private static int integer(String value, int min, int max) {
        try {
            int number = Integer.parseInt(value);
            if (number >= min && number <= max) return number;
        } catch (NumberFormatException ignored) { }
        throw new IllegalArgumentException(max < min ? "Нет доступных дисков." : "Допустимый диапазон: " + min + "–" + max);
    }

    private void fastfetch() {
        terminal.fetch(List.of("fox@book", "FoxBook VM · Minecraft 26.3", "Linux: " + powerLabel(),
                "ОЗУ: " + settings.memoryMiB() + " МиБ · vCPU: " + settings.vcpus(),
                "Диск: " + (selectedAvailable() ? name(selected) : "—"), "help · Tab · gui"));
    }

    private String powerLabel() { return paused ? "на паузе" : running ? "работает" : "выключен"; }

    private List<String> completeCommand(String line) {
        String value = line.stripLeading();
        int first = value.indexOf(' ');
        if (first < 0) return suggestions("", value, COMMANDS.keySet().stream().sorted().toList());
        String command = value.substring(0, first).toLowerCase(Locale.ROOT);
        String argument = value.substring(first + 1).stripLeading();
        String prefix = command + " ";
        List<String> options = switch (command) {
            case "help" -> COMMANDS.keySet().stream().sorted().toList();
            case "ls" -> List.of("disks", "logs");
            case "boot" -> List.of("iso");
            case "folder" -> List.of("browse", "open");
            case "iso" -> List.of("browse", "clear");
            case "logs" -> List.of("qemu", "spice", "backups", "open");
            case "profile" -> List.of("light", "balanced", "browser");
            case "mount" -> {
                List<String> names = new ArrayList<>();
                names.add("auto");
                disks.forEach(file -> names.add(name(file).contains(" ") ? "\"" + name(file) + "\"" : name(file)));
                yield names;
            }
            case "set" -> SETTING_NAMES;
            default -> List.of();
        };
        if (command.equals("set") && argument.contains(" ")) {
            int separator = argument.indexOf(' ');
            String name = argument.substring(0, separator).toLowerCase(Locale.ROOT);
            prefix += name + " ";
            argument = argument.substring(separator + 1).stripLeading();
            options = switch (name) {
                case "close" -> List.of("keep", "sleep", "shutdown");
                case "scaling" -> List.of("smooth", "sharp");
                case "autostart" -> List.of("on", "off");
                case "accel" -> List.of("auto", "tcg");
                case "fps" -> List.of("15", "30", "45", "60");
                case "ram" -> List.of("1536", "2560", "4096", "6144");
                case "cpu" -> List.of("1", "2", "4", "6");
                default -> List.of();
            };
        }
        return suggestions(prefix, argument, options);
    }

    private static List<String> suggestions(String prefix, String input, List<String> values) {
        String key = input.replaceFirst("^\"", "").toLowerCase(Locale.ROOT);
        return values.stream().filter(value -> value.replaceFirst("^\"", "").toLowerCase(Locale.ROOT).startsWith(key))
                .map(value -> prefix + value).toList();
    }

    private void boot(boolean installer) {
        if (!installer) {
            run("Запускаю Linux…", controller::startOrResumeFromNotebook, "Linux запущен.", true);
            return;
        }
        Path iso = parseIso(isoText);
        if (iso == null) { notice("Выбери доступный файл ISO для Linux.", true); return; }
        Runnable start = () -> {
            int size = settings.diskGiB(), memory = settings.memoryMiB(), cpus = settings.vcpus();
            run("Запускаю установщик…", () -> controller.startInstall(iso, size, memory, cpus),
                    "Установщик Linux запущен.", true);
        };
        if (selectedAvailable()) {
            dialog("Загрузка установщика", "ВМ получит доступ к диску " + name(selected)
                    + ". Программа установки сможет изменить его данные.", "Загрузить ISO", start, null, null);
        } else start.run();
    }

    private void askToStop() {
        dialog("Выключить Linux?", "Linux получит запрос на штатное завершение работы. Сохрани открытые документы.",
                "Выключить", () -> run("Жду выключения Linux…", controller::stopVm, "Linux выключен.", false), null, null);
    }

    private void dialog(String title, String body, String label, Runnable click, String other, Runnable otherClick) {
        Minecraft.getInstance().setScreenAndShow(new Choice(this, title, body, label, click, other, otherClick));
    }

    private void choose(boolean chooseFolder) {
        if (!canChangeStorage()) return;
        pickerOpen = true;
        Path initial = chooseFolder ? folder : parseIso(isoText);
        if (!chooseFolder && initial != null) initial = initial.getParent();
        try {
            FoxBookFileDialogs.choose(initial, chooseFolder, result -> {
                pickerOpen = false;
                if (Minecraft.getInstance().gui.screen() != this) return;
                if (result.error() != null) notice("Не удалось открыть обзор: " + result.error(), true);
                else if (result.path() != null && !chooseFolder) updateIso(result.path());
                else if (result.path() != null && !result.path().equals(folder)) confirmFolder(result.path());
            });
        } catch (RuntimeException | LinkageError error) {
            pickerOpen = false;
            notice("Не удалось открыть обзор: " + message(error), true);
        }
    }

    private void folderFromField() {
        try {
            Path path = Path.of(cleanPath(folderText)).toAbsolutePath().normalize();
            if (!Files.isDirectory(path)) notice("Папка не найдена.", true);
            else if (!path.equals(folder)) confirmFolder(path);
        } catch (IllegalArgumentException error) { notice("Проверь путь к папке.", true); }
    }

    private void confirmFolder(Path target) {
        dialog("Смена папки дисков", "Выбранная папка: " + target + ". Диски в прежней папке сохранятся.",
                "Сменить папку", () -> changeFolder(target, false),
                "Скопировать диски", () -> changeFolder(target, true));
    }

    private void changeFolder(Path target, boolean copy) {
        Path previous = folder;
        run(copy ? "Копирую диски…" : "Меняю папку…", () -> {
            if (controller.isVmRunning()) throw new IOException("Сначала выключи Linux.");
            if (copy && (!Files.isDirectory(previous) || !Files.isSameFile(previous, target))) {
                List<Path> existing = VmDisks.scan(previous);
                for (Path disk : existing) {
                    if (Files.exists(target.resolve(disk.getFileName()))) throw new IOException("В папке уже есть " + name(disk));
                }
                for (Path disk : existing) copyDisk(disk, target.resolve(disk.getFileName()));
            }
            controller.setDiskDirectory(target);
        }, copy ? "Диски скопированы. Оригиналы сохранены." : "Папка дисков обновлена.", false);
    }

    private void backUpSelected() {
        Path disk = selected;
        if (disk == null) return;
        String stem = name(disk).substring(0, name(disk).length() - ".qcow2".length());
        Path destination = log("backups").resolve(stem + "-" + LocalDateTime.now().format(BACKUP_TIME) + ".qcow2");
        run("Копирую диск в «Резервные копии»…", () -> {
            if (controller.isVmRunning()) throw new IOException("Сначала выключи Linux.");
            copyDisk(disk, destination);
        }, "Резервная копия готова. См. вкладку «Помощь».", false);
    }

    private static void copyDisk(Path source, Path target) throws IOException {
        Files.createDirectories(target.getParent());
        if (Files.size(source) > Files.getFileStore(target.getParent()).getUsableSpace())
            throw new IOException("Недостаточно места для копии " + name(source));
        Path temporary = Files.createTempFile(target.getParent(), "foxbook-backup-", ".part");
        try {
            Files.copy(source, temporary, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
            Files.move(temporary, target);
        } finally { Files.deleteIfExists(temporary); }
    }

    private void downloadOrCancel() {
        if (downloading()) {
            DefaultDiskDownload task = download;
            CompletableFuture.runAsync(task::cancel);
            return;
        }
        if (!canChangeStorage()) return;
        DefaultDiskDownload task = new DefaultDiskDownload(folder);
        download = task;
        CompletableFuture.runAsync(task).whenComplete((ignored, failure) -> Minecraft.getInstance().execute(() -> {
            notice(task.stage(), task.failure() != null || failure != null);
            scanDisks();
        }));
    }

    private void run(String busy, Checked command, String success, boolean openViewer) {
        if (locked()) return;
        operation = busy;
        refreshers.forEach(Runnable::run);
        CompletableFuture.runAsync(() -> {
            try { command.run(); }
            catch (Exception failure) { throw new CompletionException(failure); }
        }).whenComplete((ignored, failure) -> Minecraft.getInstance().execute(() -> {
            operation = null;
            updateVm();
            Path currentFolder = controller.diskDirectory();
            if (!currentFolder.equals(folder)) {
                folder = currentFolder;
                disks = List.of();
                selected = controller.resolveDisk(disks);
                if (page == Page.DISKS && Minecraft.getInstance().gui.screen() == this) rebuild();
            }
            notice(failure == null ? success : message(failure), failure != null);
            scanDisks();
            if (openViewer && failure == null && running && Minecraft.getInstance().gui.screen() == this) {
                Minecraft.getInstance().setScreenAndShow(new VmViewerScreen(controller));
            }
        }));
    }

    private void openPath(Path path, boolean directory) {
        EventQueue.invokeLater(() -> {
            try {
                if (directory) Files.createDirectories(path);
                if (!Files.exists(path)) throw new IOException("Файл появится после запуска ВМ.");
                if (HostPlatform.current() == HostPlatform.LINUX) {
                    new ProcessBuilder("xdg-open", path.toAbsolutePath().toString())
                            .redirectOutput(ProcessBuilder.Redirect.DISCARD)
                            .redirectError(ProcessBuilder.Redirect.DISCARD).start();
                } else {
                    Desktop.getDesktop().open(path.toFile());
                }
            } catch (IOException | RuntimeException failure) {
                Minecraft.getInstance().execute(() -> notice(message(failure), true));
            }
        });
    }

    private void copyInfo() {
        Minecraft.getInstance().keyboardHandler.setClipboard("FoxBook VM / Minecraft 26.3\n"
                + "Linux: " + (paused ? "paused" : running ? "running" : "stopped")
                + "\nAcceleration: " + controller.acceleratorLabel()
                + "\nRAM: " + settings.memoryMiB() + " MiB, vCPU: " + settings.vcpus()
                + ", display: " + settings.displayFps() + " FPS\nQCOW2 images: " + disks.size());
        notice("Сведения скопированы.", false);
    }

    @Override public void onFilesDrop(List<Path> paths) {
        if (!canChangeStorage()) return;
        paths.stream().filter(path -> parseIso(path.toString()) != null).findFirst().ifPresent(path -> {
            if (page != Page.DISKS) open(Page.DISKS);
            updateIso(path);
        });
    }

    private void updateIso(Path path) {
        isoText = path == null ? "" : path.toString();
        settings.setSelectedIso(isoText);
        save(path == null ? "Выбор ISO сброшен." : "Выбран ISO: " + name(path));
        rebuild();
    }

    private static Path parseIso(String value) {
        if (value.isBlank()) return null;
        try {
            Path path = Path.of(cleanPath(value)).toAbsolutePath().normalize();
            return name(path).toLowerCase(Locale.ROOT).endsWith(".iso") && Files.isRegularFile(path) ? path : null;
        } catch (IllegalArgumentException ignored) { return null; }
    }

    private static String cleanPath(String value) {
        String path = value.strip();
        return path.length() >= 2 && path.charAt(0) == '"' && path.charAt(path.length() - 1) == '"'
                ? path.substring(1, path.length() - 1) : path;
    }

    private boolean selectedAvailable() { return selected != null && disks.contains(selected); }
    private boolean canDownload() {
        return canChangeStorage() && disks.stream().noneMatch(path -> name(path).equalsIgnoreCase(VmDisks.READY_IMAGE));
    }
    private boolean locked() { return operation != null || pickerOpen || downloading(); }
    private boolean canChangeStorage() { return !locked() && !running; }
    private static boolean downloading() { return download != null && !download.done(); }
    private Path log(String filename) { return controller.dataDirectory().resolve(filename); }

    private record LinuxPackages(String distribution, String command) {}
    private static String name(Path path) { return path == null ? "—" : path.getFileName().toString(); }
    private static Component text(String value) { return Component.literal(value); }

    private void save(String notice) {
        try { settings.save(); notice(notice, false); }
        catch (IOException failure) { notice("Не удалось сохранить: " + message(failure), true); }
        refreshers.forEach(Runnable::run);
    }

    private void notice(String value, boolean failed) {
        status = value;
        error = failed;
        if (terminalMode() && terminal != null) terminal.print(value, failed ? ALERT : GREEN);
    }
    private static String message(Throwable throwable) {
        Throwable cause = throwable instanceof CompletionException && throwable.getCause() != null
                ? throwable.getCause() : throwable;
        return cause.getMessage() == null ? cause.getClass().getSimpleName() : cause.getMessage();
    }

    @Override public void extractBackground(GuiGraphicsExtractor graphics, int x, int y, float delta) {}

    @Override public void extractRenderState(GuiGraphicsExtractor graphics, int mouseX, int mouseY, float delta) {
        graphics.fillGradient(0, 0, width, height, 0xed21191f, 0xf20e0e17);
        tile(graphics, left, top, left + panelWidth, top + panelHeight, PANEL);
        graphics.fillGradient(left + 3, top + 1, left + panelWidth - 3, top + 35, 0xff462a30, PANEL);
        fox(graphics, left + 11, top + 7, 2);
        graphics.text(font, "FoxBook VM", left + 44, top + 9, TEXT);
        String state = paused ? "На паузе" : running ? "Linux работает" : "Linux выключен";
        graphics.fill(left + 45, top + 24, left + 49, top + 28, running && !paused ? GREEN : ACCENT);
        graphics.text(font, state, left + 53, top + 22, MUTED);
        graphics.fill(left + 10, top + 63, left + panelWidth - 10, top + 64, BORDER);

        if (terminalMode()) {
            terminal.draw(graphics);
            renderFooter(graphics, mouseX, mouseY);
            super.extractRenderState(graphics, mouseX, mouseY, delta);
            return;
        }
        graphics.enableScissor(innerLeft, contentTop, innerLeft + innerWidth, contentBottom);
        for (Row row : rows) {
            int y = contentTop + row.y() - scroll;
            if (y + row.height() <= contentTop || y >= contentBottom) continue;
            tile(graphics, innerLeft, y, innerLeft + innerWidth, y + row.height(), CARD);
            int available = innerWidth - 16 - row.reserved();
            if (y + 7 >= contentTop && y + 16 <= contentBottom)
                graphics.text(font, fit(font, row.title().get(), available), innerLeft + 8, y + 7, TEXT);
            if (y + 20 >= contentTop && y + 29 <= contentBottom)
                graphics.text(font, fit(font, row.description().get(), available), innerLeft + 8, y + 20, MUTED);
        }
        graphics.disableScissor();
        if (cursor > viewportHeight()) {
            int x = left + panelWidth - 8;
            int thumb = Math.max(10, viewportHeight() * viewportHeight() / cursor);
            int y = contentTop + scroll * (viewportHeight() - thumb) / (cursor - viewportHeight());
            graphics.fill(x, contentTop, x + 2, contentBottom, BORDER);
            graphics.fill(x, y, x + 2, y + thumb, ACCENT);
        }
        renderFooter(graphics, mouseX, mouseY);
        super.extractRenderState(graphics, mouseX, mouseY, delta);
    }

    private void renderFooter(GuiGraphicsExtractor graphics, int mouseX, int mouseY) {
        int y = contentBottom + 5;
        graphics.fill(left + 10, y, left + panelWidth - 10, y + 1, BORDER);
        String label = operation != null ? operation : downloading() ? download.stage() : status;
        if (label.isBlank()) label = download != null && download.done() ? download.stage()
                : "Esc — назад  ·  Колесо / PgUp / PgDn — прокрутка";
        String transfer = "";
        double progress = 0;
        if (downloading() && download.total() > 0) {
            progress = Math.clamp((double) download.completed() / download.total(), 0, 1);
            transfer = Math.round(progress * 100) + "%";
        }
        int available = panelWidth - 24 - (transfer.isBlank() ? 0 : font.width(transfer) + 10);
        graphics.text(font, fit(font, label, available), left + 12, y + 6, error && operation == null && !downloading() ? ALERT : MUTED);
        if (mouseX >= left + 12 && mouseX < left + 12 + available && mouseY >= y + 4
                && mouseY <= y + 16 && font.width(label) > available)
            graphics.setTooltipForNextFrame(font, text(label), mouseX, mouseY);
        if (!transfer.isBlank()) graphics.text(font, transfer, left + panelWidth - 12 - font.width(transfer), y + 6, ACCENT);
        if (downloading()) {
            int track = panelWidth - 24;
            int trackY = Math.min(y + 18, top + panelHeight - 4);
            graphics.fill(left + 12, trackY, left + 12 + track, trackY + 2, BORDER);
            int filled = (int) (track * progress);
            int start = 0;
            if (download.total() <= 0) {
                filled = Math.max(6, track / 5);
                start = (int) ((System.nanoTime() / 12_000_000L) % Math.max(1, track - filled));
            }
            if (filled > 0) graphics.fill(left + 12 + start, trackY, left + 12 + start + filled, trackY + 2, ACCENT);
        }
    }

    @Override public boolean isPauseScreen() { return false; }

    private record Row(int y, int height, int reserved, Supplier<String> title, Supplier<String> description) {}
    private record Placed(AbstractWidget widget, int y) {}
    @FunctionalInterface private interface Checked { void run() throws Exception; }

    private static final class Choice extends Screen {
        private final VmSetupScreen parent;
        private final String body, label, other;
        private final Runnable click, second;
        private int x, y, w;

        Choice(VmSetupScreen parent, String title, String body, String label, Runnable click, String other, Runnable second) {
            super(text(title));
            this.parent = parent;
            this.body = body;
            this.label = label;
            this.click = click;
            this.other = other;
            this.second = second;
        }

        @Override protected void init() {
            w = Math.min(380, width - 22);
            x = (width - w) / 2;
            y = (height - 122) / 2;
            int count = other == null ? 2 : 3;
            int control = (w - 20 - (count - 1) * GAP) / count;
            item(x + 10, control, label, true, click);
            if (other != null) item(x + 10 + control + GAP, control, other, false, second);
            item(x + 10 + (count - 1) * (control + GAP), control, "Отмена", false, null);
        }

        private void item(int x, int w, String label, boolean primary, Runnable action) {
            Action button = addRenderableWidget(new Action(w, BUTTON, label, primary, () -> {
                onClose();
                if (action != null) action.run();
            }));
            button.setPosition(x, y + 91);
        }

        @Override public void extractBackground(GuiGraphicsExtractor graphics, int x, int y, float delta) {}

        @Override public void extractRenderState(GuiGraphicsExtractor graphics, int mouseX, int mouseY, float delta) {
            graphics.fillGradient(0, 0, width, height, 0xf1271b22, 0xf2101018);
            tile(graphics, x, y, x + w, y + 122, PANEL);
            fox(graphics, x + 10, y + 8, 2);
            graphics.text(font, fit(font, getTitle().getString(), w - 52), x + 44, y + 16, ACCENT);
            graphics.enableScissor(x + 9, y + 39, x + w - 9, y + 85);
            graphics.textWithWordWrap(font, text(body), x + 11, y + 41, w - 22, TEXT);
            graphics.disableScissor();
            super.extractRenderState(graphics, mouseX, mouseY, delta);
        }

        @Override public boolean isPauseScreen() { return false; }
        @Override public void onClose() { Minecraft.getInstance().setScreenAndShow(parent); }
    }
}
