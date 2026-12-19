package dev.fabriclinuxvm;

import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.Font;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.Tooltip;
import net.minecraft.network.chat.Component;

/** FoxBook's shared in-game palette, controls and pixel fox. */
final class FoxBookTheme {
    static final int PANEL = 0xff191820, CARD = 0xff22212b, BORDER = 0xff383541;
    static final int TEXT = 0xfff5ede7, MUTED = 0xffc0b3bd, ACCENT = 0xffffa260;
    static final int GREEN = 0xff98dbad, ALERT = 0xffffa6a6;

    private static final String[] FOX = {
            "o...........o",
            "oo.........oo",
            "oco.......oco",
            "ocoo.....ooco",
            "ooooooOoooooo",
            "oooooOOOooooo",
            "ooocOOOOOcooo",
            ".cckOOOOOkcc.",
            "..cccOOOccc..",
            "...cckkccc...",
            ".....ckc.....",
            "......c......"
    };

    private FoxBookTheme() {}

    static void tile(GuiGraphicsExtractor graphics, int left, int top, int right, int bottom, int color) {
        graphics.fill(left + 3, top, right - 3, bottom, color);
        graphics.fill(left + 1, top + 1, left + 3, bottom - 1, color);
        graphics.fill(right - 3, top + 1, right - 1, bottom - 1, color);
        graphics.fill(left, top + 3, left + 1, bottom - 3, color);
        graphics.fill(right - 1, top + 3, right, bottom - 3, color);
    }

    static void fox(GuiGraphicsExtractor graphics, int left, int top, int scale) {
        for (int y = 0; y < FOX.length; y++) {
            String row = FOX[y];
            for (int x = 0; x < row.length(); x++) {
                int color = switch (row.charAt(x)) {
                    case 'o' -> 0xffe96932;
                    case 'O' -> 0xffff9a52;
                    case 'c' -> 0xffffdfbb;
                    case 'k' -> 0xff34202b;
                    default -> 0;
                };
                if (color != 0) graphics.fill(left + x * scale, top + y * scale,
                        left + (x + 1) * scale, top + (y + 1) * scale, color);
            }
        }
    }

    static String fit(Font font, String text, int width) {
        if (width <= 0) return "";
        return font.width(text) <= width ? text
                : font.plainSubstrByWidth(text, Math.max(0, width - font.width("…"))) + "…";
    }

    static final class Action extends Button {
        private final boolean primary;
        private boolean selected;

        Action(int width, int height, String label, boolean primary, Runnable click) {
            super(0, 0, width, height, Component.literal(label), button -> click.run(), DEFAULT_NARRATION);
            this.primary = primary;
        }

        void select(boolean value) { selected = value; }
        void label(String value) { setMessage(Component.literal(value)); }
        void help(String text) { setTooltip(Tooltip.create(Component.literal(text))); }

        @Override protected void extractContents(GuiGraphicsExtractor graphics, int mouseX, int mouseY, float delta) {
            boolean hot = isHoveredOrFocused();
            int bg = !active ? 0xff292631 : primary ? (hot ? 0xffffb57f : ACCENT)
                    : selected ? 0xff513227 : hot ? 0xff433a47 : 0xff322e39;
            int fg = !active ? 0xff958994 : primary ? 0xff241a1e : selected ? 0xffffc498 : TEXT;
            int x = getX(), y = getY(), w = getWidth(), h = getHeight();
            tile(graphics, x, y, x + w, y + h, bg);
            if (isFocused() || selected) graphics.fill(x + 4, y + h - 2, x + w - 4, y + h - 1,
                    primary ? 0xff693b2a : ACCENT);
            Font font = Minecraft.getInstance().font;
            String label = fit(font, getMessage().getString(), w - 8);
            graphics.text(font, label, x + (w - font.width(label)) / 2, y + (h - font.lineHeight) / 2 + 1, fg, !primary);
        }
    }
}
