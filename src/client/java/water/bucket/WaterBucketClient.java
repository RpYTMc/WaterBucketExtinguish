package water.bucket;

import com.mojang.blaze3d.platform.InputConstants;
import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.command.v2.ClientCommandRegistrationCallback;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientLifecycleEvents;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.client.keymapping.v1.KeyMappingHelper;
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayConnectionEvents;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.ChatFormatting;
import net.minecraft.client.KeyMapping;
import net.minecraft.client.Minecraft;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.Identifier;
import net.minecraft.sounds.SoundEvent;
import net.minecraft.sounds.SoundEvents;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.effect.MobEffects;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.Level;
import org.lwjgl.glfw.GLFW;

import water.bucket.command.WaterBucketCommand;
import water.bucket.config.ModConfig;
import water.bucket.config.ModConfigScreen;
import water.bucket.hud.HudRenderer;
import water.bucket.logic.ExtinguishRules;
import water.bucket.logic.Mode;
import water.bucket.stats.StatsManager;
import water.bucket.util.HotbarUtils;

public class WaterBucketClient implements ClientModInitializer {

	private static final KeyMapping.Category WATERBUCKET_CATEGORY =
			KeyMapping.Category.register(Identifier.fromNamespaceAndPath("waterbucket", "general"));

	/**
	 * Fire mode picks the water back up as soon as the server reports the fire out. When
	 * that report doesn't come (standing in fire or lava, a slow connection), the water is
	 * picked up anyway once BOTH limits below are reached, so the player is never left
	 * holding an empty bucket with the water on the ground.
	 *
	 * The server only puts the fire out in one of its own ticks, with the water there.
	 * Client ticks can't tell whether that happened: after a stutter the client runs the
	 * ticks it missed back to back, in no time at all and without reading anything from
	 * the server in between. So the limit is real time. 250 ms is five server ticks, and
	 * the pickup travels as long as the placement did: the game, the server or the
	 * connection has to hang for a quarter of a second before the water can be gone
	 * without a server tick having used it. In a singleplayer world the report takes
	 * 2 to 4 ticks (100 to 200 ms), so there the limit is normally not reached.
	 *
	 * The tick minimum is for a game that is made to run slower than real time (a lowered
	 * tick rate): there 250 ms can pass with hardly a tick in it.
	 */
	private static final long PICKUP_LIMIT_NANOS = 250_000_000L;
	private static final int PICKUP_LIMIT_MIN_TICKS = 3;
	/** Minimum ticks between two "can't use" hints so key spam doesn't spam the action bar. */
	private static final int FAIL_HINT_COOLDOWN_TICKS = 12;
	/** Stats are flushed to disk at most this often (200 ticks = 10 s). */
	private static final int STATS_FLUSH_INTERVAL_TICKS = 200;

	private static KeyMapping panicKey;
	private static KeyMapping configKey;

	// Fire mode is a two-step sequence: place now, pick the water back up on a later tick.
	private boolean pickupPending = false;
	private boolean placedThisTick = false;
	private int ticksSincePlaced = 0;
	private long placedAtNanos = 0L;
	private int pendingBucketSlot = -1;
	private LocalPlayer pendingPlayer = null;
	private boolean serverFireSeen = false;
	private int previousSlot = -1;

	private int failHintCooldown = 0;
	private int statsFlushTimer = 0;

	@Override
	public void onInitializeClient() {

		StatsManager.load();

		// Flush unsaved stats when the game closes or the player leaves a world/server,
		// and never carry a half-finished fire sequence into the next world.
		ClientLifecycleEvents.CLIENT_STOPPING.register(client -> StatsManager.saveIfDirty());
		ClientPlayConnectionEvents.DISCONNECT.register((handler, client) -> {
			resetSequence();
			StatsManager.saveIfDirty();
		});

		HudRenderer.register();

		ClientCommandRegistrationCallback.EVENT.register(
				(dispatcher, registryAccess) -> WaterBucketCommand.register(dispatcher));

		configKey = KeyMappingHelper.registerKeyMapping(new KeyMapping(
				"key.waterbucket.config",
				InputConstants.Type.KEYSYM,
				GLFW.GLFW_KEY_F9,
				WATERBUCKET_CATEGORY));

		panicKey = KeyMappingHelper.registerKeyMapping(new KeyMapping(
				"key.waterbucket.activate",
				InputConstants.Type.KEYSYM,
				GLFW.GLFW_KEY_RIGHT_BRACKET,
				WATERBUCKET_CATEGORY));

		ClientTickEvents.END_CLIENT_TICK.register(this::onClientTick);
	}

	private void onClientTick(Minecraft client) {

		if (client.player == null || client.gameMode == null || client.level == null) {
			return;
		}

		if (++statsFlushTimer >= STATS_FLUSH_INTERVAL_TICKS) {
			statsFlushTimer = 0;
			StatsManager.saveIfDirty();
		}

		if (failHintCooldown > 0) failHintCooldown--;

		while (configKey.consumeClick()) {
			openSettings(client);
		}

		while (panicKey.consumeClick()) {
			if (pickupPending) continue; // still finishing the previous fire sequence
			activate(client);
		}

		tickPendingPickup(client);
	}

	private void activate(Minecraft client) {

		Mode mode = ExtinguishRules.resolveMode(client);

		if (mode == Mode.NONE) {
			explainFailure(client);
			return;
		}

		int bucketSlot = HotbarUtils.findBucketSlotFor(client.player, mode);
		if (bucketSlot == -1) return; // resolveMode already guarantees a bucket; purely defensive

		previousSlot = client.player.getInventory().getSelectedSlot();
		selectSlot(client, bucketSlot);

		UseResult result = useHeldItem(client);

		switch (mode) {

			case COBWEB -> {
				if (result.placedWater()) {
					StatsManager.incrementWeb();
					StatsManager.incrementActivation();
					playFeedbackSound(client, SoundEvents.NOTE_BLOCK_HAT.value(), 0.7f, 1.2f);
				} else if (result.pickedUpWater()) {
					StatsManager.incrementPickup();
					StatsManager.incrementActivation();
					playFeedbackSound(client, SoundEvents.NOTE_BLOCK_HAT.value(), 0.7f, 1.2f);
				}
				restoreSlot(client);
			}

			case FIRE -> {
				if (result.placedWater()) {
					StatsManager.incrementFire();
					StatsManager.incrementActivation();
					playFeedbackSound(client, SoundEvents.NOTE_BLOCK_HAT.value(), 0.7f, 1.2f);
					sendActionBar(client, "Poof");

					// Keep the bucket selected; the pickup follows on a later tick.
					pickupPending = true;
					placedThisTick = true;
					ticksSincePlaced = 0;
					placedAtNanos = System.nanoTime();
					pendingBucketSlot = bucketSlot;
					pendingPlayer = client.player;
					serverFireSeen = serverSaysBurning(client.player);
				} else {
					// Nothing was placed (blocked spot, water already there, ...):
					// don't leave the player holding the bucket instead of their weapon.
					restoreSlot(client);
				}
			}

			case PICKUP -> {
				if (result.pickedUpWater()) {
					StatsManager.incrementPickup();
					StatsManager.incrementActivation();
				}
				restoreSlot(client);
			}

			case NONE -> restoreSlot(client);
		}
	}

	private void tickPendingPickup(Minecraft client) {

		if (!pickupPending) return;

		// Never in the tick the water was placed in: the server can't have used it yet.
		if (placedThisTick) {
			placedThisTick = false;
			return;
		}

		// A paused singleplayer world stands still on both sides; the wait starts over when it goes on.
		if (client.isPaused()) {
			ticksSincePlaced = 0;
			placedAtNanos = System.nanoTime();
			return;
		}

		LocalPlayer player = client.player;

		// Died, respawned or changed world: the water is no longer ours to fetch.
		if (player != pendingPlayer || !player.isAlive()) {
			resetSequence();
			return;
		}

		// The player picked another slot by hand: that choice stands, and what is held now is not to be used.
		if (player.getInventory().getSelectedSlot() != pendingBucketSlot) {
			resetSequence();
			return;
		}

		// The empty bucket is gone (the server refused the placement and gave the water back,
		// or the bucket was moved or dropped): a right-click now would use something else.
		if (!player.getMainHandItem().is(Items.BUCKET)) {
			restoreSlot(client);
			resetSequence();
			return;
		}

		ticksSincePlaced++;

		// "Out" only counts as the server's word once the server has been seen to say "burning".
		if (serverSaysBurning(player)) serverFireSeen = true;
		boolean fireOut = serverFireSeen && !player.isOnFire();
		boolean limitReached = ticksSincePlaced >= PICKUP_LIMIT_MIN_TICKS
				&& System.nanoTime() - placedAtNanos >= PICKUP_LIMIT_NANOS;
		if (!fireOut && !limitReached) return;

		UseResult result = useHeldItem(client);

		if (result.pickedUpWater()) {
			playFeedbackSound(client, SoundEvents.NOTE_BLOCK_HAT.value(), 0.6f, 1.0f);
		}

		restoreSlot(client);
		resetSequence();
	}

	/**
	 * On the client isOnFire() is true for two reasons. One is a flag the server sends
	 * and the client never changes itself. The other is the client's own fire timer: it
	 * is reset every tick and only runs again while the player touches fire or lava,
	 * which is the client's guess. With the timer at rest the answer is the server's.
	 */
	private static boolean serverSaysBurning(LocalPlayer player) {
		return player.getRemainingFireTicks() <= 0 && player.isOnFire();
	}

	private void resetSequence() {
		pickupPending = false;
		placedThisTick = false;
		ticksSincePlaced = 0;
		placedAtNanos = 0L;
		pendingBucketSlot = -1;
		pendingPlayer = null;
		serverFireSeen = false;
		previousSlot = -1;
	}

	/**
	 * The settings screen is built with Cloth Config, which is optional. Without it the
	 * key says where the settings are instead. ModConfigScreen is the only class that
	 * uses Cloth Config, and it is only reached when Cloth Config is loaded.
	 */
	private static void openSettings(Minecraft client) {
		if (FabricLoader.getInstance().isModLoaded("cloth-config")) {
			client.gui.setScreen(ModConfigScreen.create(client.gui.screen()));
		} else {
			client.player.sendSystemMessage(Component.literal("Install Cloth Config to open the settings screen, or use /waterbucket config.")
					.withStyle(ChatFormatting.YELLOW));
		}
	}

	// ------------------------------------------------------------------
	// Interaction helpers
	// ------------------------------------------------------------------

	/**
	 * Switches the held hotbar slot exactly like a vanilla scroll does: only the
	 * client-side selection changes here.
	 *
	 * The game sends the set-carried-item packet itself right before the next
	 * interaction ({@code MultiPlayerGameMode#useItem} calls
	 * {@code ensureHasSentCarriedItem}) and again on the next client tick for the restore,
	 * so the server sees the same packet sequence a normal player produces.
	 *
	 * Do NOT send {@code ServerboundSetCarriedItemPacket} manually here: together with
	 * the vanilla sync that yields two identical slot packets in a row, which
	 * anti-cheats (Grim, Frequency, ...) flag as impossible for a vanilla client.
	 */
	private static void selectSlot(Minecraft client, int slot) {
		if (slot < 0 || slot > 8) return;
		if (client.player.getInventory().getSelectedSlot() == slot) return;
		client.player.getInventory().setSelectedSlot(slot);
	}

	private void restoreSlot(Minecraft client) {
		if (previousSlot != -1) {
			selectSlot(client, previousSlot);
			previousSlot = -1;
		}
	}

	/** One right-click with the held item, through the vanilla interaction manager. */
	private static UseResult useHeldItem(Minecraft client) {
		Item before = client.player.getMainHandItem().getItem();
		client.gameMode.useItem(client.player, InteractionHand.MAIN_HAND);
		Item after = client.player.getMainHandItem().getItem();
		return new UseResult(before, after);
	}

	private record UseResult(Item before, Item after) {
		boolean placedWater() {
			return before == Items.WATER_BUCKET && after == Items.BUCKET;
		}

		boolean pickedUpWater() {
			return before == Items.BUCKET && after == Items.WATER_BUCKET;
		}
	}

	// ------------------------------------------------------------------
	// Feedback
	// ------------------------------------------------------------------

	private void explainFailure(Minecraft client) {

		if (failHintCooldown > 0) return;
		failHintCooldown = FAIL_HINT_COOLDOWN_TICKS;

		var player = client.player;
		String reason;

		if (ModConfig.INSTANCE.disableInNether && client.level.dimension() == Level.NETHER) {
			reason = "Disabled in Nether";
		} else if (HotbarUtils.findBucketSlot(player) == -1) {
			reason = "No bucket in hotbar";
		} else if (!player.isOnFire()) {
			reason = "Not on fire";
		} else if (player.hasEffect(MobEffects.FIRE_RESISTANCE)) {
			reason = "Fire Resistance active";
		} else if (!player.onGround()) {
			reason = "Must be on ground";
		} else if (player.getXRot() < ModConfig.INSTANCE.pitchThreshold) {
			reason = "Look down to place water";
		} else {
			reason = "Can't use WaterBucket";
		}

		playFeedbackSound(client, SoundEvents.UI_BUTTON_CLICK.value(), 0.45f, 0.8f);
		sendActionBar(client, reason);
	}

	private static void playFeedbackSound(Minecraft client, SoundEvent sound, float volume, float pitch) {
		if (!ModConfig.INSTANCE.enableSound) return;
		client.player.playSound(sound, volume, pitch);
	}

	private static void sendActionBar(Minecraft client, String message) {
		if (!ModConfig.INSTANCE.enableActionBar) return;
		client.player.sendOverlayMessage(Component.literal(message).withStyle(ChatFormatting.GRAY, ChatFormatting.ITALIC));
	}
}
