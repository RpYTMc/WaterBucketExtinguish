package water.bucket.test;

import com.mojang.brigadier.exceptions.CommandSyntaxException;
import com.terraformersmc.modmenu.api.ModMenuApi;

import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.command.v2.ClientCommandManager;
import net.fabricmc.fabric.api.client.command.v2.FabricClientCommandSource;
import net.fabricmc.fabric.api.client.keybinding.v1.KeyBindingHelper;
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
 *       and on the server.</li>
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

	private static final String PANIC_KEY = "key.waterbucket.activate";
	private static final String SETTINGS_KEY = "key.waterbucket.config";

	@Override
	public void onInitializeClient() {
		ClientTestDriver.start(WaterBucketClientGameTest::runTest);
	}

	private static void runTest(ClientTestDriver context) {
		context.createWorld();
		context.waitForChunksRender();
		context.waitFor(client -> client.player != null && client.player.isOnGround(), 200);

		BlockPos feet = context.computeOnServer(s -> player(s).getBlockPos());
		LOGGER.info("[gametest] player feet at {}", feet);

		fireMode(context, feet);
		refillMode(context, feet);
		cobwebMode(context, feet);
		commandsHudAndScreens(context);
		bucketStatus(context);
	}

	private static void fireMode(ClientTestDriver context, BlockPos feet) {
		context.runOnServer(s -> {
			ServerPlayerEntity p = player(s);
			p.getInventory().clear();
			p.getInventory().setStack(SWORD_SLOT, new ItemStack(Items.DIAMOND_SWORD));
			p.getInventory().setStack(WATER_SLOT, new ItemStack(Items.WATER_BUCKET));
		});
		context.waitFor(client -> clientItem(client, WATER_SLOT) == Items.WATER_BUCKET, 100);
		context.runOnClient(client -> {
			client.player.getInventory().selectedSlot = SWORD_SLOT;
			client.player.setPitch(90f);
		});
		context.runOnServer(s -> player(s).setFireTicks(200));
		context.waitFor(client -> client.player.isOnFire(), 100);

		pressPanicKey(context);
		context.waitTicks(10);

		int slot = context.computeOnClient(client -> client.player.getInventory().selectedSlot);
		check(slot == SWORD_SLOT, "fire: the sword slot must be selected again on the client, got " + slot);
		check(context.computeOnClient(client -> clientItem(client, WATER_SLOT)) == Items.WATER_BUCKET,
				"fire: the water must be picked back up into slot " + WATER_SLOT);
		check(context.computeOnServer(s -> player(s).getInventory().selectedSlot) == SWORD_SLOT,
				"fire: the server must see the sword slot selected again");
		check(context.computeOnServer(s -> player(s).getServerWorld().getBlockState(feet).isAir()),
				"fire: no water may be left at the feet");
		check(context.computeOnServer(s -> player(s).getFireTicks() <= 0),
				"fire: the player must not be burning any more");
		int fires = context.computeOnClient(client -> StatsManager.getData().fireExtinguishes);
		check(fires == 1, "fire: one fire extinguish must be counted, got " + fires);
		LOGGER.info("[gametest] fire mode passed");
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
		check(activations == 3, "three activations must be counted, got " + activations);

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
