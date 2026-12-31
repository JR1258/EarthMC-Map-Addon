package net.townymap.gui;

import net.minecraft.client.gui.screens.Screen;

/**
 * Shown once, on the first launch where no EarthMC API key is set.
 *
 * <p>Built to inform, not to block: the addon is fully usable without a key and the panel says so
 * before it says anything else. Everything drawn on the map -- borders, town names, nation colours,
 * players, the imagery layer, hovering a town, searching by name -- reads the live map and needs
 * nothing. A key only adds what EarthMC keeps in its API alone.
 */
public final class ApiKeyNoticeScreen extends NoticeScreen {

    /** Named so step 1 can quote the button by the words actually printed on it. */
    private static final String BTN_CHAT = "Get key from chat";

    public ApiKeyNoticeScreen(Screen parent) { super(parent); }

    @Override
    protected void build() {
        head.add(Row.of("Add your EarthMC API key", TITLE));
        head.add(Row.of("Optional - everything on the map already works without one.", SUBTITLE));

        rows.add(Row.gap("ALREADY WORKING", LABEL));
        rows.add(Row.bullet("Town borders, nation colours and town names"));
        rows.add(Row.bullet("Players, the EarthMC imagery layer and search"));
        rows.add(Row.bullet("Hovering a town for its mayor, nation and size"));
        rows.add(Row.bullet("Town cards: mayor, board, gold, residents and claims"));

        rows.add(Row.gap("A KEY ALSO SHOWS", LABEL));
        rows.add(Row.bullet("Open and for-sale status, and claim limits"));
        rows.add(Row.bullet("Active resident counts"));
        rows.add(Row.bullet("The overclaim and outsider-spawn overlays"));
        rows.add(Row.bullet("Player cards and nation pages"));

        rows.add(Row.gap("TO ADD ONE", LABEL));
        // The button does steps 1 and 3; the manual route stays written down because it has to keep
        // working for anyone who declines the chat prompt, and because a panel reading only "press
        // the button" would leave them nothing to fall back on.
        //
        // copy first, create second. Which one a player needs depends on whether they already have
        // a key, which nothing here can know -- but copy is harmless when they do not, and create
        // is the one that would act on an account that is already set up.
        rows.add(Row.step("1", "Press \"" + BTN_CHAT + "\" - it runs ", "/api key copy"));
        rows.add(Row.step("2", "Never made one? It offers ", "/api key create"));
        rows.add(Row.step("3", "Or paste one into ", "Settings > Advanced > EarthMC API Key"));

        rows.add(Row.gap("EarthMC's API has required a key since 19 November.", DIM));
        rows.add(Row.of("The map side of this addon is unaffected either way.", DIM));

        // First, because it is the route that does not involve copying a 171-character token by
        // hand. Cancelling its prompt comes back here rather than dropping the player into the
        // world, so the panel is not spent by looking at the offer and declining it.
        button(BTN_CHAT, () -> {
            markSeen();
            ApiKeyCaptureFlow.start(this);
        });
        button("Open settings", () -> {
            markSeen();
            this.minecraft.gui.setScreen(new TownyMapConfigScreen(parent));
        });
        button("Continue without", this::onClose);
    }

    @Override
    protected void markSeen() { net.townymap.TownyMapMod.markApiKeyNoticeSeen(); }
}
