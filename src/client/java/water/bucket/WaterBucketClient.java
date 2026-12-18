package water.bucket;

import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.command.v2.ClientCommandRegistrationCallback;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientLifecycleEvents;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.client.keybinding.v1.KeyBindingHelper;
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayConnectionEvents;
import net.fabricmc.loader.api.FabricLoader;

import net.minecraft.client.MinecraftClient;
import net.minecraft.client.network.ClientPlayerEntity;
import net.minecraft.client.option.KeyBinding;
import net.minecraft.client.util.InputUtil;
import net.minecraft.entity.effect.StatusEffects;
import net.minecraft.item.Item;
import net.minecraft.item.Items;
import net.minecraft.sound.SoundEvent;
import net.minecraft.sound.SoundEvents;
import net.minecraft.text.Text;
import net.minecraft.util.Formatting;
import net.minecraft.util.Hand;
import net.minecraft.util.Identifier;
import net.minecraft.world.World;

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

	private static final KeyBinding.Category WATERBUCKET_CATEGORY =
			KeyBinding.Category.create(Identifier.of("waterbucket", "general"));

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

	private static KeyBinding panicKey;
	private static KeyBinding configKey;

	// Fire mode is a two-step sequence: place now, pick the water back up on a later tick.
	private boolean pickupPending = false;
	private boolean placedThisTick = false;
	private int ticksSincePlaced = 0;
	private long placedAtNanos = 0L;
	private int pendingBucketSlot = -1;
	private ClientPlayerEntity pendingPlayer = null;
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

		configKey = KeyBindingHelper.registerKeyBinding(new KeyBinding(
				"key.waterbucket.config",
				InputUtil.Type.KEYSYM,
				GLFW.GLFW_KEY_F9,
				WATERBUCKET_CATEGORY));

		panicKey = KeyBindingHelper.registerKeyBinding(new KeyBinding(
				"key.waterbucket.activate",
				InputUtil.Type.KEYSYM,
				GLFW.GLFW_KEY_RIGHT_BRACKET,
				WATERBUCKET_CATEGORY));

		ClientTickEvents.END_CLIENT_TICK.register(this::onClientTick);
	}

	private void onClientTick(MinecraftClient client) {

		if (client.player == null || client.interactionManager == null || client.world == null) {
			return;
		}

		if (++statsFlushTimer >= STATS_FLUSH_INTERVAL_TICKS) {
			statsFlushTimer = 0;
			StatsManager.saveIfDirty();
		}

		if (failHintCooldown > 0) failHintCooldown--;

		while (configKey.wasPressed()) {
			openSettings(client);
		}

		while (panicKey.wasPressed()) {
			if (pickupPending) continue; // still finishing the previous fire sequence
			activate(client);
		}

		tickPendingPickup(client);
	}

	private void activate(MinecraftClient client) {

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
					playFeedbackSound(client, SoundEvents.BLOCK_NOTE_BLOCK_HAT.value(), 0.7f, 1.2f);
				} else if (result.pickedUpWater()) {
					StatsManager.incrementPickup();
					StatsManager.incrementActivation();
					playFeedbackSound(client, SoundEvents.BLOCK_NOTE_BLOCK_HAT.value(), 0.7f, 1.2f);
				}
				restoreSlot(client);
			}

			case FIRE -> {
				if (result.placedWater()) {
					StatsManager.incrementFire();
					StatsManager.incrementActivation();
					playFeedbackSound(client, SoundEvents.BLOCK_NOTE_BLOCK_HAT.value(), 0.7f, 1.2f);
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

	private void tickPendingPickup(MinecraftClient client) {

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

		ClientPlayerEntity player = client.player;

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
		if (!player.getMainHandStack().isOf(Items.BUCKET)) {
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
			playFeedbackSound(client, SoundEvents.BLOCK_NOTE_BLOCK_HAT.value(), 0.6f, 1.0f);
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
	private static boolean serverSaysBurning(ClientPlayerEntity player) {
		return player.getFireTicks() <= 0 && player.isOnFire();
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
	private static void openSettings(MinecraftClient client) {
		if (FabricLoader.getInstance().isModLoaded("cloth-config")) {
			client.setScreen(ModConfigScreen.create(client.currentScreen));
		} else {
			client.player.sendMessage(Text.literal("Install Cloth Config to open the settings screen, or use /waterbucket config.")
					.formatted(Formatting.YELLOW), false);
		}
	}

	// ------------------------------------------------------------------
	// Interaction helpers
	// ------------------------------------------------------------------

	/**
	 * Switches the held hotbar slot exactly like a vanilla scroll does: only the
	 * client-side selection changes here.
	 *
	 * The game sends the UpdateSelectedSlot packet itself right before the next
	 * interaction ({@code ClientPlayerInteractionManager#interactItem} calls
	 * {@code syncSelectedSlot}) and again on the next client tick for the restore,
	 * so the server sees the same packet sequence a normal player produces.
	 *
	 * Do NOT send {@code UpdateSelectedSlotC2SPacket} manually here: together with
	 * the vanilla sync that yields two identical slot packets in a row, which
	 * anti-cheats (Grim, Frequency, ...) flag as impossible for a vanilla client.
	 */
	private static void selectSlot(MinecraftClient client, int slot) {
		if (slot < 0 || slot > 8) return;
		if (client.player.getInventory().getSelectedSlot() == slot) return;
		client.player.getInventory().setSelectedSlot(slot);
	}

	private void restoreSlot(MinecraftClient client) {
		if (previousSlot != -1) {
			selectSlot(client, previousSlot);
			previousSlot = -1;
		}
	}

	/** One right-click with the held item, through the vanilla interaction manager. */
	private static UseResult useHeldItem(MinecraftClient client) {
		Item before = client.player.getMainHandStack().getItem();
		client.interactionManager.interactItem(client.player, Hand.MAIN_HAND);
		Item after = client.player.getMainHandStack().getItem();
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

	private void explainFailure(MinecraftClient client) {

		if (failHintCooldown > 0) return;
		failHintCooldown = FAIL_HINT_COOLDOWN_TICKS;

		var player = client.player;
		String reason;

		if (ModConfig.INSTANCE.disableInNether && client.world.getRegistryKey() == World.NETHER) {
			reason = "Disabled in Nether";
		} else if (HotbarUtils.findBucketSlot(player) == -1) {
			reason = "No bucket in hotbar";
		} else if (!player.isOnFire()) {
			reason = "Not on fire";
		} else if (player.hasStatusEffect(StatusEffects.FIRE_RESISTANCE)) {
			reason = "Fire Resistance active";
		} else if (!player.isOnGround()) {
			reason = "Must be on ground";
		} else if (player.getPitch() < ModConfig.INSTANCE.pitchThreshold) {
			reason = "Look down to place water";
		} else {
			reason = "Can't use WaterBucket";
		}

		playFeedbackSound(client, SoundEvents.UI_BUTTON_CLICK.value(), 0.45f, 0.8f);
		sendActionBar(client, reason);
	}

	private static void playFeedbackSound(MinecraftClient client, SoundEvent sound, float volume, float pitch) {
		if (!ModConfig.INSTANCE.enableSound) return;
		client.player.playSound(sound, volume, pitch);
	}

	private static void sendActionBar(MinecraftClient client, String message) {
		if (!ModConfig.INSTANCE.enableActionBar) return;
		client.player.sendMessage(Text.literal(message).formatted(Formatting.GRAY, Formatting.ITALIC), true);
	}
}
