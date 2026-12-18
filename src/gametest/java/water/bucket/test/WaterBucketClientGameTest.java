package water.bucket.test;

import com.mojang.brigadier.exceptions.CommandSyntaxException;
import com.terraformersmc.modmenu.api.ModMenuApi;

import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.command.v2.ClientCommandManager;
import net.fabricmc.fabric.api.client.command.v2.FabricClientCommandSource;
import net.fabricmc.fabric.api.client.keybinding.v1.KeyBindingHelper;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents;
import net.fabricmc.loader.api.FabricLoader;

import net.minecraft.block.Blocks;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.option.GameOptions;
import net.minecraft.client.option.KeyBinding;
import net.minecraft.client.util.InputUtil;
import net.minecraft.command.argument.EntityAnchorArgumentType;
import net.minecraft.item.Item;
import net.minecraft.item.ItemStack;
import net.minecraft.item.Items;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.network.ServerPlayerEntity;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Vec3d;

import org.lwjgl.glfw.GLFW;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import water.bucket.config.ModConfig;
import water.bucket.stats.StatsManager;
import water.bucket.util.HotbarUtils;

import java.util.Arrays;
import java.util.List;
import java.util.Map;

/**
 * Plays the mod in a real singleplayer world: the panic key is pressed through the
 * normal keyboard handling, the world is changed on the integrated server, and
 * every result is checked on both sides. Same cases as the test on the 1.21.11 and
 * 26.x branches. Fabric API has no client game test module for 1.21.1, so
 * {@link ClientTestDriver} starts the test and drives the game instead.
 *
 * <ol>
 *   <li>Fire: on fire, looking down, water bucket in slot 4, sword held. One press
 *       must place the water, pick it back up and give the sword back, on the client
 *       and on the server. The water may only be picked up once the server has reported
 *       the fire out, or after the time limit.</li>
 *   <li>Fire after a stutter: the client runs several ticks back to back while the
 *       server gets none. The water must still be there afterwards and the fire must
 *       go out.</li>
 *   <li>Fire that stays on: the server keeps reporting the player burning. The water
 *       must stay down at first and be picked up anyway when the time limit is over.</li>
 *   <li>Refill: a water source in front, an empty bucket in slot 3 and a water bucket
 *       in slot 4. The press must use the empty bucket, not the full one.</li>
 *   <li>Cobweb: standing in a cobweb with a water bucket, the press places water.</li>
 *   <li>Client commands, the HUD and the settings: with Cloth Config the Mod Menu
 *       button and the settings key open the config screen, without it neither opens
 *       a screen.</li>
 *   <li>Bucket status shown by the HUD: water bucket in the hotbar, only an empty one
 *       there, a bucket only in the main inventory, and no bucket.</li>
 * </ol>
 */
public final class WaterBucketClientGameTest implements ClientModInitializer {

	private static final Logger LOGGER = LoggerFactory.getLogger("waterbucket-test");

	private static final int SWORD_SLOT = 0;
	private static final int EMPTY_SLOT = 3;
	private static final int WATER_SLOT = 4;
	/** A main-inventory slot, outside the hotbar. */
	private static final int INVENTORY_SLOT = 20;

	/** The mod's own limits for fire mode (WaterBucketClient): real time and client ticks. */
	private static final long PICKUP_LIMIT_MS = 250;
	private static final int PICKUP_LIMIT_MIN_TICKS = 3;
	/** Client ticks run back to back in the stutter case: the one that places the water and two more. */
	private static final int STUTTER_TICKS = 3;

	/** While set, the server puts the player back on fire at the end of every tick. */
	private static volatile boolean keepBurning = false;

	private static final String PANIC_KEY = "key.waterbucket.activate";
	private static final String SETTINGS_KEY = "key.waterbucket.config";

	@Override
	public void onInitializeClient() {
		ClientTestDriver.start(WaterBucketClientGameTest::runTest);
	}

	private static void runTest(ClientTestDriver context) {
		ServerTickEvents.END_SERVER_TICK.register(server -> {
			if (!keepBurning) return;
			for (ServerPlayerEntity p : server.getPlayerManager().getPlayerList()) {
				// 199, not 200: a burning entity is hurt whenever the count is a multiple of 20.
				p.setFireTicks(199);
				p.setOnFire(true);
			}
		});

		context.createWorld();
		context.waitForChunksRender();
		context.waitFor(client -> client.player != null && client.player.isOnGround(), 200);

		BlockPos feet = context.computeOnServer(s -> player(s).getBlockPos());
		LOGGER.info("[gametest] player feet at {}", feet);

		fireMode(context, feet);
		fireModeAfterStutter(context, feet);
		fireModeWhenFireStaysOn(context, feet);
		refillMode(context, feet);
		cobwebMode(context, feet);
		commandsHudAndScreens(context);
		bucketStatus(context);
	}

	private static void fireMode(ClientTestDriver context, BlockPos feet) {
		setOnFireWithBucket(context, feet);

		ClientTestDriver.Recording<Tick> ticks = context.record(WaterBucketClientGameTest::readTick);
		long pressedAt = System.nanoTime();
		pressPanicKey(context);
		Pickup pickup = waitForPickup(context, ticks, "fire", pressedAt);
		check(pickup.fireReportedOut() || pickup.millis() >= PICKUP_LIMIT_MS,
				"fire: the water was picked up " + pickup.millis() + " ms after the key press, while the server still reported the player burning");
		context.waitTicks(5);

		checkFireModeDone(context, feet, "fire", 1);
		LOGGER.info("[gametest] fire mode passed (water back {} ticks after placing, server had reported the fire out: {})",
				pickup.ticks(), pickup.fireReportedOut());
	}

	/**
	 * A stutter: the client makes up for the time it lost by running several ticks back to
	 * back. The server gets no tick in between and nothing it sent is read. Ticks alone
	 * say nothing here, so the water has to stay down until the server has had its turn.
	 */
	private static void fireModeAfterStutter(ClientTestDriver context, BlockPos feet) {
		setOnFireWithBucket(context, feet);

		ClientTestDriver.Recording<Tick> ticks = context.record(WaterBucketClientGameTest::readTick);
		long pressedAt = System.nanoTime();
		// The first of these ticks places the water.
		Tick afterStutter = context.pressKeyAndStutter(options -> keyBinding(options, PANIC_KEY), STUTTER_TICKS,
				WaterBucketClientGameTest::readTick);
		check(afterStutter.bucket() == Items.BUCKET,
				"stutter: after " + STUTTER_TICKS + " client ticks without a server tick the water must still be on the ground");
		check(afterStutter.selectedSlot() == WATER_SLOT,
				"stutter: the bucket must stay in hand until the pickup, selected slot is " + afterStutter.selectedSlot());

		Pickup pickup = waitForPickup(context, ticks, "stutter", pressedAt);
		check(pickup.fireReportedOut() || pickup.millis() >= PICKUP_LIMIT_MS,
				"stutter: the water was picked up " + pickup.millis() + " ms after the key press, while the server still reported the player burning");
		context.waitTicks(5);

		checkFireModeDone(context, feet, "stutter", 2);
		waitForDryGround(context, feet);
		LOGGER.info("[gametest] fire mode after a stutter passed (water back {} ticks after placing, server had reported the fire out: {})",
				pickup.ticks(), pickup.fireReportedOut());
	}

	/**
	 * The fire doesn't go out (as when standing in lava): the server keeps reporting the
	 * player burning. The water must not come back after a tick or two as if all were
	 * well, and it must not stay on the ground for good either.
	 */
	private static void fireModeWhenFireStaysOn(ClientTestDriver context, BlockPos feet) {
		setOnFireWithBucket(context, feet);
		keepBurning = true;
		try {
			ClientTestDriver.Recording<Tick> ticks = context.record(WaterBucketClientGameTest::readTick);
			long pressedAt = System.nanoTime();
			pressPanicKey(context);

			Pickup pickup = waitForPickup(context, ticks, "fire stays on", pressedAt);
			check(!pickup.fireReportedOut(), "fire stays on: the test must have kept the fire on until the pickup");
			check(pickup.ticks() >= PICKUP_LIMIT_MIN_TICKS && pickup.millis() >= PICKUP_LIMIT_MS,
					"fire stays on: the water came back too early, " + pickup.ticks() + " ticks after placing and "
							+ pickup.millis() + " ms after the key press");
			LOGGER.info("[gametest] fire that stays on: water back after {} ticks and {} ms", pickup.ticks(), pickup.millis());
		} finally {
			keepBurning = false;
		}
		context.runOnServer(s -> player(s).setFireTicks(0));
		context.waitFor(client -> !client.player.isOnFire(), 100);

		checkFireModeDone(context, feet, "fire stays on", 3);
		waitForDryGround(context, feet);
		LOGGER.info("[gametest] fire mode with a fire that stays on passed");
	}

	/** Sword in hand, water bucket in the hotbar, looking down, burning (as the client sees it too). */
	private static void setOnFireWithBucket(ClientTestDriver context, BlockPos feet) {
		context.stopRecording();
		context.runOnServer(s -> {
			ServerPlayerEntity p = player(s);
			p.getInventory().clear();
			p.getInventory().setStack(SWORD_SLOT, new ItemStack(Items.DIAMOND_SWORD));
			p.getInventory().setStack(WATER_SLOT, new ItemStack(Items.WATER_BUCKET));
			p.getServerWorld().setBlockState(feet, Blocks.AIR.getDefaultState());
			p.setFireTicks(0);
		});
		context.waitFor(client -> clientItem(client, WATER_SLOT) == Items.WATER_BUCKET
				&& clientItem(client, SWORD_SLOT) == Items.DIAMOND_SWORD
				&& client.world.getBlockState(feet).isAir() && !client.player.isOnFire(), 100);
		context.runOnClient(client -> {
			client.player.getInventory().selectedSlot = SWORD_SLOT;
			client.player.setPitch(90f);
		});
		context.waitTicks(2);
		context.runOnServer(s -> player(s).setFireTicks(199));
		context.waitFor(client -> client.player.isOnFire(), 100);
	}

	/** Water that stood for a few ticks starts to spread; wait until what flowed off has dried up. */
	private static void waitForDryGround(ClientTestDriver context, BlockPos feet) {
		context.waitFor(client -> {
			for (int dx = -2; dx <= 2; dx++) {
				for (int dz = -2; dz <= 2; dz++) {
					if (!client.world.getFluidState(feet.add(dx, 0, dz)).isEmpty()) return false;
				}
			}
			return true;
		}, 200);
	}

	/** The client at the end of one tick: what is in the bucket slot, which slot is held, is the player shown burning. */
	private record Tick(Item bucket, int selectedSlot, boolean burning, long nanos) { }

	private static Tick readTick(MinecraftClient client) {
		return new Tick(clientItem(client, WATER_SLOT), client.player.getInventory().selectedSlot,
				client.player.isOnFire(), System.nanoTime());
	}

	/** The tick the water bucket was full again in: how many ticks after the placement, and what the client showed. */
	private record Pickup(int ticks, boolean fireReportedOut, long millis) { }

	/** Waits until the recording shows the water placed and picked back up. The time counts from the key press. */
	private static Pickup waitForPickup(ClientTestDriver context, ClientTestDriver.Recording<Tick> recording, String name, long pressedAt) {
		for (int waited = 0; waited <= 100; waited++) {
			List<Tick> ticks = recording.values();
			int placed = -1;
			for (int i = 0; i < ticks.size(); i++) {
				Tick tick = ticks.get(i);
				if (placed == -1 && tick.bucket() == Items.BUCKET) {
					placed = i;
				} else if (placed != -1 && tick.bucket() == Items.WATER_BUCKET) {
					context.stopRecording();
					return new Pickup(i - placed, !tick.burning(), (tick.nanos() - pressedAt) / 1_000_000);
				}
			}
			context.waitTicks(1);
		}
		throw new AssertionError(name + ": the water was never picked back up");
	}

	/** The end of every fire sequence: sword back in hand, bucket full, no water left, not burning. */
	private static void checkFireModeDone(ClientTestDriver context, BlockPos feet, String name, int expectedFires) {
		int slot = context.computeOnClient(client -> client.player.getInventory().selectedSlot);
		check(slot == SWORD_SLOT, name + ": the sword slot must be selected again on the client, got " + slot);
		check(context.computeOnClient(client -> clientItem(client, WATER_SLOT)) == Items.WATER_BUCKET,
				name + ": the water must be picked back up into slot " + WATER_SLOT);
		check(context.computeOnServer(s -> player(s).getInventory().selectedSlot) == SWORD_SLOT,
				name + ": the server must see the sword slot selected again");
		check(context.computeOnServer(s -> player(s).getInventory().getStack(WATER_SLOT).isOf(Items.WATER_BUCKET)),
				name + ": the server must have the full bucket in slot " + WATER_SLOT);
		check(context.computeOnServer(s -> player(s).getServerWorld().getBlockState(feet).isAir()),
				name + ": no water may be left at the feet");
		check(context.computeOnServer(s -> player(s).getFireTicks() <= 0),
				name + ": the player must not be burning any more");
		int fires = context.computeOnClient(client -> StatsManager.getData().fireExtinguishes);
		check(fires == expectedFires, name + ": " + expectedFires + " fire extinguish(es) must be counted, got " + fires);
	}

	private static void refillMode(ClientTestDriver context, BlockPos feet) {
		BlockPos hole = feet.down().east(2);
		context.runOnServer(s -> {
			ServerPlayerEntity p = player(s);
			p.setFireTicks(0);
			p.getServerWorld().setBlockState(hole, Blocks.WATER.getDefaultState());
			p.getInventory().setStack(EMPTY_SLOT, new ItemStack(Items.BUCKET));
		});
		context.waitFor(client -> clientItem(client, EMPTY_SLOT) == Items.BUCKET, 100);
		context.waitFor(client -> !client.player.isOnFire(), 100);
		// Turn the player toward the water.
		context.runOnClient(client -> client.player.lookAt(EntityAnchorArgumentType.EntityAnchor.EYES, Vec3d.ofCenter(hole)));
		context.waitTicks(2);

		pressPanicKey(context);
		context.waitTicks(5);

		int slot = context.computeOnClient(client -> client.player.getInventory().selectedSlot);
		check(slot == SWORD_SLOT, "refill: the sword slot must be selected again, got " + slot);
		check(context.computeOnClient(client -> clientItem(client, EMPTY_SLOT)) == Items.WATER_BUCKET,
				"refill: the empty bucket in slot " + EMPTY_SLOT + " must be filled");
		check(context.computeOnClient(client -> clientItem(client, WATER_SLOT)) == Items.WATER_BUCKET,
				"refill: the full bucket in slot " + WATER_SLOT + " must be left alone");
		check(context.computeOnServer(s -> player(s).getServerWorld().getBlockState(hole).isAir()),
				"refill: the water source must be gone");
		int pickups = context.computeOnClient(client -> StatsManager.getData().waterPickups);
		check(pickups == 1, "refill: one pickup must be counted, got " + pickups);
		LOGGER.info("[gametest] refill mode passed");
	}

	private static void cobwebMode(ClientTestDriver context, BlockPos feet) {
		context.runOnServer(s -> {
			ServerPlayerEntity p = player(s);
			p.getInventory().setStack(EMPTY_SLOT, ItemStack.EMPTY);
			p.getServerWorld().setBlockState(feet, Blocks.COBWEB.getDefaultState());
		});
		context.waitFor(client -> clientItem(client, EMPTY_SLOT) == Items.AIR, 100);
		context.waitFor(client -> client.world.getBlockState(feet).isOf(Blocks.COBWEB), 100);
		context.runOnClient(client -> client.player.setPitch(90f));
		context.waitTicks(2);

		pressPanicKey(context);
		context.waitTicks(5);

		int slot = context.computeOnClient(client -> client.player.getInventory().selectedSlot);
		check(slot == SWORD_SLOT, "cobweb: the sword slot must be selected again, got " + slot);
		check(context.computeOnClient(client -> clientItem(client, WATER_SLOT)) == Items.BUCKET,
				"cobweb: the water bucket must have been emptied");
		int webs = context.computeOnClient(client -> StatsManager.getData().webPlacements);
		check(webs == 1, "cobweb: one web placement must be counted, got " + webs);

		context.waitTicks(20);
		boolean webGone = context.computeOnServer(s -> !player(s).getServerWorld().getBlockState(feet).isOf(Blocks.COBWEB));
		LOGGER.info("[gametest] cobweb mode passed (cobweb washed away after 20 ticks: {})", webGone);

		context.runOnServer(s -> {
			ServerPlayerEntity p = player(s);
			p.getServerWorld().setBlockState(feet, Blocks.AIR.getDefaultState());
			p.getServerWorld().setBlockState(feet.up(), Blocks.AIR.getDefaultState());
		});
		context.waitTicks(5);
	}

	private static void commandsHudAndScreens(ClientTestDriver context) {
		for (String command : new String[] {"waterbucket", "waterbucket help", "waterbucket bucket", "waterbucket stats",
				"waterbucket config", "waterbucket config hudpos top_right"}) {
			int result = runClientCommand(context, command);
			check(result == 1, "/" + command + " must succeed, returned " + result);
		}
		check(ModConfig.INSTANCE.hudPosition == ModConfig.HudPosition.TOP_RIGHT, "hudpos top_right must be applied");
		int activations = context.computeOnClient(client -> StatsManager.getData().totalActivations);
		check(activations == 5, "five activations must be counted, got " + activations);

		// Clear toasts first: the recipe toast sits exactly where the top-right HUD label is.
		context.runOnClient(client -> {
			client.player.setPitch(20f);
			client.getToastManager().clear();
		});
		context.waitTicks(5);
		LOGGER.info("[gametest] HUD screenshot: {}", context.takeScreenshot("waterbucket-hud-top-right"));

		ModMenuApi modMenu = FabricLoader.getInstance().getEntrypointContainers("modmenu", ModMenuApi.class).stream()
				.filter(container -> container.getProvider().getMetadata().getId().equals("waterbucket"))
				.findFirst()
				.orElseThrow(() -> new AssertionError("waterbucket must register a Mod Menu entrypoint"))
				.getEntrypoint();

		giveSettingsKeyItsOwnKey(context);

		// Cloth Config is optional: the settings screen exists only when it is installed.
		boolean cloth = FabricLoader.getInstance().isModLoaded("cloth-config");
		if (cloth) {
			context.setScreen(() -> modMenu.getModConfigScreenFactory().create(null));
			context.waitTicks(5);
			String screen = currentScreen(context);
			check(screen != null, "the config screen must open through Mod Menu");
			LOGGER.info("[gametest] config screen {} screenshot: {}", screen, context.takeScreenshot("waterbucket-config-screen"));
			context.setScreen(() -> null);
			context.waitTicks(2);

			pressKey(context, SETTINGS_KEY);
			context.waitTicks(5);
			String keyScreen = currentScreen(context);
			check(keyScreen != null, "the settings key must open the config screen");
			context.setScreen(() -> null);
			context.waitTicks(2);
			LOGGER.info("[gametest] with Cloth Config: Mod Menu and the settings key opened {}", keyScreen);
		} else {
			boolean noFactoryScreen = context.computeOnClient(client -> modMenu.getModConfigScreenFactory().create(null) == null);
			check(noFactoryScreen, "without Cloth Config the Mod Menu factory must give no screen");

			pressKey(context, SETTINGS_KEY);
			context.waitTicks(5);
			String keyScreen = currentScreen(context);
			check(keyScreen == null, "without Cloth Config the settings key must not open a screen, got " + keyScreen);
			LOGGER.info("[gametest] without Cloth Config: no settings screen from Mod Menu or the settings key, screenshot: {}",
					context.takeScreenshot("waterbucket-settings-key-no-cloth"));
		}

		int reset = runClientCommand(context, "waterbucket config hudpos reset");
		check(reset == 1 && ModConfig.INSTANCE.hudPosition == ModConfig.HudPosition.TOP_LEFT, "hudpos reset must work");
		LOGGER.info("[gametest] commands, HUD and config screen passed");
	}

	private static void bucketStatus(ClientTestDriver context) {
		expectBucketStatus(context, Map.of(WATER_SLOT, Items.WATER_BUCKET, EMPTY_SLOT, Items.BUCKET),
				HotbarUtils.BucketStatus.READY);
		// An empty bucket can't put out fire, even with a water bucket elsewhere in the inventory.
		expectBucketStatus(context, Map.of(EMPTY_SLOT, Items.BUCKET, INVENTORY_SLOT, Items.WATER_BUCKET),
				HotbarUtils.BucketStatus.EMPTY);
		LOGGER.info("[gametest] HUD with only an empty bucket screenshot: {}", context.takeScreenshot("waterbucket-hud-empty"));
		expectBucketStatus(context, Map.of(INVENTORY_SLOT, Items.WATER_BUCKET), HotbarUtils.BucketStatus.INVENTORY);
		expectBucketStatus(context, Map.of(INVENTORY_SLOT, Items.BUCKET), HotbarUtils.BucketStatus.INVENTORY);
		expectBucketStatus(context, Map.of(), HotbarUtils.BucketStatus.NONE);
		LOGGER.info("[gametest] bucket status passed");
	}

	/** Gives the player exactly these items (slot to item) on the server, then checks the status on the client. */
	private static void expectBucketStatus(ClientTestDriver context,
			Map<Integer, Item> items, HotbarUtils.BucketStatus expected) {
		context.runOnServer(s -> {
			ServerPlayerEntity p = player(s);
			p.getInventory().clear();
			items.forEach((slot, item) -> p.getInventory().setStack(slot, new ItemStack(item)));
		});
		context.waitFor(client -> {
			for (int i = 0; i < client.player.getInventory().size(); i++) {
				if (clientItem(client, i) != items.getOrDefault(i, Items.AIR)) return false;
			}
			return true;
		}, 100);
		context.waitTicks(2);

		HotbarUtils.BucketStatus status = context.computeOnClient(client -> HotbarUtils.status(client.player));
		check(status == expected, "bucket status with " + items + ": expected " + expected + ", got " + status);
		int result = runClientCommand(context, "waterbucket bucket");
		check(result == 1, "/waterbucket bucket must succeed with status " + expected + ", returned " + result);
		LOGGER.info("[gametest] bucket status {} ok with {}", expected, items);
	}

	/** Runs a client command the way the chat box does, on the client thread. */
	private static int runClientCommand(ClientTestDriver context, String command) {
		return context.computeOnClient(client -> {
			try {
				return ClientCommandManager.getActiveDispatcher().execute(command,
						(FabricClientCommandSource) client.getNetworkHandler().getCommandSource());
			} catch (CommandSyntaxException e) {
				throw new AssertionError("/" + command + " was rejected: " + e.getMessage(), e);
			}
		});
	}

	private static void pressPanicKey(ClientTestDriver context) {
		pressKey(context, PANIC_KEY);
	}

	/** Presses the key bound to this key binding id through the normal keyboard handling. */
	private static void pressKey(ClientTestDriver context, String id) {
		context.pressKey(options -> keyBinding(options, id));
	}

	private static KeyBinding keyBinding(GameOptions options, String id) {
		return Arrays.stream(options.allKeys)
				.filter(binding -> binding.getTranslationKey().equals(id))
				.findFirst()
				.orElseThrow(() -> new AssertionError("the key binding " + id + " must be registered"));
	}

	/**
	 * In this Minecraft version a key press reaches only one of the key bindings on that
	 * key. The default settings key (P) is also vanilla's Social Interactions key, so with
	 * the default keys the mod may never see the press. The log says so, and the settings
	 * key is moved to a free key, as a player has to do in the Controls screen.
	 */
	private static void giveSettingsKeyItsOwnKey(ClientTestDriver context) {
		List<String> sharing = context.computeOnClient(client -> {
			KeyBinding settings = keyBinding(client.options, SETTINGS_KEY);
			return Arrays.stream(client.options.allKeys)
					.filter(other -> other != settings && other.equals(settings))
					.map(KeyBinding::getTranslationKey)
					.toList();
		});
		if (sharing.isEmpty()) return;

		LOGGER.warn("[gametest] the default settings key is also the key of {}, and only one of them gets the press: "
				+ "moving the settings key to F9 for the test", sharing);
		context.runOnClient(client -> {
			InputUtil.Key free = InputUtil.Type.KEYSYM.createFromCode(GLFW.GLFW_KEY_F9);
			check(Arrays.stream(client.options.allKeys).noneMatch(other -> KeyBindingHelper.getBoundKeyOf(other).equals(free)),
					"F9 must not be bound to anything");
			keyBinding(client.options, SETTINGS_KEY).setBoundKey(free);
			KeyBinding.updateKeysByCode();
		});
	}

	/** Class name of the open screen, or null when none is open. */
	private static String currentScreen(ClientTestDriver context) {
		return context.computeOnClient(client -> client.currentScreen == null ? null : client.currentScreen.getClass().getName());
	}

	private static ServerPlayerEntity player(MinecraftServer server) {
		return server.getPlayerManager().getPlayerList().get(0);
	}

	private static Item clientItem(MinecraftClient client, int slot) {
		return client.player.getInventory().getStack(slot).getItem();
	}

	private static void check(boolean condition, String message) {
		if (!condition) throw new AssertionError(message);
	}
}
