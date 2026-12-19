package dev.fabriclinuxvm;

import static dev.fabriclinuxvm.FoxBookText.tr;

import net.minecraft.client.gui.Font;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.components.EditBox;
import net.minecraft.client.input.KeyEvent;
import net.minecraft.network.chat.Component;
import net.minecraft.util.FormattedCharSequence;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;
import java.util.function.Function;

import static com.mojang.blaze3d.platform.InputConstants.*;
import static dev.fabriclinuxvm.FoxBookTheme.*;

/** In-game command prompt with bounded output, command history and context completion. */
final class FoxBookTerminal {
    private static final String PROMPT = "fox@book $";
    private static final int BUFFER_LIMIT = 180, HISTORY_LIMIT = 50;
    private static final int LINE_HEIGHT = 11, ART_CELL = 5, FETCH_COLUMN = 89;
    private static final List<String> FOX = List.of(
            "  /\\     /\\  ",
            " /  \\___/  \\ ",
            "(  o     o  )",
            " \\    ^    / ",
            "  \\__-^-__/  ",
            "");
    private final Consumer<String> execute;
    private final Function<String, List<String>> complete;
    private final List<Line> output = new ArrayList<>();
    private final List<String> history = new ArrayList<>();
    private final List<Wrapped> wrapped = new ArrayList<>();
    private EditBox input;
    private Font font;
    private int x, top, width, bottom, scroll, historyIndex, candidateIndex;
    private String draft = "", completionApplied = "";
    private List<String> candidates = List.of();
    private boolean layoutDirty = true;

    FoxBookTerminal(Consumer<String> execute, Function<String, List<String>> complete) {
        this.execute = execute;
        this.complete = complete;
    }

    EditBox init(Font font, int x, int top, int width, int bottom) {
        String oldValue = input == null ? "" : input.getValue();
        this.font = font;
        this.x = x;
        this.top = top;
        this.width = width;
        this.bottom = bottom;
        layoutDirty = true;
        int promptWidth = font.width(PROMPT) + 15;
        input = new EditBox(font, x + promptWidth, bottom - 24, width - promptWidth - 8, 13, Component.literal(tr("Команда")));
        input.setBordered(false);
        input.setMaxLength(1024);
        input.setTextColor(TEXT);
        input.setValue(oldValue);
        return input;
    }

    void print(String message, int color) {
        for (String line : message.replace("\r", "").split("\n", -1)) output.add(new Line(line, color, null));
        outputChanged();
    }

    void fetch(List<String> facts) {
        for (int i = 0; i < Math.max(FOX.size(), facts.size()); i++) {
            String art = i < FOX.size() ? FOX.get(i) : "";
            String fact = i < facts.size() ? facts.get(i) : "";
            output.add(new Line(fact, i == 0 ? ACCENT : i == facts.size() - 1 ? MUTED : TEXT, art));
        }
        outputChanged();
    }

    private void outputChanged() {
        if (output.size() > BUFFER_LIMIT) output.subList(0, output.size() - BUFFER_LIMIT).clear();
        layoutDirty = true;
        scroll = 0;
    }

    void clear() {
        output.clear();
        scroll = 0;
        layoutDirty = true;
    }

    boolean key(KeyEvent event) {
        switch (event.key()) {
            case KEY_RETURN, KEY_NUMPADENTER -> {
                String command = input.getValue().strip();
                if (command.isEmpty()) return true;
                if (history.isEmpty() || !history.getLast().equals(command)) history.add(command);
                if (history.size() > HISTORY_LIMIT) history.removeFirst();
                historyIndex = history.size();
                input.setValue("");
                draft = "";
                resetCompletion();
                print(PROMPT + " " + command, ACCENT);
                execute.accept(command);
                return true;
            }
            case KEY_UP, KEY_DOWN -> {
                if (!history.isEmpty()) {
                    if (historyIndex == history.size()) draft = input.getValue();
                    historyIndex = Math.clamp(historyIndex + (event.key() == KEY_UP ? -1 : 1), 0, history.size());
                    input.setValue(historyIndex == history.size() ? draft : history.get(historyIndex));
                    input.moveCursorToEnd(false);
                    resetCompletion();
                }
                return true;
            }
            case KEY_TAB -> {
                String value = input.getValue();
                if (!value.equals(completionApplied) || candidates.isEmpty()) {
                    candidates = complete.apply(value);
                    candidateIndex = event.hasShiftDown() ? candidates.size() - 1 : 0;
                } else {
                    candidateIndex = Math.floorMod(candidateIndex + (event.hasShiftDown() ? -1 : 1), candidates.size());
                }
                if (!candidates.isEmpty()) {
                    completionApplied = candidates.get(candidateIndex);
                    input.setValue(completionApplied);
                    input.moveCursorToEnd(false);
                }
                return true;
            }
            case KEY_PAGEUP, KEY_PAGEDOWN -> {
                scroll(event.key() == KEY_PAGEUP ? 7 : -7);
                return true;
            }
            case KEY_L -> {
                if (event.hasControlDown()) {
                    clear();
                    return true;
                }
            }
            default -> { }
        }
        resetCompletion();
        return false;
    }

    private void resetCompletion() {
        candidates = List.of();
        completionApplied = "";
    }

    void scroll(int lines) {
        wrap();
        scroll = Math.clamp(scroll + lines, 0, Math.max(0, wrapped.size() - lineCount()));
    }

    void draw(GuiGraphicsExtractor graphics) {
        tile(graphics, x, top, x + width, bottom, 0xff14131b);
        wrap();
        int count = lineCount();
        int end = Math.max(0, wrapped.size() - scroll);
        int first = Math.max(0, end - count);
        graphics.enableScissor(x + 5, top + 5, x + width - 5, bottom - 29);
        for (int i = first; i < end; i++) {
            Wrapped line = wrapped.get(i);
            int y = top + 7 + LINE_HEIGHT * (i - first);
            int textX = x + 8;
            if (line.art() != null) {
                drawAscii(graphics, line.art(), textX + 4, y);
                graphics.fill(x + FETCH_COLUMN - 5, y - 1, x + FETCH_COLUMN - 4, y + LINE_HEIGHT - 1, BORDER);
                textX = x + FETCH_COLUMN;
            }
            graphics.text(font, line.text(), textX, y, line.color(), false);
        }
        graphics.disableScissor();
        if (wrapped.size() > count) {
            int track = bottom - top - 37;
            int thumb = Math.max(6, track * count / wrapped.size());
            int position = (track - thumb) * first / (wrapped.size() - count);
            int barX = x + width - 4;
            graphics.fill(barX, top + 7, barX + 1, top + 7 + track, BORDER);
            graphics.fill(barX, top + 7 + position, barX + 1, top + 7 + position + thumb, ACCENT);
        }
        graphics.fill(x + 5, bottom - 27, x + width - 5, bottom - 11, CARD);
        graphics.fill(x + 5, bottom - 27, x + width - 5, bottom - 26, BORDER);
        graphics.text(font, PROMPT, x + 8, input.getY(), ACCENT, false);
        String value = input.getValue();
        if (value.isEmpty()) graphics.text(font, "help", input.getX() + 5, input.getY(), MUTED, false);
        List<String> suggestions = value.equals(completionApplied) && !candidates.isEmpty() ? candidates
                : value.isBlank() ? List.of() : complete.apply(value);
        String hint = suggestions.isEmpty() ? tr("Tab: дополнить  ·  ↑↓: история  ·  Ctrl+L: очистить")
                : "Tab: " + String.join("  ", suggestions.subList(0, Math.min(4, suggestions.size())));
        graphics.text(font, fit(font, hint, width - 13), x + 8, bottom - 10, MUTED, false);
    }

    private void drawAscii(GuiGraphicsExtractor graphics, String row, int x, int y) {
        for (int i = 0; i < row.length(); i++) {
            char symbol = row.charAt(i);
            if (symbol == ' ') continue;
            String glyph = String.valueOf(symbol);
            graphics.text(font, glyph, x + i * ART_CELL + (ART_CELL - font.width(glyph)) / 2, y, ACCENT, false);
        }
    }

    private int lineCount() { return Math.max(1, (bottom - top - 35) / LINE_HEIGHT); }

    private void wrap() {
        if (!layoutDirty || font == null) return;
        layoutDirty = false;
        wrapped.clear();
        for (Line line : output) {
            if (line.text().isEmpty()) {
                wrapped.add(new Wrapped(FormattedCharSequence.EMPTY, line.color(), line.art()));
            } else {
                int textWidth = width - (line.art() == null ? 16 : FETCH_COLUMN + 9);
                String art = line.art();
                for (FormattedCharSequence row : font.split(Component.literal(line.text()), Math.max(1, textWidth))) {
                    wrapped.add(new Wrapped(row, line.color(), art));
                    if (art != null) art = "";
                }
            }
        }
    }

    private record Line(String text, int color, String art) {}
    private record Wrapped(FormattedCharSequence text, int color, String art) {}
}
