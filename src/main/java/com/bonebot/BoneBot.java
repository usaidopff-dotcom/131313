package com.bonebot;

import com.mojang.blaze3d.platform.InputConstants;
import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.client.keymapping.v1.KeyMappingHelper;
import net.minecraft.client.KeyMapping;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.components.EditBox;
import net.minecraft.client.gui.screens.PauseScreen;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.gui.screens.inventory.AbstractSignEditScreen;
import net.minecraft.client.gui.screens.inventory.AnvilScreen;
import net.minecraft.client.gui.screens.inventory.ContainerScreen;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.Identifier;
import net.minecraft.world.inventory.AbstractContainerMenu;
import net.minecraft.world.inventory.ContainerInput;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.TooltipFlag;

import java.lang.reflect.Field;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * BoneBot (Minecraft 26.2): ON/OFF key (default R).
* Loop: /shop -> Mob Drops -> Bone -> Chest -> "Buy 36 stacks"
 *       -> /orders -> click Search -> type "bone" -> pick HIGHEST order between MIN_PRICE and MAX_PRICE
 *       -> Deliver Items (shift-click bones) -> close -> Confirm Delivery -> click Confirm -> repeat.
 * Stays ON when you press Escape (the pause menu is ignored).
 */
public class BoneBot implements ClientModInitializer {
	// ---- settings ----
	static final double MIN_PRICE = 120;     // lowest price per bone we accept
	static final double MAX_PRICE = 400;     // highest price per bone we accept
	static final String SEARCH_TEXT = "bone";
	static final int ACTION_DELAY = 1;       // ticks between GUI clicks (20 ticks = 1 sec) - lower = faster
	static final int SIGN_WAIT = 14;         // ticks to wait after typing in the sign, for the results menu to open
	static final int COMMAND_GAP = 6;        // ticks to wait for the menu to open after a command
	static final int RETRY_DELAY = 20;       // wait when no matching order is found
	// ------------------

	// matches "Item: 500Kx Bone" but NOT "Bone Block" / "Bone Meal"
	static final Pattern ITEM_BONE = Pattern.compile("Item:[^\\n]*\\bBone\\b(?!\\s*(?:Block|Meal))", Pattern.CASE_INSENSITIVE);
	static final Pattern PRICE = Pattern.compile("\\$\\s*([\\d.,]+)\\s*([kKmMbB]?)\\s*each");

	private KeyMapping toggleKey;
	private boolean enabled = false;
	private int delay = 0;
	private boolean stuckWithBones = false;
	private boolean searched = false;
	private int pageHops = 0;
	private int anvilStage = 0;
	private boolean warned = false;
	private int idleTicks = 0;

	@Override
	public void onInitializeClient() {
		KeyMapping.Category category = KeyMapping.Category.register(
			Identifier.fromNamespaceAndPath("bonebot", "main"));
		toggleKey = KeyMappingHelper.registerKeyMapping(new KeyMapping(
			"key.bonebot.toggle", InputConstants.Type.KEYSYM, InputConstants.KEY_R, category));
		ClientTickEvents.END_CLIENT_TICK.register(this::tick);
	}

	private void say(Minecraft c, String msg) {
		if (c.player != null) c.player.sendSystemMessage(Component.literal("[BoneBot] " + msg));
	}

	private void click(Minecraft c, AbstractContainerMenu h, int slot, ContainerInput type) {
		c.gameMode.handleContainerInput(h.containerId, slot, 0, type, c.player);
	}

	private void tick(Minecraft c) {
		while (toggleKey.consumeClick()) {
			enabled = !enabled;
			delay = 0; searched = false; pageHops = 0; anvilStage = 0;
			say(c, enabled ? "ON" : "OFF");
		}
		if (!enabled || c.player == null || c.gameMode == null) return;
		if (delay > 0) { delay--; return; }

		LocalPlayer p = c.player;
		Screen cur = c.gui.screen();

		if (cur instanceof ContainerScreen screen) {
			idleTicks = 0;
			String title = screen.getTitle().getString();
			AbstractContainerMenu h = screen.getMenu();
			int containerSize = h.slots.size() - 36; // minus player inventory (27 + 9)

			boolean buyScreen = title.contains("Buy stacks") || title.contains("Buying") || title.contains("Mob Drops");
			if (buyScreen && inventoryFull(p)) {
				stuckWithBones = true; p.closeContainer(); delay = ACTION_DELAY; return;
			}
			if (title.contains("Buy stacks")) {
				int s = findBiggestStackOption(h, containerSize); // "Buy 36 stacks"
				if (s >= 0) click(c, h, s, ContainerInput.PICKUP);
				delay = ACTION_DELAY * 2;
			} else if (title.contains("Buying")) {
				int s = findByItem(h, containerSize, Items.CHEST); // chest icon next to the bone
				if (s < 0) s = findByName(h, containerSize, "stack");
				if (s >= 0) click(c, h, s, ContainerInput.PICKUP);
				delay = ACTION_DELAY * 2;
			} else if (title.contains("Mob Drops")) {
				int s = findByItem(h, containerSize, Items.BONE);
				if (s >= 0) click(c, h, s, ContainerInput.PICKUP);
				delay = ACTION_DELAY * 2;
			} else if (title.contains("Deliver Items")) {
				int moved = 0;
				for (int i = containerSize; i < h.slots.size() && moved < 9; i++) {
					if (h.getSlot(i).getItem().is(Items.BONE)) {
						click(c, h, i, ContainerInput.QUICK_MOVE);
						moved++;
					}
				}
				if (moved == 0) { stuckWithBones = false; searched = false; p.closeContainer(); } // server then opens "Confirm Delivery"
				delay = ACTION_DELAY;
			} else if (title.contains("Confirm Delivery")) {
				int s = findByName(h, containerSize, "confirm");
				if (s >= 0) click(c, h, s, ContainerInput.PICKUP);
				delay = ACTION_DELAY * 2;
			} else if (title.contains("Orders")) {
				// step 1: press the Search button once, type "bone"
				if (!searched) {
					searched = true;
					int sr = findByName(h, containerSize, "search");
					if (sr >= 0) {
						click(c, h, sr, ContainerInput.PICKUP);
						delay = ACTION_DELAY * 3;
						return;
					}
				}
				// step 2: pick the highest-paying bone order between MIN_PRICE and MAX_PRICE
				int s = findGoodOrder(c, h, containerSize);
				if (s >= 0) {
					pageHops = 0;
					click(c, h, s, ContainerInput.PICKUP);
					delay = ACTION_DELAY * 2;
				} else {
					int nx = (pageHops < 3) ? findByName(h, containerSize, "next") : -1;
					if (nx >= 0) {
						pageHops++;
						click(c, h, nx, ContainerInput.PICKUP);
						delay = ACTION_DELAY * 4;
					} else {
						pageHops = 0;
						int rf = findByName(h, containerSize, "refresh");
						if (rf >= 0) {
							click(c, h, rf, ContainerInput.PICKUP);
							delay = RETRY_DELAY;
						} else {
							p.closeContainer();
							delay = RETRY_DELAY;
						}
					}
				}
			} else if (title.contains("Shop")) {
				int s = findByName(h, containerSize, "mob drops");
				if (s >= 0) click(c, h, s, ContainerInput.PICKUP);
				delay = ACTION_DELAY * 2;
			}
			return;
		}

		// the Search button may open a sign or an anvil: type "bone" and confirm
		if (cur instanceof AbstractSignEditScreen sign) { handleSign(c, sign); return; }
		if (cur instanceof AnvilScreen anvil) { handleAnvil(c, anvil); return; }

		// other screens (chat, inventory...) -> wait. Pause menu (Escape) is ignored: bot keeps running.
		if (cur != null && !(cur instanceof PauseScreen)) return;

		// no GUI open: decide what to do next
		// while a search is in progress, give the server time to open the results menu (do NOT restart with /orders)
		if (searched && idleTicks++ < 40) return;
		idleTicks = 0;
		if (inventoryFull(p) || (stuckWithBones && countBones(p) > 0)) {
			searched = false;
			p.connection.sendCommand("orders");
		} else {
			p.connection.sendCommand("shop");
		}
		delay = COMMAND_GAP;
	}

	private void handleSign(Minecraft c, AbstractSignEditScreen sign) {
		try {
			Field f = AbstractSignEditScreen.class.getDeclaredField("messages");
			f.setAccessible(true);
			String[] m = (String[]) f.get(sign);
			m[0] = SEARCH_TEXT;
			for (int i = 1; i < m.length; i++) m[i] = "";
		} catch (Throwable t) {
			if (!warned) { say(c, "Could not type in the sign: " + t); warned = true; }
		}
		sign.onClose();            // same as pressing "Done"
		idleTicks = 0;
		delay = SIGN_WAIT;
	}

	private void handleAnvil(Minecraft c, AnvilScreen anvil) {
		try {
			Field f = AnvilScreen.class.getDeclaredField("name");
			f.setAccessible(true);
			EditBox box = (EditBox) f.get(anvil);
			if (anvilStage == 0) {
				box.setValue(SEARCH_TEXT);
				anvilStage = 1;
				delay = ACTION_DELAY * 3;
				return;
			}
			anvilStage = 0;
			click(c, anvil.getMenu(), 2, ContainerInput.PICKUP); // result slot
			idleTicks = 0;
			delay = SIGN_WAIT;
		} catch (Throwable t) {
			if (!warned) { say(c, "Could not type in the anvil: " + t); warned = true; }
			c.player.closeContainer();
			delay = RETRY_DELAY;
		}
	}

	private boolean inventoryFull(LocalPlayer p) {
		return p.getInventory().getFreeSlot() == -1;
	}

	private int countBones(LocalPlayer p) {
		int n = 0;
		for (int i = 0; i < 36; i++) {
			ItemStack st = p.getInventory().getItem(i);
			if (st.is(Items.BONE)) n += st.getCount();
		}
		return n;
	}

	/** Finds the "Buy N stacks" slot with the largest N. */
	private int findBiggestStackOption(AbstractContainerMenu h, int size) {
		Pattern pt = Pattern.compile("(\\d+)\\s*stack", Pattern.CASE_INSENSITIVE);
		int best = -1, bestN = -1;
		for (int i = 0; i < size; i++) {
			ItemStack st = h.getSlot(i).getItem();
			if (st.isEmpty()) continue;
			Matcher m = pt.matcher(st.getHoverName().getString());
			if (m.find()) {
				int n = Integer.parseInt(m.group(1));
				if (n > bestN) { bestN = n; best = i; }
			}
		}
		return best;
	}

	private int findByItem(AbstractContainerMenu h, int size, Item item) {
		for (int i = 0; i < size; i++) if (h.getSlot(i).getItem().is(item)) return i;
		return -1;
	}

	private int findByName(AbstractContainerMenu h, int size, String needle) {
		for (int i = 0; i < size; i++) {
			ItemStack st = h.getSlot(i).getItem();
			if (!st.isEmpty() && st.getHoverName().getString().toLowerCase().contains(needle)) return i;
		}
		return -1;
	}

	/** Highest-paying real Bone order (ignores Bone Block / Bone Meal) with MIN_PRICE <= price <= MAX_PRICE. */
	private int findGoodOrder(Minecraft c, AbstractContainerMenu h, int size) {
		int best = -1; double bestPrice = -1;
		for (int i = 0; i < size; i++) {
			ItemStack st = h.getSlot(i).getItem();
			if (st.isEmpty() || !st.is(Items.BONE)) continue; // icon must be a real bone
			StringBuilder sb = new StringBuilder();
			for (Component t : st.getTooltipLines(Item.TooltipContext.EMPTY, c.player, TooltipFlag.NORMAL))
				sb.append(t.getString()).append('\n');
			String all = sb.toString();
			if (!ITEM_BONE.matcher(all).find()) continue;
			Matcher m = PRICE.matcher(all);
			if (!m.find()) continue;
			double v;
			try { v = Double.parseDouble(m.group(1).replace(",", "")); } catch (Exception e) { continue; }
			switch (m.group(2).toLowerCase()) {
				case "k" -> v *= 1e3; case "m" -> v *= 1e6; case "b" -> v *= 1e9; default -> {}
			}
			if (v >= MIN_PRICE && v <= MAX_PRICE && v > bestPrice) { bestPrice = v; best = i; }
		}
		return best;
	}
}
