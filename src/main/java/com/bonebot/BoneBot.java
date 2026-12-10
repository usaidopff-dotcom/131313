package com.bonebot;

import com.mojang.blaze3d.platform.InputConstants;
import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.client.keymapping.v1.KeyMappingHelper;
import net.minecraft.client.KeyMapping;
import net.minecraft.client.Minecraft;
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

import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * BoneBot (Minecraft 26.2): ON/OFF key (default R).
 * Loop: /shop -> Mob Drops -> buy Bone until inventory full -> /orders -> pick order with price >= MIN_PRICE
 *       -> Deliver Items (shift-click bones) -> close -> Confirm Delivery -> click Confirm -> repeat.
 */
public class BoneBot implements ClientModInitializer {
	// ---- settings ----
	static final double MIN_PRICE = 150;     // only orders paying >= this per bone
	static final int ACTION_DELAY = 4;       // ticks between actions (20 ticks = 1 sec)
	static final int RETRY_DELAY = 100;      // wait when no matching order is found
	static final int BUYS_PER_ACTION = 2;    // bone-buy clicks per action
	// ------------------

	// matches "Item: 500Kx Bone" but NOT "Bone Block" / "Bone Meal"
	static final Pattern ITEM_BONE = Pattern.compile("Item:[^\\n]*\\bBone\\b(?!\\s*(?:Block|Meal))", Pattern.CASE_INSENSITIVE);
	static final Pattern PRICE = Pattern.compile("\\$\\s*([\\d.,]+)\\s*([kKmMbB]?)\\s*each");

	private KeyMapping toggleKey;
	private boolean enabled = false;
	private int delay = 0;
	private int noScreenTicks = 0;
	private boolean stuckWithBones = false;
	private int pageHops = 0;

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

	private void tick(Minecraft c) {
		while (toggleKey.consumeClick()) {
			enabled = !enabled;
			delay = 0;
			say(c, enabled ? "ON" : "OFF");
		}
		if (!enabled || c.player == null || c.gameMode == null) return;
		if (delay > 0) { delay--; return; }

		LocalPlayer p = c.player;

		if (c.gui.screen() instanceof ContainerScreen screen) {
			noScreenTicks = 0;
			String title = screen.getTitle().getString();
			AbstractContainerMenu h = screen.getMenu();
			int containerSize = h.slots.size() - 36; // minus player inventory (27 + 9)

			boolean buyScreen = title.contains("Buy stacks") || title.contains("Buying") || title.contains("Mob Drops");
			if (buyScreen && inventoryFull(p)) {
				stuckWithBones = true; p.closeContainer(); delay = ACTION_DELAY; return;
			}
			if (title.contains("Buy stacks")) {
				// pick the biggest "Buy N stacks" option (video: "Buy 36 stacks")
				int s = findBiggestStackOption(h, containerSize);
				if (s >= 0) c.gameMode.handleContainerInput(h.containerId, s, 0, ContainerInput.PICKUP, p);
				delay = ACTION_DELAY * 2;
			} else if (title.contains("Buying")) {
				// the chest icon next to the bone opens the "Buy stacks" menu
				int s = findByItem(h, containerSize, Items.CHEST);
				if (s < 0) s = findByName(h, containerSize, "stack");
				if (s >= 0) c.gameMode.handleContainerInput(h.containerId, s, 0, ContainerInput.PICKUP, p);
				delay = ACTION_DELAY * 2;
			} else if (title.contains("Mob Drops")) {
				int s = findByItem(h, containerSize, Items.BONE);
				if (s >= 0) c.gameMode.handleContainerInput(h.containerId, s, 0, ContainerInput.PICKUP, p);
				delay = ACTION_DELAY * 2;
			} else if (title.contains("Deliver Items")) {
				int moved = 0;
				for (int i = containerSize; i < h.slots.size() && moved < 3; i++) {
					if (h.getSlot(i).getItem().is(Items.BONE)) {
						c.gameMode.handleContainerInput(h.containerId, i, 0, ContainerInput.QUICK_MOVE, p);
						moved++;
					}
				}
				if (moved == 0) { stuckWithBones = false; p.closeContainer(); } // server then opens "Confirm Delivery"
				delay = ACTION_DELAY;
			} else if (title.contains("Confirm Delivery")) {
				int s = findByName(h, containerSize, "confirm");
				if (s >= 0) c.gameMode.handleContainerInput(h.containerId, s, 0, ContainerInput.PICKUP, p);
				delay = ACTION_DELAY * 2;
			} else if (title.contains("Orders")) {
				int s = findGoodOrder(c, h, containerSize);
				if (s >= 0) {
					pageHops = 0;
					c.gameMode.handleContainerInput(h.containerId, s, 0, ContainerInput.PICKUP, p);
					delay = ACTION_DELAY * 2;
				} else {
					int nx = (pageHops < 3) ? findByName(h, containerSize, "next") : -1;
					if (nx >= 0) {
						pageHops++;
						c.gameMode.handleContainerInput(h.containerId, nx, 0, ContainerInput.PICKUP, p);
						delay = ACTION_DELAY * 3;
					} else {
						pageHops = 0;
						int rf = findByName(h, containerSize, "refresh");
						if (rf >= 0) {
							c.gameMode.handleContainerInput(h.containerId, rf, 0, ContainerInput.PICKUP, p);
							delay = RETRY_DELAY / 2;
						} else {
							p.closeContainer();
							delay = RETRY_DELAY;
						}
					}
				}
			} else if (title.contains("Shop")) {
				int s = findByName(h, containerSize, "mob drops");
				if (s >= 0) c.gameMode.handleContainerInput(h.containerId, s, 0, ContainerInput.PICKUP, p);
				delay = ACTION_DELAY * 2;
			}
			return;
		}

		// no GUI open: decide what to do next
		if (c.gui.screen() != null) return;
		if (++noScreenTicks < ACTION_DELAY) return;
		noScreenTicks = 0;
		if (inventoryFull(p) || (stuckWithBones && countBones(p) > 0)) {
			p.connection.sendCommand("orders bone");
		} else {
			p.connection.sendCommand("shop");
		}
		delay = ACTION_DELAY * 3;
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

	/** Finds the best order (highest price) that is >= MIN_PRICE and is for Bone. */
	private int findGoodOrder(Minecraft c, AbstractContainerMenu h, int size) {
		int best = -1; double bestPrice = -1;
		for (int i = 0; i < size; i++) {
			ItemStack st = h.getSlot(i).getItem();
			if (st.isEmpty() || !st.is(Items.BONE)) continue; // icon must be a real bone (not Bone Block)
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
			if (v >= MIN_PRICE && v > bestPrice) { bestPrice = v; best = i; }
		}
		return best;
	}
}
