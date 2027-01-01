package autosklep;
 
import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.client.keybinding.v1.KeyBindingHelper;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.block.ShulkerBoxBlock;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.gui.DrawContext;
import net.minecraft.client.gui.screen.Screen;
import net.minecraft.client.gui.widget.ButtonWidget;
import net.minecraft.client.gui.widget.TextFieldWidget;
import net.minecraft.client.gui.screen.ingame.HandledScreen;
import net.minecraft.client.option.KeyBinding;
import net.minecraft.client.util.InputUtil;
import net.minecraft.component.DataComponentTypes;
import net.minecraft.item.*;
import net.minecraft.registry.Registries;
import net.minecraft.screen.slot.Slot;
import net.minecraft.screen.slot.SlotActionType;
import net.minecraft.text.Text;
import org.lwjgl.glfw.GLFW;
 
import java.io.IOException;
import java.nio.file.*;
import java.util.*;
 
public class AutoSklep implements ClientModInitializer {
    private static final int DELAY = 8, TIMEOUT = 100;
    private static final List<Item> ORES = List.of(Items.RAW_GOLD, Items.RAW_IRON, Items.DIAMOND,
            Items.LAPIS_LAZULI, Items.REDSTONE, Items.COAL, Items.RAW_COPPER);
 
    // te bloki lecą do kosza także z hotbara
    private static final Set<Item> JUNK = Set.of(Items.STONE, Items.COBBLESTONE, Items.DEEPSLATE,
            Items.COBBLED_DEEPSLATE, Items.ANDESITE, Items.DIORITE, Items.GRANITE, Items.TUFF,
            Items.DIRT, Items.GRAVEL);
 
    private enum State { IDLE, STOPPED, SHOP, SELL, SOLD, TRASH }
 
    private State state = State.IDLE;
    private boolean enabled;
    private boolean useTrash = true;
    private String resumeCommand = "";
    private final Path commandFile = FabricLoader.getInstance().getConfigDir().resolve("autosklep-komenda.txt");
    private int wait, age;
    private final Map<Item, Integer> lastCount = new HashMap<>(); // ile było przed ostatnim PPM
    private final Set<String> keep = new HashSet<>();
 
    @Override
    public void onInitializeClient() {
        loadKeep();
        try {
            if (Files.exists(commandFile)) resumeCommand = Files.readString(commandFile).trim();
        } catch (IOException e) {
            throw new RuntimeException(e);
        }
        KeyBinding key = KeyBindingHelper.registerKeyBinding(new KeyBinding(
                "AutoSklep ON/OFF", InputUtil.Type.KEYSYM, GLFW.GLFW_KEY_K, "AutoSklep"));
        KeyBinding menu = KeyBindingHelper.registerKeyBinding(new KeyBinding(
                "MEDUZA sell menu", InputUtil.Type.KEYSYM, GLFW.GLFW_KEY_P, "AutoSklep"));
        ClientTickEvents.END_CLIENT_TICK.register(mc -> {
            if (mc.player == null) { state = State.IDLE; wait = 100; return; }
            while (key.wasPressed()) {
                enabled = !enabled;
                state = State.IDLE;
                wait = 0;
                say(mc, enabled ? "włączony" : "wyłączony");
            }
            while (menu.wasPressed()) {
                if (mc.currentScreen == null) {
                    state = State.IDLE;
                    wait = 0;
                    mc.setScreen(new Menu());
                }
            }
            if (enabled) tick(mc);
        });
    }
 
    private void tick(MinecraftClient mc) {
        if (wait > 0) { wait--; return; }
        if (state == State.IDLE) {
            if (mc.currentScreen == null && isFull(mc)) {
                lastCount.clear();
                send(mc, "#stop");
                state = State.STOPPED;
                wait = 20;
            }
            return;
        }
        if (state == State.STOPPED) {
            if (mc.currentScreen == null) command(mc, "sklep", State.SHOP);
            return;
        }
        if (state == State.SOLD) {
            if (mc.currentScreen == null) command(mc, "kosz", State.TRASH);
            return;
        }
        if (++age > TIMEOUT) { retry(mc, "brak oczekiwanego okna"); return; }
        if (!(mc.currentScreen instanceof HandledScreen<?> screen)) return;
        String title = screen.getTitle().getString().toLowerCase(Locale.ROOT);
 
        if (state == State.SHOP && title.contains("sklepy")) {
            for (Slot s : screen.getScreenHandler().slots) {
                if (s.inventory != mc.player.getInventory() && s.getStack().isOf(Items.GOLD_INGOT)) {
                    click(mc, s, 0, SlotActionType.PICKUP);
                    state = State.SELL;
                    age = 0;
                    return;
                }
            }
        } else if (state == State.SELL && title.contains("walut")) {
            for (Slot s : screen.getScreenHandler().slots) {
                Item item = s.getStack().getItem();
                if (s.inventory != mc.player.getInventory() && ORES.contains(item)
                        && mc.player.getInventory().count(item) > 0
                        // klikaj dalej tylko, gdy poprzedni PPM coś sprzedał
                        && mc.player.getInventory().count(item) < lastCount.getOrDefault(item, Integer.MAX_VALUE)) {
                    lastCount.put(item, mc.player.getInventory().count(item));
                    click(mc, s, 1, SlotActionType.QUICK_MOVE); // shift + PPM = sprzedaż
                    wait = 12;
                    age = 0;
                    return;
                }
            }
            mc.player.closeHandledScreen();
            if (useTrash && hasTrash(mc)) {
                state = State.SOLD;
                age = 0;
                wait = 100; // 5 s po sprzedaży, dopiero potem /kosz
            } else {
                finish(mc);
            }
        } else if (state == State.TRASH && !title.contains("sklep")) {
            for (Slot s : screen.getScreenHandler().slots) {
                // główne eq, a z hotbara tylko bloki z JUNK
                if (s.inventory == mc.player.getInventory() && canDump(s.getIndex(), s.getStack())) {
                    click(mc, s, 0, SlotActionType.QUICK_MOVE);
                    age = 0;
                    wait = 2;
                    return;
                }
            }
            mc.player.closeHandledScreen();
            finish(mc);
        }
    }
 
    private boolean isTrash(ItemStack s) {
        if (s.isEmpty() || ORES.contains(s.getItem())) return false;
        if (s.isDamageable() || s.hasEnchantments()) return false; // narzędzia, broń, zbroja
        if (s.contains(DataComponentTypes.CUSTOM_NAME)) return false;
        var lore = s.get(DataComponentTypes.LORE);
        if (lore != null && !lore.lines().isEmpty()) return false;
        if (s.getItem() instanceof BlockItem b && b.getBlock() instanceof ShulkerBoxBlock) return false;
        return !keep.contains(Registries.ITEM.getId(s.getItem()).toString());
    }
 
    private boolean canDump(int index, ItemStack s) {
        return index < 36 && isTrash(s) && (index >= 9 || JUNK.contains(s.getItem()));
    }
 
    private boolean hasTrash(MinecraftClient mc) {
        for (int i = 0; i < 36; i++) {
            if (canDump(i, mc.player.getInventory().main.get(i))) return true;
        }
        return false;
    }
 
    private boolean isFull(MinecraftClient mc) {
        return mc.player.getInventory().main.stream().noneMatch(ItemStack::isEmpty);
    }
 
    private void command(MinecraftClient mc, String cmd, State next) {
        mc.player.networkHandler.sendChatCommand(cmd);
        state = next;
        age = 0;
        wait = DELAY;
    }
 
    private void click(MinecraftClient mc, Slot s, int button, SlotActionType type) {
        mc.interactionManager.clickSlot(mc.player.currentScreenHandler.syncId, s.id, button, type, mc.player);
        wait = DELAY;
    }
 
    private void finish(MinecraftClient mc) {
        state = State.IDLE;
        wait = 40;
        if (isFull(mc)) {
            retry(mc, "eq nadal pełne");
        } else if (!resumeCommand.isBlank()) {
            send(mc, resumeCommand);
        }
    }
 
    // "/..." idzie jako komenda, reszta (np. "#mine diamond_ore") jako wiadomość na czat
    private void send(MinecraftClient mc, String text) {
        if (text.startsWith("/")) mc.player.networkHandler.sendChatCommand(text.substring(1));
        else mc.player.networkHandler.sendChatMessage(text);
    }
 
    private void retry(MinecraftClient mc, String why) {
        if (mc.currentScreen instanceof HandledScreen<?>) mc.player.closeHandledScreen();
        state = State.IDLE;
        wait = 200; // 10 s przerwy
        say(mc, why + ", spróbuję ponownie za 10 s");
    }
 
    private void say(MinecraftClient mc, String msg) {
        mc.player.sendMessage(Text.literal("[AutoSklep] " + msg), false);
    }
 
    private void loadKeep() {
        Path file = FabricLoader.getInstance().getConfigDir().resolve("autosklep-zostaw.txt");
        try {
            if (!Files.exists(file)) {
                Files.write(file, List.of("minecraft:totem_of_undying", "minecraft:ender_pearl",
                        "minecraft:golden_apple", "minecraft:enchanted_golden_apple", "minecraft:ender_chest",
                        "minecraft:netherite_ingot", "minecraft:ancient_debris", "minecraft:emerald",
                        "minecraft:gold_ingot", "minecraft:iron_ingot", "minecraft:cooked_beef"));
            }
            Files.readAllLines(file).forEach(l -> keep.add(l.trim()));
        } catch (IOException e) {
            throw new RuntimeException(e);
        }
    }
 
    private class Menu extends Screen {
        Menu() {
            super(Text.literal("MEDUZA sell"));
        }
 
        @Override
        protected void init() {
            int x = width / 2 - 80, y = height / 2 - 30;
            TextFieldWidget field = new TextFieldWidget(textRenderer, x, y + 64, 160, 20, Text.literal("Komenda"));
            field.setMaxLength(200);
            field.setText(resumeCommand);
            field.setChangedListener(value -> {
                resumeCommand = value.trim();
                try {
                    Files.writeString(commandFile, resumeCommand);
                } catch (IOException e) {
                    say(client, "nie udało się zapisać komendy");
                }
            });
            addDrawableChild(field);
            addDrawableChild(ButtonWidget.builder(label("Auto sprzedaż", enabled), b -> {
                enabled = !enabled;
                state = State.IDLE;
                b.setMessage(label("Auto sprzedaż", enabled));
            }).dimensions(x, y, 160, 20).build());
            addDrawableChild(ButtonWidget.builder(label("Wyrzucanie do kosza", useTrash), b -> {
                useTrash = !useTrash;
                b.setMessage(label("Wyrzucanie do kosza", useTrash));
            }).dimensions(x, y + 26, 160, 20).build());
            addDrawableChild(ButtonWidget.builder(Text.literal("Zamknij"), b -> close())
                    .dimensions(x, y + 98, 160, 20).build());
        }
 
        private Text label(String name, boolean on) {
            return Text.literal(name + ": " + (on ? "ON" : "OFF"));
        }
 
        @Override
        public void renderBackground(DrawContext context, int mouseX, int mouseY, float delta) {
            int cx = width / 2, cy = height / 2;
            context.fill(cx - 95, cy - 60, cx + 95, cy + 95, 0xE0402030);
            context.fill(cx - 95, cy - 60, cx + 95, cy - 58, 0xFFFF9EC4);
        }
 
        @Override
        public void render(DrawContext context, int mouseX, int mouseY, float delta) {
            super.render(context, mouseX, mouseY, delta);
            context.drawCenteredTextWithShadow(textRenderer, title, width / 2, height / 2 - 49, 0xFFC0D8);
            context.drawCenteredTextWithShadow(textRenderer, "Komenda po sprzedaży:", width / 2, height / 2 + 22, 0xFFFFFF);
        }
 
        @Override
        public boolean shouldPause() {
            return false;
        }
    }
}
 
