package schemaround;

import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.util.InputUtil;
import net.minecraft.nbt.NbtCompound;
import net.minecraft.nbt.NbtIo;
import net.minecraft.nbt.NbtList;
import net.minecraft.nbt.NbtSizeTracker;
import net.minecraft.text.Text;
import net.minecraft.util.math.BlockPos;
import org.lwjgl.glfw.GLFW;

import net.minecraft.block.Block;
import net.minecraft.block.BlockState;
import net.minecraft.client.gui.DrawContext;
import net.minecraft.client.gui.screen.Screen;
import net.minecraft.client.gui.widget.ButtonWidget;
import net.minecraft.client.world.ClientWorld;
import net.minecraft.command.argument.BlockArgumentParser;
import net.minecraft.registry.Registries;
import java.util.LinkedHashSet;
import java.util.Set;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.StringJoiner;
import java.util.stream.Stream;

public class SchemAround implements ClientModInitializer {
    private static final int BLOCKS_PER_TICK = 50;
    private final ArrayDeque<String> queue = new ArrayDeque<>();
    private boolean wasDown;
    private boolean wasDown2;
    private final List<Ghost> ghosts = new ArrayList<>();
    private ClientWorld ghostWorld;
    private Path folder;

    @Override
    public void onInitializeClient() {
        folder = FabricLoader.getInstance().getGameDir().resolve("schematic");
        try { Files.createDirectories(folder); } catch (Exception e) { e.printStackTrace(); }
        ClientTickEvents.END_CLIENT_TICK.register(this::tick);
    }

    private void tick(MinecraftClient client) {
        if (client.player == null) { queue.clear(); return; }

        // Polled directly, because key 1 is already bound to the hotbar
        boolean down = client.currentScreen == null && (InputUtil.isKeyPressed(client.getWindow(), GLFW.GLFW_KEY_LEFT_ALT)
                        || InputUtil.isKeyPressed(client.getWindow(), GLFW.GLFW_KEY_RIGHT_ALT))
                && InputUtil.isKeyPressed(client.getWindow(), GLFW.GLFW_KEY_1);
        if (down && !wasDown) {
            if (!queue.isEmpty()) {
                queue.clear();
                say(client, "Build cancelled");
            } else {
                load(client);
            }
        }
        wasDown = down;

        boolean down2 = client.currentScreen == null
                && (InputUtil.isKeyPressed(client.getWindow(), GLFW.GLFW_KEY_LEFT_ALT)
                        || InputUtil.isKeyPressed(client.getWindow(), GLFW.GLFW_KEY_RIGHT_ALT))
                && InputUtil.isKeyPressed(client.getWindow(), GLFW.GLFW_KEY_2);
        if (down2 && !wasDown2) client.setScreen(new PickScreen());
        wasDown2 = down2;

        for (int i = 0; i < BLOCKS_PER_TICK && !queue.isEmpty(); i++) {
            client.player.networkHandler.sendChatCommand(queue.poll());
        }
    }

    private record Entry(int x, int y, int z, String state) {}

    private void load(MinecraftClient client) {
        try {
            // Use whichever schematic was added or saved most recently
            Path source;
            try (Stream<Path> files = Files.list(folder)) {
                source = files.filter(p -> p.toString().toLowerCase().endsWith(".litematic")
                                || p.toString().toLowerCase().endsWith(".schem"))
                        .max(Comparator.comparingLong(p -> p.toFile().lastModified()))
                        .orElse(null);
            }
            if (source == null) { say(client, "Put a schematic in " + folder); return; }
            boolean isLitematic = source.toString().toLowerCase().endsWith(".litematic");
            NbtCompound root = NbtIo.readCompressed(source, NbtSizeTracker.ofUnlimitedBytes());
            List<Entry> entries = isLitematic ? readLitematic(root) : readSchem(root);
            if (entries.isEmpty()) { say(client, "Schematic is empty"); return; }

            // Bounding box of the blocks, used to center the build on the player
            int minX = Integer.MAX_VALUE, minY = Integer.MAX_VALUE, minZ = Integer.MAX_VALUE;
            int maxX = Integer.MIN_VALUE, maxZ = Integer.MIN_VALUE;
            for (Entry e : entries) {
                minX = Math.min(minX, e.x()); maxX = Math.max(maxX, e.x());
                minY = Math.min(minY, e.y());
                minZ = Math.min(minZ, e.z()); maxZ = Math.max(maxZ, e.z());
            }
            BlockPos feet = client.player.getBlockPos();
            BlockPos origin = feet.add(-(maxX - minX + 1) / 2 - minX, -minY, -(maxZ - minZ + 1) / 2 - minZ);

            entries.sort(Comparator.comparingInt(Entry::y)); // bottom up
            for (Entry e : entries) {
                BlockPos p = origin.add(e.x(), e.y(), e.z());
                if (p.equals(feet) || p.equals(feet.up())) continue; // don't bury the player
                // "keep" only fills empty space, so existing builds aren't overwritten
                queue.add("setblock " + p.getX() + " " + p.getY() + " " + p.getZ() + " " + e.state() + " keep");
            }
            say(client, "Placing " + queue.size() + " blocks");
        } catch (Exception e) {
            queue.clear();
            say(client, "Could not read schematic: " + e.getMessage());
        }
    }

    // Litematica: one or more regions, block ids bit-packed into longs
    private List<Entry> readLitematic(NbtCompound root) {
        List<Entry> out = new ArrayList<>();
        NbtCompound regions = root.getCompoundOrEmpty("Regions");
        for (String name : regions.getKeys()) {
            NbtCompound region = regions.getCompoundOrEmpty(name);
            NbtCompound pos = region.getCompoundOrEmpty("Position");
            NbtCompound size = region.getCompoundOrEmpty("Size");
            int sx = size.getInt("x", 0), sy = size.getInt("y", 0), sz = size.getInt("z", 0);
            int w = Math.abs(sx), h = Math.abs(sy), l = Math.abs(sz);
            // A negative size means the region extends backwards from its position
            int ox = pos.getInt("x", 0) + (sx < 0 ? sx + 1 : 0);
            int oy = pos.getInt("y", 0) + (sy < 0 ? sy + 1 : 0);
            int oz = pos.getInt("z", 0) + (sz < 0 ? sz + 1 : 0);

            NbtList palette = region.getListOrEmpty("BlockStatePalette");
            String[] states = new String[palette.size()];
            for (int i = 0; i < states.length; i++) {
                NbtCompound entry = palette.getCompoundOrEmpty(i);
                NbtCompound props = entry.getCompoundOrEmpty("Properties");
                StringJoiner joined = new StringJoiner(",", "[", "]").setEmptyValue("");
                for (String key : props.getKeys()) joined.add(key + "=" + props.getString(key, ""));
                states[i] = entry.getString("Name", "minecraft:air") + joined;
            }

            long[] data = region.getLongArray("BlockStates").orElseThrow();
            int bits = Math.max(2, 32 - Integer.numberOfLeadingZeros(states.length - 1));
            long mask = (1L << bits) - 1;

            for (int i = 0; i < w * h * l; i++) {
                long start = (long) i * bits;
                int index = (int) (start >>> 6), offset = (int) (start & 63);
                long value = data[index] >>> offset;
                if (offset + bits > 64) value |= data[index + 1] << (64 - offset);

                String state = states[(int) (value & mask)];
                if (state.equals("minecraft:air")) continue;
                out.add(new Entry(ox + i % w, oy + i / (w * l), oz + (i / w) % l, state));
            }
        }
        return out;
    }

    // Sponge .schem (versions 2 and 3, as saved by WorldEdit)
    private List<Entry> readSchem(NbtCompound root) {
        if (root.contains("Schematic")) root = root.getCompoundOrEmpty("Schematic");
        int width = root.getShort("Width", (short) 0) & 0xFFFF;
        int height = root.getShort("Height", (short) 0) & 0xFFFF;
        int length = root.getShort("Length", (short) 0) & 0xFFFF;

        boolean v3 = root.contains("Blocks");
        NbtCompound blocks = v3 ? root.getCompoundOrEmpty("Blocks") : root;
        NbtCompound palette = blocks.getCompoundOrEmpty("Palette");
        byte[] data = blocks.getByteArray(v3 ? "Data" : "BlockData").orElseThrow();

        String[] states = new String[palette.getSize()];
        for (String key : palette.getKeys()) states[palette.getInt(key, 0)] = key;

        List<Entry> out = new ArrayList<>();
        int pos = 0;
        for (int i = 0; i < width * height * length; i++) {
            int id = 0, shift = 0;
            byte b;
            do {
                b = data[pos++];
                id |= (b & 0x7F) << shift;
                shift += 7;
            } while ((b & 0x80) != 0);

            if (states[id].equals("minecraft:air")) continue;
            out.add(new Entry(i % width, i / (width * length), (i / width) % length, states[id]));
        }
        return out;
    }

    private record Ghost(BlockPos pos, BlockState placed, BlockState original) {}

    private List<Entry> read(Path source) throws Exception {
        NbtCompound root = NbtIo.readCompressed(source, NbtSizeTracker.ofUnlimitedBytes());
        return source.toString().toLowerCase().endsWith(".litematic") ? readLitematic(root) : readSchem(root);
    }

    // Client-side only: nothing is sent to the server
    private void showGhosts(MinecraftClient client, List<Path> sources) {
        clearGhosts(client);
        ghostWorld = client.world;
        BlockPos feet = client.player.getBlockPos();
        int nextX = 0;
        boolean first = true;
        int failed = 0;
        for (Path source : sources) {
            try {
                List<Entry> entries = read(source);
                if (entries.isEmpty()) continue;
                int minX = Integer.MAX_VALUE, minY = Integer.MAX_VALUE, minZ = Integer.MAX_VALUE;
                int maxX = Integer.MIN_VALUE, maxZ = Integer.MIN_VALUE;
                for (Entry e : entries) {
                    minX = Math.min(minX, e.x()); maxX = Math.max(maxX, e.x());
                    minY = Math.min(minY, e.y());
                    minZ = Math.min(minZ, e.z()); maxZ = Math.max(maxZ, e.z());
                }
                int width = maxX - minX + 1;
                // The first one surrounds you, the others line up beside it
                int startX = first ? feet.getX() - width / 2 : nextX;
                BlockPos origin = new BlockPos(startX - minX, feet.getY() - minY,
                        feet.getZ() - (maxZ - minZ + 1) / 2 - minZ);
                nextX = startX + width + 2;
                first = false;

                for (Entry e : entries) {
                    BlockPos p = origin.add(e.x(), e.y(), e.z());
                    if (p.equals(feet) || p.equals(feet.up())) continue;
                    BlockState original = client.world.getBlockState(p);
                    if (!original.isAir()) continue;
                    try {
                        BlockState state = BlockArgumentParser.block(Registries.BLOCK, e.state(), false).blockState();
                        if (client.world.setBlockState(p, state, Block.NOTIFY_LISTENERS | Block.FORCE_STATE)) {
                            ghosts.add(new Ghost(p, state, original));
                        }
                    } catch (Exception unknownBlock) {
                        // skip blocks this Minecraft version doesn't have
                    }
                }
            } catch (Exception e) {
                failed++;
            }
        }
        say(client, "Showing " + ghosts.size() + " fake blocks" + (failed > 0 ? ", " + failed + " file(s) failed" : ""));
    }

    private void clearGhosts(MinecraftClient client) {
        if (client.world == ghostWorld && ghostWorld != null) {
            for (Ghost g : ghosts) {
                if (client.world.getBlockState(g.pos()) == g.placed()) {
                    client.world.setBlockState(g.pos(), g.original(), Block.NOTIFY_LISTENERS | Block.FORCE_STATE);
                }
            }
        }
        ghosts.clear();
    }

    private class PickScreen extends Screen {
        private static final int PER_PAGE = 6;
        private final List<Path> files = new ArrayList<>();
        private final Set<Path> picked = new LinkedHashSet<>();
        private int page;

        PickScreen() {
            super(Text.literal("Pick schematics"));
            try (Stream<Path> list = Files.list(folder)) {
                list.filter(p -> p.toString().toLowerCase().endsWith(".litematic")
                                || p.toString().toLowerCase().endsWith(".schem"))
                        .sorted()
                        .forEach(files::add);
            } catch (Exception e) {
                e.printStackTrace();
            }
        }

        @Override
        protected void init() {
            int left = width / 2 - 100;
            for (int i = 0; i < PER_PAGE && page * PER_PAGE + i < files.size(); i++) {
                Path path = files.get(page * PER_PAGE + i);
                addDrawableChild(ButtonWidget.builder(label(path), button -> {
                    if (!picked.remove(path)) picked.add(path);
                    button.setMessage(label(path));
                }).dimensions(left, 35 + i * 22, 200, 20).build());
            }
            addDrawableChild(ButtonWidget.builder(Text.literal("Next page"), b -> {
                page = (page + 1) * PER_PAGE < files.size() ? page + 1 : 0;
                clearAndInit();
            }).dimensions(left, 170, 200, 20).build());
            addDrawableChild(ButtonWidget.builder(Text.literal("Show"), b -> {
                close();
                showGhosts(client, new ArrayList<>(picked));
            }).dimensions(left, 192, 98, 20).build());
            addDrawableChild(ButtonWidget.builder(Text.literal("Remove fake blocks"), b -> {
                close();
                clearGhosts(client);
            }).dimensions(left + 102, 192, 98, 20).build());
        }

        private Text label(Path path) {
            return Text.literal((picked.contains(path) ? "[X] " : "[ ] ") + path.getFileName());
        }

        @Override
        public void render(DrawContext context, int mouseX, int mouseY, float delta) {
            super.render(context, mouseX, mouseY, delta);
            context.drawCenteredTextWithShadow(textRenderer, title, width / 2, 15, 0xFFFFFFFF);
        }
    }

    private void say(MinecraftClient client, String message) {
        client.player.sendMessage(Text.literal(message), true);
    }
}
