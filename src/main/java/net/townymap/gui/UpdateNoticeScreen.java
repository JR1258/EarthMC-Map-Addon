package net.townymap.gui;

import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.MutableComponent;
import net.minecraft.util.Util;
import net.townymap.TownyMapMod;
import net.townymap.api.UpdateCheck;

import java.net.URI;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Shown once for every new version of this mod, with its release notes. After that a line in chat does
 * the reminding.
 */
public final class UpdateNoticeScreen extends NoticeScreen {

    /** Between two points, which are whole paragraphs here and not the single lines of the API key notice. */
    private static final int POINT_GAP = 3;

    // As much markdown as release notes use.
    private static final Pattern HEADING = Pattern.compile("#+\\s+(.+)|\\*\\*([^*]+)\\*\\*:?");
    private static final Pattern POINT = Pattern.compile("(\\s*)[-*]\\s+(.+)");
    private static final Pattern STYLED = Pattern.compile(
            "`([^`]+)`|\\[([^]]+)]\\([^)]*\\)|\\*{1,2}(?=\\S)([^*]+)(?<=\\S)\\*{1,2}");

    private final UpdateCheck.Status update;

    public UpdateNoticeScreen(Screen parent, UpdateCheck.Status update) {
        super(parent);
        this.update = update;
    }

    @Override
    protected int maxWidth() { return 420; }

    @Override
    protected void build() {
        head.add(Row.of("Version " + update.version() + " is out", TITLE));
        head.add(Row.of("You have " + UpdateCheck.installed() + ".", SUBTITLE));
        addNotes();
        foot.add(Row.gap("To turn off: Settings > General > Update Notices", DIM));

        button("Download", () -> {
            Util.getPlatform().openUri(URI.create(TownyMapMod.DOWNLOAD_PAGE));
            onClose();
        });
        // Stays open behind the browser: having read them is when somebody decides.
        button("Release notes", () -> {
            markSeen();
            Util.getPlatform().openUri(URI.create(update.page()));
        });
        button("Later", this::onClose);
    }

    /** Turns the notes into rows. A line that starts nothing new carries on the one before it. */
    private void addNotes() {
        String text = "";
        int indent = 0;
        boolean code = false;
        for (String line : (update.notes() + "\n\n").split("\\R", -1)) {
            String words = line.strip();
            boolean fence = words.startsWith("```");
            if (code && !fence) { rows.add(new Row(colored(line, COMMAND), BODY, 0, 0)); continue; }

            Matcher heading = HEADING.matcher(words), point = POINT.matcher(line);
            boolean starts = fence || words.isEmpty() || words.equals("---") || heading.matches() || point.matches();
            if (!starts) { text = text.isEmpty() ? words : text + " " + words; continue; }

            addText(text, indent);
            text = "";
            indent = 0;
            if (fence) {
                code = !code;
            } else if (heading.matches()) {
                addHeading(heading.group(1) != null ? heading.group(1) : heading.group(2));
            } else if (point.matches()) {
                text = point.group(2);
                indent = INDENT * (1 + point.group(1).length() / 2);
            }
        }
    }

    private void addHeading(String words) {
        // Notes may open with their own version number, which the title has just said.
        if (words.endsWith(update.version())) return;
        rows.add(Row.gap(words.replaceFirst(":$", "").toUpperCase(Locale.ROOT), LABEL));
    }

    private void addText(String text, int indent) {
        if (text.isEmpty()) return;
        if (rows.isEmpty()) rows.add(Row.gap("WHAT'S NEW", LABEL));
        rows.add(new Row(styled(text), BODY, indent, indent > 0 ? POINT_GAP : GAP));
    }

    /** Commands in their colour, what is bold in white, and links as plain words. */
    private static Component styled(String text) {
        MutableComponent out = Component.empty();
        Matcher m = STYLED.matcher(text);
        int at = 0;
        while (m.find()) {
            out.append(text.substring(at, m.start()));
            if (m.group(1) != null) out.append(colored(m.group(1), COMMAND));
            else if (m.group(2) != null) out.append(m.group(2));
            else out.append(colored(m.group(3), TITLE));
            at = m.end();
        }
        return out.append(text.substring(at));
    }

    @Override
    protected void markSeen() { TownyMapMod.markUpdateNoticeSeen(update.version()); }
}
