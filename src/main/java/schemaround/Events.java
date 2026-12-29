package schemaround;

import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.client.message.v1.ClientReceiveMessageEvents;
import net.fabricmc.fabric.api.client.rendering.v1.hud.HudElementRegistry;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.gui.DrawContext;
import net.minecraft.client.gui.screen.Screen;
import net.minecraft.client.gui.widget.ButtonWidget;
import net.minecraft.client.gui.widget.TextFieldWidget;
import net.minecraft.client.util.InputUtil;
import net.minecraft.item.ItemStack;
import net.minecraft.item.Items;
import net.minecraft.registry.Registries;
import net.minecraft.text.Text;
import net.minecraft.util.Identifier;
import org.lwjgl.glfw.GLFW;

import java.nio.file.Files;
import java.nio.file.StandardOpenOption;
import java.security.SecureRandom;
import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Alt+3: free-entry raffle and auction with automatic refunds. */
public class Events implements ClientModInitializer {
    private static final int GOLD = 0xFFFFC83D, WHITE = 0xFFFFFFFF, GREY = 0xFFB0B0B0, PANEL = 0xE0101018;
    private static final Pattern PAID = Pattern.compile(
            "^\\.?([A-Za-z0-9_]{1,16}) paid you \\$ ?([\\d,]+(?:\\.\\d+)?) ?([KMBTkmbt]?)\\.?$");
    private static final Pattern CHAT = Pattern.compile("^[^:]*?\\.?([A-Za-z0-9_]{3,16}): (.*)$");
    private static final Pattern VANILLA = Pattern.compile("^<\\.?([A-Za-z0-9_]{3,16})> (.*)$");

    private enum Mode { IDLE, RAFFLE, SPINNING, AUCTION, RESULT }

    private Mode mode = Mode.IDLE;
    private long endsAt, spinStart;
    private String prize = "", keyword = "", result = "";
    private final Set<String> entrants = new LinkedHashSet<>();
    private final Map<String, Long> bids = new LinkedHashMap<>();
    private final ArrayDeque<String> refunds = new ArrayDeque<>();
    private ItemStack item = ItemStack.EMPTY;
    private long minimum;
    private int winnerIndex, refundTimer;
    private boolean wasDown;

    @Override
    public void onInitializeClient() {
        ClientTickEvents.END_CLIENT_TICK.register(this::tick);
        ClientReceiveMessageEvents.GAME.register((message, overlay) -> {
            if (!overlay) onMessage(message.getString());
        });
        ClientReceiveMessageEvents.CHAT.register((message, signed, sender, params, time) ->
                onMessage(params.applyChatDecoration(message).getString()));
        HudElementRegistry.addLast(Identifier.of("schemaround", "events"), (context, counter) -> drawHud(context));
    }

    private void onMessage(String raw) {
        String line = raw.replaceAll("\u00a7.", "").trim();
        Matcher paid = PAID.matcher(line);
        if (paid.matches()) {
            if (mode == Mode.AUCTION) {
                long amount = money(paid.group(2) + paid.group(3));
                if (amount > 0) {
                    bids.merge(paid.group(1), amount, Long::sum);
                    log("bid " + paid.group(1) + " " + amount);
                }
            }
            return;
        }
        if (mode != Mode.RAFFLE || keyword.isEmpty()) return;
        Matcher chat = VANILLA.matcher(line);
        if (!chat.matches()) chat = CHAT.matcher(line);
        if (chat.matches() && chat.group(2).trim().equalsIgnoreCase(keyword)) entrants.add(chat.group(1));
    }

    private void tick(MinecraftClient client) {
        if (client.player == null) return;
        var window = client.getWindow();
        boolean down = client.currentScreen == null
                && (InputUtil.isKeyPressed(window, GLFW.GLFW_KEY_LEFT_ALT)
                        || InputUtil.isKeyPressed(window, GLFW.GLFW_KEY_RIGHT_ALT))
                && InputUtil.isKeyPressed(window, GLFW.GLFW_KEY_3);
        if (down && !wasDown) client.setScreen(new Menu());
        wasDown = down;

        long now = System.currentTimeMillis();
        if (mode == Mode.RAFFLE && now >= endsAt) spin();
        else if (mode == Mode.AUCTION && now >= endsAt) finishAuction();
        else if (mode == Mode.SPINNING && now - spinStart >= 6000) {
            result = new ArrayList<>(entrants).get(winnerIndex) + " wins " + prize + "!";
            log("raffle " + result);
            mode = Mode.RESULT;
            endsAt = now + 30000;
        } else if (mode == Mode.RESULT && now >= endsAt) mode = Mode.IDLE;

        // One refund every 2 seconds so the server doesn't reject them
        if (!refunds.isEmpty() && ++refundTimer >= 40) {
            refundTimer = 0;
            String command = refunds.poll();
            client.player.networkHandler.sendChatCommand(command);
            log("sent /" + command);
        }
    }

    private void spin() {
        if (entrants.isEmpty()) {
            result = "Raffle ended with no entries";
            mode = Mode.RESULT;
            endsAt = System.currentTimeMillis() + 10000;
            return;
        }
        winnerIndex = new SecureRandom().nextInt(entrants.size());
        spinStart = System.currentTimeMillis();
        mode = Mode.SPINNING;
    }

    private void finishAuction() {
        String winner = null;
        long best = 0;
        for (var bid : bids.entrySet()) {
            if (bid.getValue() >= minimum && bid.getValue() > best) {
                winner = bid.getKey();
                best = bid.getValue();
            }
        }
        for (var bid : bids.entrySet()) {
            if (!bid.getKey().equals(winner)) refunds.add("pay " + bid.getKey() + " " + bid.getValue());
        }
        result = winner == null ? "No winning bid"
                : winner + " wins " + item.getName().getString() + " for $" + format(best);
        log("auction " + result);
        bids.clear();
        mode = Mode.RESULT;
        endsAt = System.currentTimeMillis() + 30000;
    }

    private void cancel() {
        for (var bid : bids.entrySet()) refunds.add("pay " + bid.getKey() + " " + bid.getValue());
        bids.clear();
        entrants.clear();
        mode = Mode.IDLE;
    }

    private void drawHud(DrawContext context) {
        if (mode == Mode.IDLE && refunds.isEmpty()) return;
        var font = MinecraftClient.getInstance().textRenderer;
        int x = context.getScaledWindowWidth() / 2;
        long now = System.currentTimeMillis();
        long left = Math.max(0, (endsAt - now + 999) / 1000);
        String time = String.format("%d:%02d", left / 60, left % 60);

        if (mode == Mode.RAFFLE) {
            panel(context, x - 120, 4, 240, 46);
            context.drawCenteredTextWithShadow(font, "RAFFLE: " + prize + "  " + time, x, 10, GOLD);
            context.drawCenteredTextWithShadow(font,
                    keyword.isEmpty() ? "Entries are added by the host" : "Type \"" + keyword + "\" in chat to enter", x, 23, WHITE);
            context.drawCenteredTextWithShadow(font, entrants.size() + " entered", x, 36, GREY);
        } else if (mode == Mode.SPINNING) {
            List<String> names = new ArrayList<>(entrants);
            double t = Math.min(1, (now - spinStart) / 5500.0);
            double eased = 1 - Math.pow(1 - t, 3);
            double step = Math.PI * 2 / names.size();
            double turn = eased * (Math.PI * 10 - winnerIndex * step);
            panel(context, x - 110, 4, 220, 150);
            context.drawCenteredTextWithShadow(font, "\u25bc", x, 10, GOLD);
            // Show at most about 16 names around the wheel so they stay readable
            int every = Math.max(1, names.size() / 16);
            for (int i = 0; i < names.size(); i++) {
                if (i % every != 0 && i != winnerIndex) continue;
                double angle = turn + i * step - Math.PI / 2;
                int nx = x + (int) (Math.cos(angle) * 72);
                int ny = 82 + (int) (Math.sin(angle) * 58);
                context.drawCenteredTextWithShadow(font, names.get(i), nx, ny, i == winnerIndex && t == 1 ? GOLD : WHITE);
            }
        } else if (mode == Mode.AUCTION) {
            panel(context, x - 120, 4, 240, 100);
            context.drawCenteredTextWithShadow(font, "AUCTION  " + time, x, 10, GOLD);
            var matrices = context.getMatrices();
            matrices.pushMatrix();
            matrices.translate((float) x, 45f);
            matrices.rotate((now % 4000) / 4000f * (float) (Math.PI * 2));
            matrices.scale(2.5f, 2.5f);
            context.drawItem(item, -8, -8);
            matrices.popMatrix();
            var top = bids.entrySet().stream().max(Map.Entry.comparingByValue());
            context.drawCenteredTextWithShadow(font, item.getName().getString(), x, 70, WHITE);
            context.drawCenteredTextWithShadow(font, "/pay me to bid, minimum $" + format(minimum) + " (losers refunded)", x, 81, GREY);
            context.drawCenteredTextWithShadow(font,
                    top.map(e -> "Top: " + e.getKey() + " $" + format(e.getValue())).orElse("No bids yet"), x, 92, GOLD);
        } else if (mode == Mode.RESULT) {
            panel(context, x - 130, 4, 260, 24);
            context.drawCenteredTextWithShadow(font, result, x, 12, GOLD);
        }
        if (!refunds.isEmpty()) {
            context.drawCenteredTextWithShadow(font, "Refunding " + refunds.size() + " bidder(s)...", x, 160, GREY);
        }
    }

    private static void panel(DrawContext context, int x, int y, int w, int h) {
        context.fill(x, y, x + w, y + h, PANEL);
        context.fill(x, y, x + w, y + 2, GOLD);
        context.fill(x, y + h - 1, x + w, y + h, GOLD);
    }

    private static long money(String text) {
        String s = text.replace(",", "").replace("$", "").trim().toUpperCase();
        if (s.isEmpty()) return 0;
        long scale = switch (s.charAt(s.length() - 1)) {
            case 'K' -> 1_000L;
            case 'M' -> 1_000_000L;
            case 'B' -> 1_000_000_000L;
            case 'T' -> 1_000_000_000_000L;
            default -> 1L;
        };
        if (scale > 1) s = s.substring(0, s.length() - 1);
        try {
            return Math.round(Double.parseDouble(s) * scale);
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    private static String format(long n) {
        return String.format(Locale.US, "%,d", n);
    }

    private static void log(String line) {
        try {
            Files.writeString(FabricLoader.getInstance().getConfigDir().resolve("schemaround-payments.log"),
                    new Date() + " " + line + "\n", StandardOpenOption.CREATE, StandardOpenOption.APPEND);
        } catch (Exception e) {
            e.printStackTrace();
        }
    }

    private class Menu extends Screen {
        private int page; // 0 choose, 1 raffle, 2 auction
        private final List<TextFieldWidget> fields = new ArrayList<>();
        private final List<String> labels = new ArrayList<>();
        private String error = "";

        Menu() {
            super(Text.literal("Events"));
        }

        @Override
        protected void init() {
            fields.clear();
            labels.clear();
            int left = width / 2 - 100;
            if (mode == Mode.RAFFLE || mode == Mode.AUCTION || mode == Mode.SPINNING) {
                button("End now", left, 80, 200, () -> { endsAt = 0; close(); });
                button("Cancel (refunds bids)", left, 104, 200, () -> { cancel(); close(); });
            } else if (page == 0) {
                button("Raffle", left, 80, 200, () -> { page = 1; clearAndInit(); });
                button("Auction", left, 104, 200, () -> { page = 2; clearAndInit(); });
            } else if (page == 1) {
                field("Prize", "", 50);
                field("Word to type to enter", "join", 82);
                field("Seconds", "60", 114);
                field("Extra names (comma separated)", "", 146);
                button("Start raffle", left, 180, 200, this::startRaffle);
            } else {
                ItemStack held = client.player.getMainHandStack();
                field("Item", held.isEmpty() ? "diamond" : Registries.ITEM.getId(held.getItem()).getPath(), 50);
                field("Minimum bid (like 500k)", "1k", 82);
                field("Seconds", "60", 114);
                button("Start auction", left, 180, 200, this::startAuction);
            }
        }

        private void button(String text, int x, int y, int w, Runnable action) {
            addDrawableChild(ButtonWidget.builder(Text.literal(text), b -> action.run()).dimensions(x, y, w, 20).build());
        }

        private void field(String label, String value, int y) {
            TextFieldWidget f = new TextFieldWidget(textRenderer, width / 2 - 100, y, 200, 18, Text.literal(label));
            f.setMaxLength(500);
            f.setText(value);
            fields.add(addDrawableChild(f));
            labels.add(label);
        }

        private String value(int i) {
            return fields.get(i).getText().trim();
        }

        private void startRaffle() {
            long seconds = money(value(2));
            if (value(0).isEmpty() || seconds < 5) {
                error = "Enter a prize and at least 5 seconds";
                return;
            }
            prize = value(0);
            keyword = value(1);
            entrants.clear();
            for (String name : value(3).split(",")) {
                if (!name.isBlank()) entrants.add(name.trim());
            }
            mode = Mode.RAFFLE;
            endsAt = System.currentTimeMillis() + seconds * 1000;
            close();
        }

        private void startAuction() {
            Identifier id = Identifier.tryParse(value(0).toLowerCase().replace(' ', '_'));
            long min = money(value(1));
            long seconds = money(value(2));
            if (id == null || !Registries.ITEM.containsId(id) || Registries.ITEM.get(id) == Items.AIR) {
                error = "Unknown item";
                return;
            }
            if (min < 1 || seconds < 5) {
                error = "Check the minimum and seconds";
                return;
            }
            item = new ItemStack(Registries.ITEM.get(id));
            minimum = min;
            bids.clear();
            mode = Mode.AUCTION;
            endsAt = System.currentTimeMillis() + seconds * 1000;
            close();
        }

        @Override
        public void renderBackground(DrawContext context, int mouseX, int mouseY, float delta) {
            super.renderBackground(context, mouseX, mouseY, delta);
            panel(context, width / 2 - 115, 16, 230, 196);
        }

        @Override
        public void render(DrawContext context, int mouseX, int mouseY, float delta) {
            super.render(context, mouseX, mouseY, delta);
            context.drawCenteredTextWithShadow(textRenderer, "EVENTS", width / 2, 24, GOLD);
            for (int i = 0; i < fields.size(); i++) {
                context.drawTextWithShadow(textRenderer, labels.get(i), width / 2 - 100, fields.get(i).getY() - 10, GREY);
            }
            context.drawCenteredTextWithShadow(textRenderer, error, width / 2, 202, 0xFFFF6060);
        }
    }
}
