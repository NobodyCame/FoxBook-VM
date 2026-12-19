package dev.fabriclinuxvm;

import static dev.fabriclinuxvm.FoxBookText.tr;

import dev.fabriclinuxvm.vm.FoxBookSettings.UiMode;
import dev.fabriclinuxvm.vm.VmController;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.Component;

import java.io.IOException;

import static dev.fabriclinuxvm.FoxBookTheme.*;

/** Lets the player choose how to control FoxBook on first open. */
final class FoxBookModeScreen extends Screen {
    private final VmController controller;
    private String error;
    private int x, y, w;

    FoxBookModeScreen(VmController controller) {
        super(Component.literal(tr("Выбор интерфейса FoxBook")));
        this.controller = controller;
    }

    @Override protected void init() {
        w = Math.min(380, width - 18);
        x = (width - w) / 2;
        y = Math.max(4, (height - 150) / 2);
        option(44, tr("Обычная панель · рекомендуется"), true, UiMode.GUI);
        option(92, tr("Терминал"), false, UiMode.TERMINAL);
    }

    private void option(int offset, String title, boolean primary, UiMode mode) {
        Action button = addRenderableWidget(new Action(w - 26, 22, title, primary, () -> choose(mode)));
        button.setPosition(x + 13, y + offset);
    }

    private void choose(UiMode mode) {
        controller.settings().setUiMode(mode);
        try {
            controller.saveSettings();
            Minecraft.getInstance().setScreenAndShow(new VmSetupScreen(controller));
        } catch (IOException failure) {
            controller.settings().setUiMode(null);
            error = tr("Не удалось сохранить выбор: ") + failure.getMessage();
        }
    }

    @Override public void extractBackground(GuiGraphicsExtractor graphics, int x, int y, float delta) {}

    @Override public void extractRenderState(GuiGraphicsExtractor graphics, int mouseX, int mouseY, float delta) {
        graphics.fillGradient(0, 0, width, height, 0xeb251b22, 0xf011101a);
        tile(graphics, x, y, x + w, y + 149, PANEL);
        graphics.fillGradient(x + 3, y + 1, x + w - 3, y + 38, 0xff462a30, PANEL);
        fox(graphics, x + 13, y + 8, 2);
        graphics.text(font, "FoxBook VM", x + 49, y + 10, TEXT);
        graphics.text(font, tr("Как будешь управлять ноутбуком?"), x + 49, y + 22, MUTED);
        graphics.text(font, fit(font, tr("Вкладки, кнопки и готовые профили."), w - 26), x + 14, y + 73, MUTED);
        graphics.text(font, fit(font, tr("Команды, история и дополнение по Tab."), w - 26), x + 14, y + 121, MUTED);
        graphics.text(font, fit(font, error == null ? tr("Режим можно сменить в любое время.") : error, w - 26),
                x + 14, y + 135, error == null ? MUTED : ALERT);
        super.extractRenderState(graphics, mouseX, mouseY, delta);
    }

    @Override public boolean isPauseScreen() { return false; }
}
