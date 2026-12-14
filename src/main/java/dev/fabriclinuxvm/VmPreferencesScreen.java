package dev.fabriclinuxvm;

import dev.fabriclinuxvm.vm.FoxBookSettings;
import dev.fabriclinuxvm.vm.VmController;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.Component;

import java.io.IOException;

/** Persistent, per-instance laptop and QEMU preferences. */
final class VmPreferencesScreen extends Screen {
    private final VmController controller;
    private final Screen parent;
    private Button autoStartButton;
    private Button closeActionButton;
    private Button ramMinusButton, ramPlusButton;
    private Button cpuMinusButton, cpuPlusButton;
    private Button frameMinusButton, framePlusButton;
    private Button timeoutMinusButton, timeoutPlusButton;
    private String status = "Настройки сохраняются автоматически.";

    VmPreferencesScreen(VmController controller, Screen parent) {
        super(Component.literal("FoxBook VM — Настройки"));
        this.controller = controller;
        this.parent = parent;
    }

    @Override protected void init() {
        int panelWidth = Math.min(440, width - 24);
        int left = (width - panelWidth) / 2;
        int top = Math.max(8, (height - 360) / 2);
        int buttonRight = left + panelWidth - 44;
        int buttonLeft = buttonRight - 50;

        autoStartButton = addRenderableWidget(Button.builder(Component.empty(), b -> {
            controller.settings().setAutoStartFromNotebook(!controller.settings().autoStartFromNotebook());
            changed("Автозапуск");
            refreshLabels();
        }).bounds(left, top + 39, panelWidth, 20).build());
        closeActionButton = addRenderableWidget(Button.builder(Component.empty(), b -> {
            FoxBookSettings settings = controller.settings();
            settings.setCloseAction(switch (settings.closeAction()) {
                case SLEEP -> FoxBookSettings.CloseAction.SHUTDOWN;
                case SHUTDOWN -> FoxBookSettings.CloseAction.NOTHING;
                case NOTHING -> FoxBookSettings.CloseAction.SLEEP;
            });
            changed("Поведение при закрытии ноутбука");
            refreshLabels();
        }).bounds(left, top + 64, panelWidth, 20).build());

        ramMinusButton = stepButton("−", buttonLeft, top + 112, () -> adjustRam(-512));
        ramPlusButton = stepButton("+", buttonRight, top + 112, () -> adjustRam(512));
        cpuMinusButton = stepButton("−", buttonLeft, top + 141, () -> adjustCpu(-1));
        cpuPlusButton = stepButton("+", buttonRight, top + 141, () -> adjustCpu(1));
        frameMinusButton = stepButton("−", buttonLeft, top + 170, () -> adjustFrame(-1));
        framePlusButton = stepButton("+", buttonRight, top + 170, () -> adjustFrame(1));
        timeoutMinusButton = stepButton("−", buttonLeft, top + 199, () -> adjustTimeout(-15));
        timeoutPlusButton = stepButton("+", buttonRight, top + 199, () -> adjustTimeout(15));

        addRenderableWidget(Button.builder(Component.literal("Готово"), b -> onClose())
                .bounds(left + panelWidth - 90, top + 320, 90, 20).build());
        refreshLabels();
    }

    private Button stepButton(String label, int x, int y, Runnable action) {
        return addRenderableWidget(Button.builder(Component.literal(label), b -> action.run())
                .bounds(x, y, 44, 20).build());
    }

    private void adjustRam(int amount) {
        FoxBookSettings settings = controller.settings();
        settings.setMemoryMiB(settings.memoryMiB() + amount);
        changed("Память");
        refreshLabels();
    }

    private void adjustCpu(int amount) {
        FoxBookSettings settings = controller.settings();
        settings.setVcpus(settings.vcpus() + amount);
        changed("Процессоры");
        refreshLabels();
    }

    private void adjustFrame(int amount) {
        FoxBookSettings settings = controller.settings();
        settings.setFrameThickness(settings.frameThickness() + amount);
        changed("Толщина рамки");
        refreshLabels();
    }

    private void adjustTimeout(int amount) {
        FoxBookSettings settings = controller.settings();
        settings.setShutdownWaitSeconds(settings.shutdownWaitSeconds() + amount);
        changed("Таймаут штатного выключения");
        refreshLabels();
    }

    private void refreshLabels() {
        FoxBookSettings settings = controller.settings();
        if (autoStartButton != null) autoStartButton.setMessage(Component.literal(
                "Запуск по предмету: " + (settings.autoStartFromNotebook() ? "автоматически" : "только вручную")));
        if (closeActionButton != null) closeActionButton.setMessage(Component.literal(switch (settings.closeAction()) {
            case SLEEP -> "Закрытие ноутбука: пауза VM в RAM";
            case SHUTDOWN -> "Закрытие ноутбука: выключить Linux";
            case NOTHING -> "Закрытие ноутбука: оставить VM работать";
        }));
    }

    private void changed(String setting) {
        try {
            controller.saveSettings();
            status = setting + " сохранено. RAM и CPU применятся при следующем запуске.";
        } catch (IOException exception) {
            status = "Не удалось сохранить настройки: " + exception.getMessage();
        }
    }

    @Override public void extractRenderState(GuiGraphicsExtractor graphics, int mouseX, int mouseY, float delta) {
        int panelWidth = Math.min(440, width - 24);
        int left = (width - panelWidth) / 2;
        int top = Math.max(8, (height - 360) / 2);

        graphics.fill(left - 10, top - 8, left + panelWidth + 10, top + 348, 0xF0101420);
        graphics.outline(left - 10, top - 8, panelWidth + 20, 356, 0xFF58677F);
        graphics.centeredText(font, "FoxBook VM — Настройки", width / 2, top + 3, 0xFFFFFFFF);
        graphics.text(font, "Поведение ноутбука", left, top + 24, 0xFFB7C7E0);
        graphics.text(font, "Ресурсы и оформление VM", left, top + 91, 0xFFB7C7E0);

        FoxBookSettings settings = controller.settings();
        graphics.text(font, "ОЗУ: " + settings.memoryMiB() + " MiB", left, top + 118, 0xFFFFFFFF);
        graphics.text(font, "Ядра CPU: " + settings.vcpus(), left, top + 147, 0xFFFFFFFF);
        graphics.text(font, "Толщина рамки: " + settings.frameThickness() + " px", left, top + 176, 0xFFFFFFFF);
        graphics.text(font, "Ожидание выключения: " + settings.shutdownWaitSeconds() + " сек", left, top + 205, 0xFFFFFFFF);
        graphics.text(font, "Пауза останавливает QEMU в RAM; это не ACPI-сон Arch.", left, top + 233, 0xFFABB6C7);
        graphics.text(font, "Ctrl+Alt+Q — закрыть ноутбук · Esc — вернуться в игру", left, top + 249, 0xFFABB6C7);
        graphics.textWithWordWrap(font, Component.literal(status), left, top + 273, panelWidth, 0xFFFFFFFF);
        super.extractRenderState(graphics, mouseX, mouseY, delta);
    }

    @Override public boolean isPauseScreen() { return false; }

    @Override public void onClose() {
        Minecraft.getInstance().setScreenAndShow(parent);
    }
}
