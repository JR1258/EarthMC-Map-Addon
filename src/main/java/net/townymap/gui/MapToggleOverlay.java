package net.townymap.gui;

import net.minecraft.client.MinecraftClient;
import net.minecraft.client.font.TextRenderer;
import net.minecraft.client.gui.DrawContext;
import net.minecraft.client.gui.widget.ButtonWidget;
import net.minecraft.text.Style;
import net.minecraft.text.Text;
import net.townymap.TownyMapConfig;
import net.townymap.TownyMapMod;

public final class MapToggleOverlay {

    private static final int WIDTH = 92;
    private static final int HEIGHT = 20;
    private static final int GAP = 3;
    private static final int LEFT = 8;
    private static final int RESET_GAP = 3;
    private static final int RESET_WIDTH = 44;
    private static final int GROUP_GAP = 3;
    private static final int GROUP_WIDTH = 18;
    private static final int GROUP_LEFT = 40;
    private static final int GROUP_TOP = 8;
    private static final int ADD_WIDTH = 20;
    private static final int FILL_WIDTH = 34;
    private static final int SETTINGS_GAP = 7;   // extra gap above the settings button
    private static final int TOGGLE_ROWS = 6;    // Squaremap | Borders | Map mode | World | Chunks | Counter
    /** Counter is the last of those rows, and Reset sits beside it. Derived rather than written out
     *  again, because writing it out again is how Reset ended up next to Chunks: it was pinned to
     *  row 4 and stayed there when the World row was inserted above. */
    private static final int COUNTER_ROW = TOGGLE_ROWS - 1;

    private MapToggleOverlay() {}

    public static void render(DrawContext ctx, int sh, TownyMapConfig config,
                              boolean squaremapLoading, boolean bordersLoading) {
        boolean scaled = UiScale.active();
        if (scaled) UiScale.push(ctx, LEFT, togglesTop(sh));   // shrink the button column around its top-left
        try {
        TextRenderer tr = MinecraftClient.getInstance().textRenderer;
        int y = togglesTop(sh);

        drawToggle(ctx, tr, 0, y, squaremapLoading ? "Squaremap..." : "Squaremap", config.squaremapOnWorldMap());
        drawMode(ctx, tr, 1, y, bordersLoading ? "Borders..." : "Borders", borderModeLabel(config.borderOverlayMode),
                config.borderOverlayMode != 0);
        drawMode(ctx, tr, 2, y, "Map", statusModeLabel(config.townStatusOverlayMode),
                config.townStatusOverlayMode != 0);
        drawMode(ctx, tr, 3, y, "World", worldModeLabel(config),
                !TownyMapMod.viewingEarth() || config.mapWorldMode != TownyMapMod.WORLD_MODE_AUTO);
        drawToggle(ctx, tr, 4, y, "Chunks", config.chunkGridEnabled);
        drawMode(ctx, tr, COUNTER_ROW, y, "Counter", ChunkCounterOverlay.toolbarLabel(config),
                config.chunkCounterEnabled);
        if (config.chunkCounterEnabled) {
            if (ChunkCounterOverlay.isMultiMode(config)) {
                drawCounterGroupButtons(ctx, tr, config);
            }
            drawCounterResetButton(ctx, tr, y);
        }

        drawSettingsButton(ctx, tr, settingsTop(sh));
        } finally {
            if (scaled) UiScale.pop(ctx);
        }
    }

    /** Returns true if a toggle was clicked (caller should NOT open settings). */
    public static boolean handleClick(double mouseX, double mouseY, int sh, TownyMapConfig config, boolean backward) {
        if (UiScale.active()) { mouseX = UiScale.unscale(mouseX, LEFT); mouseY = UiScale.unscale(mouseY, togglesTop(sh)); }
        if (ChunkCounterOverlay.isMultiMode(config)) {
            int group = counterGroupAt(mouseX, mouseY, config);
            if (group >= 0) {
                ChunkCounterOverlay.setActiveGroup(config, group);
                return true;
            }
            if (insideCounterAdd(mouseX, mouseY, config)) {
                ChunkCounterOverlay.addGroup(config);
                return true;
            }
            if (insideCounterFill(mouseX, mouseY, config)) {
                ChunkCounterOverlay.toggleFillEnclosed(config);
                return true;
            }
        }
        if (config.chunkCounterEnabled && insideCounterReset(mouseX, mouseY, sh)) {
            ChunkCounterOverlay.clearActive(config);
            return true;
        }
        if (mouseX < LEFT || mouseX > LEFT + WIDTH) return false;

        int row = toggleRowAt(mouseY, sh);
        if (row >= 0) {
            switch (row) {
                case 0 -> TownyMapMod.setSquaremapOnWorldMap(!config.squaremapOnWorldMap());
                case 1 -> config.borderOverlayMode = (config.borderOverlayMode + (backward ? 2 : 1)) % 3;
                case 2 -> {
                    int before = config.townStatusOverlayMode;
                    config.townStatusOverlayMode = TownyMapMod.nextStatusMode(before, backward);
                    TownSearchOverlay.onStatusModeChanged(before, config.townStatusOverlayMode);
                }
                // Auto -> Terra Nostra -> Moon -> Auto. Clicking at all is the override; coming back
                // round to Auto is how the following is resumed.
                case 3 -> config.mapWorldMode = (config.mapWorldMode + (backward ? 2 : 1)) % 3;
                case 4 -> config.chunkGridEnabled = !config.chunkGridEnabled;
                case 5 -> {
                    if (config.chunkCounterEnabled) ChunkCounterOverlay.flushSelection();
                    if (!config.chunkCounterEnabled) {
                        config.chunkCounterEnabled = true;
                        config.chunkCounterMode = 2;
                        ChunkCounterOverlay.prepareMultiMode(config);
                    } else {
                        config.chunkCounterEnabled = false;
                        config.chunkCounterMode = 2;
                    }
                }
                default -> { return false; }
            }
            config.save();
            return true;
        }
        return false;
    }

    /** Returns true if the ⚙ Settings button was clicked. */
    public static boolean handleSettingsClick(double mouseX, double mouseY, int sh) {
        if (UiScale.active()) { mouseX = UiScale.unscale(mouseX, LEFT); mouseY = UiScale.unscale(mouseY, togglesTop(sh)); }
        if (mouseX < LEFT || mouseX > LEFT + WIDTH) return false;
        int sy = settingsTop(sh);
        return mouseY >= sy && mouseY <= sy + HEIGHT;
    }

    private static void drawToggle(DrawContext ctx, TextRenderer tr, int row, int baseY,
                                   String name, boolean enabled) {
        int x = LEFT;
        int y = baseY + row * (HEIGHT + GAP);
        int text = enabled ? 0xFFFFFFFF : 0xFFBDBDBD;
        String label = name + ": " + (enabled ? "ON" : "OFF");

        drawTexturedButton(ctx, x, y, WIDTH, HEIGHT, label, true, text);
        ctx.fill(x + 2, y + 3, x + 5, y + HEIGHT - 3, enabled ? 0xFF67D76B : 0xFF606060);
    }

    private static void drawMode(DrawContext ctx, TextRenderer tr, int row, int baseY,
                                 String name, String mode, boolean enabled) {
        int x = LEFT;
        int y = baseY + row * (HEIGHT + GAP);
        int text = enabled ? 0xFFFFFFFF : 0xFFBDBDBD;
        String label = name + ": " + mode;

        drawTexturedButton(ctx, x, y, WIDTH, HEIGHT, label, true, text);
        ctx.fill(x + 2, y + 3, x + 5, y + HEIGHT - 3, enabled ? 0xFF67D76B : 0xFF606060);
    }

    private static int toggleRowAt(double mouseY, int sh) {
        int baseY = togglesTop(sh);
        for (int row = 0; row < TOGGLE_ROWS; row++) {
            int top = baseY + row * (HEIGHT + GAP);
            if (mouseY >= top && mouseY <= top + HEIGHT) return row;
        }
        return -1;
    }

    /** Top edge of the toggle column — other left-side HUD must stay above this. */
    public static int togglesTop(int sh) {
        int totalHeight = TOGGLE_ROWS * HEIGHT + (TOGGLE_ROWS - 1) * GAP + SETTINGS_GAP + HEIGHT;
        return Math.max(8, (sh - totalHeight) / 2);
    }

    private static int settingsTop(int sh) {
        return togglesTop(sh) + TOGGLE_ROWS * (HEIGHT + GAP) + SETTINGS_GAP;
    }

    private static void drawSettingsButton(DrawContext ctx, TextRenderer tr, int y) {
        String label = "⚙ Settings";
        drawTexturedButton(ctx, LEFT, y, WIDTH, HEIGHT, label, true, 0xFFCCCCCC);
    }

    private static void drawCounterResetButton(DrawContext ctx, TextRenderer tr, int baseY) {
        int x = LEFT + WIDTH + RESET_GAP;
        int y = baseY + COUNTER_ROW * (HEIGHT + GAP);
        drawTexturedButton(ctx, x, y, RESET_WIDTH, HEIGHT, "Reset", true, 0xFFFF5555);
    }

    private static void drawCounterGroupButtons(DrawContext ctx, TextRenderer tr, TownyMapConfig config) {
        int y = GROUP_TOP;
        int x = counterGroupsX();
        int visibleGroups = ChunkCounterOverlay.visibleGroupCount(config);
        for (int i = 0; i < visibleGroups; i++) {
            boolean active = ChunkCounterOverlay.isActiveGroup(config, i);
            int textColor = active ? 0xFFFFFFFF : 0xFFBDBDBD;
            drawTexturedButton(ctx, x, y, GROUP_WIDTH, HEIGHT, ChunkCounterOverlay.groupLabel(i), true, textColor);
            if (active) {
                ctx.fill(x + 2, y + HEIGHT - 4, x + GROUP_WIDTH - 2, y + HEIGHT - 2,
                        0xFF000000 | ChunkCounterOverlay.groupColor(i));
            }
            x += GROUP_WIDTH + GROUP_GAP;
        }
        if (ChunkCounterOverlay.canAddGroup(config)) {
            drawTexturedButton(ctx, x, y, ADD_WIDTH, HEIGHT, "+", true, 0xFFFFFFFF);
        }
        // Fill: count/shade any area fully enclosed by the selection (draw an outline, get the inside).
        boolean fillOn = ChunkCounterOverlay.isFillEnclosed(config);
        int fx = counterFillX(config);
        drawTexturedButton(ctx, fx, y, FILL_WIDTH, HEIGHT, "Fill", true,
                fillOn ? 0xFFFFFFFF : 0xFFBDBDBD);
        ctx.fill(fx + 2, y + HEIGHT - 4, fx + FILL_WIDTH - 2, y + HEIGHT - 2,
                fillOn ? 0xFF67D76B : 0xFF606060);
    }

    private static int counterFillX(TownyMapConfig config) {
        int x = counterGroupsX()
                + ChunkCounterOverlay.visibleGroupCount(config) * (GROUP_WIDTH + GROUP_GAP);
        if (ChunkCounterOverlay.canAddGroup(config)) x += ADD_WIDTH + GROUP_GAP;
        return x;
    }

    private static boolean insideCounterFill(double mouseX, double mouseY, TownyMapConfig config) {
        if (mouseY < GROUP_TOP || mouseY > GROUP_TOP + HEIGHT) return false;
        int x = counterFillX(config);
        return mouseX >= x && mouseX <= x + FILL_WIDTH;
    }

    private static boolean insideCounterReset(double mouseX, double mouseY, int sh) {
        int x = LEFT + WIDTH + RESET_GAP;
        int y = togglesTop(sh) + COUNTER_ROW * (HEIGHT + GAP);
        return mouseX >= x && mouseX <= x + RESET_WIDTH
                && mouseY >= y && mouseY <= y + HEIGHT;
    }

    private static int counterGroupAt(double mouseX, double mouseY, TownyMapConfig config) {
        int y = GROUP_TOP;
        if (mouseY < y || mouseY > y + HEIGHT) return -1;
        int x = counterGroupsX();
        int visibleGroups = ChunkCounterOverlay.visibleGroupCount(config);
        for (int i = 0; i < visibleGroups; i++) {
            if (mouseX >= x && mouseX <= x + GROUP_WIDTH) return i;
            x += GROUP_WIDTH + GROUP_GAP;
        }
        return -1;
    }

    private static boolean insideCounterAdd(double mouseX, double mouseY, TownyMapConfig config) {
        if (!ChunkCounterOverlay.canAddGroup(config)) return false;
        int y = GROUP_TOP;
        if (mouseY < y || mouseY > y + HEIGHT) return false;
        int visibleGroups = ChunkCounterOverlay.visibleGroupCount(config);
        int x = counterGroupsX() + visibleGroups * (GROUP_WIDTH + GROUP_GAP);
        return mouseX >= x && mouseX <= x + ADD_WIDTH;
    }

    private static int counterGroupsX() {
        return GROUP_LEFT;
    }

    private static void drawTexturedButton(DrawContext ctx, int x, int y, int w, int h,
                                           String label, boolean active, int textColor) {
        DarkButtons.button(ctx, x, y, w, h, label, active, textColor, scaledMouseX(), scaledMouseY());
    }

    private static Text coloredText(String label, int textColor) {
        return Text.literal(label).setStyle(Style.EMPTY.withColor(textColor & 0xFFFFFF));
    }

    // Mouse in the column's own (unscaled) space, so button hover lines up under UI Scale.
    private static int scaledMouseX() {
        MinecraftClient mc = MinecraftClient.getInstance();
        double abs = mc.mouse.getX() * mc.getWindow().getScaledWidth() / mc.getWindow().getWidth();
        return (int) Math.round(UiScale.unscale(abs, LEFT));
    }

    private static int scaledMouseY() {
        MinecraftClient mc = MinecraftClient.getInstance();
        double abs = mc.mouse.getY() * mc.getWindow().getScaledHeight() / mc.getWindow().getHeight();
        return (int) Math.round(UiScale.unscale(abs, togglesTop(mc.getWindow().getScaledHeight())));
    }

    /** "Auto" follows the dimension you are in; the other two pin the map to one world. */
    private static String worldModeLabel(TownyMapConfig config) {
        // In Auto the label has to show what it resolved to, or the button reads the same on both worlds.
        if (config.mapWorldMode == TownyMapMod.WORLD_MODE_AUTO) {
            return "Auto: " + TownyMapMod.activeWorldName();
        }
        return config.mapWorldMode == TownyMapMod.WORLD_MODE_MOON ? "Moon" : "Terra Nostra";
    }

    private static String borderModeLabel(int mode) {
        return switch (mode) {
            case 1 -> "Countries";
            case 2 -> "States";
            default -> "OFF";
        };
    }

    private static String statusModeLabel(int mode) {
        return switch (mode) {
            case 1 -> "Public";
            case 2 -> "Overclaim";
            case 3 -> "Open";
            case 4 -> "Meganations";
            case 5 -> "Alliances";
            case 6 -> "Planning";
            // The network is fetched the moment this mode is picked, so say so rather than showing an
            // empty map for the second it takes.
            case 7 -> net.townymap.integration.CustomOverlayManager.hasIceHighways()
                    ? "Highways" : "Highways...";
            // Ruins come from the API, so say why the map looks unchanged: still loading, or no key to
            // ask with. Short on purpose -- the button is 92px and does not trim.
            case 8 -> net.townymap.api.RuinedTownTracker.hasLoaded() ? "Ruins"
                    : TownyMapMod.apiKeyState().usable() ? "Ruins..." : "Ruins (key)";
            default -> "None";
        };
    }

}
