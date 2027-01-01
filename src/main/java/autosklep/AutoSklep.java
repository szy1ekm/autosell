package autosklep;

import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.client.keybinding.v1.KeyBindingHelper;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.block.ShulkerBoxBlock;
import net.minecraft.client.MinecraftClient;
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

    private enum State { IDLE, SHOP, SELL, TRASH }

    private State state = State.IDLE;
    private boolean enabled;
    private int wait, age;
    private final Set<Item> soldTried = new HashSet<>();
    private final Set<String> keep = new HashSet<>();

    @Override
    public void onInitializeClient() {
        loadKeep();
        KeyBinding key = KeyBindingHelper.registerKeyBinding(new KeyBinding(
                "AutoSklep ON/OFF", InputUtil.Type.KEYSYM, GLFW.GLFW_KEY_K, "AutoSklep"));
        ClientTickEvents.END_CLIENT_TICK.register(mc -> {
            if (mc.player == null) { enabled = false; state = State.IDLE; return; }
            while (key.wasPressed()) {
                enabled = !enabled;
                state = State.IDLE;
                wait = 0;
                say(mc, enabled ? "włączony" : "wyłączony");
            }
            if (enabled) tick(mc);
        });
    }

    private void tick(MinecraftClient mc) {
        if (wait > 0) { wait--; return; }
        if (state == State.IDLE) {
            if (mc.currentScreen == null && isFull(mc)) {
                soldTried.clear();
                command(mc, "sklep", State.SHOP);
            }
            return;
        }
        if (++age > TIMEOUT) { stop(mc, "brak oczekiwanego okna, wyłączam"); return; }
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
                        && !soldTried.contains(item) && mc.player.getInventory().count(item) > 0) {
                    soldTried.add(item);
                    click(mc, s, 1, SlotActionType.PICKUP); // tylko PPM = sprzedaż
                    age = 0;
                    return;
                }
            }
            mc.player.closeHandledScreen();
            if (mc.player.getInventory().main.subList(9, 36).stream().anyMatch(this::isTrash)) {
                command(mc, "kosz", State.TRASH);
            } else {
                finish(mc);
            }
        } else if (state == State.TRASH && !title.contains("sklep")) {
            for (Slot s : screen.getScreenHandler().slots) {
                // tylko główne eq (bez hotbara, zbroi i drugiej ręki)
                if (s.inventory == mc.player.getInventory() && s.getIndex() >= 9 && s.getIndex() < 36
                        && isTrash(s.getStack())) {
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
        if (isFull(mc)) stop(mc, "eq nadal pełne, wyłączam");
    }

    private void stop(MinecraftClient mc, String why) {
        enabled = false;
        state = State.IDLE;
        say(mc, why);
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
}
