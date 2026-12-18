package water.bucket.test;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.LockSupport;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.function.Supplier;

import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientLifecycleEvents;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.client.keybinding.v1.KeyBindingHelper;
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayNetworking;
import net.fabricmc.fabric.api.client.rendering.v1.WorldRenderEvents;
import net.fabricmc.fabric.api.event.Event;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents;
import net.fabricmc.fabric.api.networking.v1.PayloadTypeRegistry;
import net.fabricmc.fabric.api.networking.v1.ServerPlayNetworking;

import net.minecraft.client.MinecraftClient;
import net.minecraft.client.gui.screen.Screen;
import net.minecraft.client.option.GameOptions;
import net.minecraft.client.option.KeyBinding;
import net.minecraft.client.tutorial.TutorialStep;
import net.minecraft.client.util.InputUtil;
import net.minecraft.client.util.ScreenshotRecorder;
import net.minecraft.network.RegistryByteBuf;
import net.minecraft.network.codec.PacketCodec;
import net.minecraft.network.codec.PacketCodecs;
import net.minecraft.network.packet.CustomPayload;
import net.minecraft.registry.RegistryKeys;
import net.minecraft.resource.DataConfiguration;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.network.ServerPlayerEntity;
import net.minecraft.sound.SoundCategory;
import net.minecraft.util.Identifier;
import net.minecraft.world.Difficulty;
import net.minecraft.world.GameMode;
import net.minecraft.world.GameRules;
import net.minecraft.world.gen.GeneratorOptions;
import net.minecraft.world.gen.WorldPresets;
import net.minecraft.world.level.LevelInfo;

import org.lwjgl.glfw.GLFW;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Fabric API has no client game test module for 1.21.1, so this does the small part
 * of it the test needs: it runs the test on its own thread next to a real client,
 * creates a singleplayer world, runs code on the client and on the integrated server,
 * presses keys through the normal keyboard handling and takes screenshots.
 *
 * <p>Like the Fabric API module it keeps the client and the integrated server in step.
 * At the end of each of its ticks the client tells the server which tick that was. The
 * server answers at the end of its next tick, as the last thing it sends in that tick,
 * and the client goes on only when it has handled everything up to that answer. So
 * between two client ticks the server has handled what the client sent and has ticked
 * once, and the client has taken in the result. A test then sees the same order of
 * events on every run, whatever the frame rate is.
 *
 * <p>The game handles what the server sent only once per frame, and a frame that comes
 * late runs several ticks. Waiting for the server makes frames late, so without the
 * handling done here most ticks would run on old news from the server.
 *
 * <p>A test can also ask for the opposite of being in step, a stutter: several client
 * ticks in a row while the server stands still.
 */
final class ClientTestDriver {

	private static final Logger LOGGER = LoggerFactory.getLogger("waterbucket-test");

	private static final String WORLD_NAME = "waterbucket-test";
	/** How long a call into the client or server thread may take before the test gives up. */
	private static final long THREAD_TIMEOUT_SECONDS = 60;

	/** How long the client waits for the server's answer before it goes on without it. */
	private static final long SERVER_TICK_TIMEOUT_MILLIS = 2000;

	/** Sent by the client at the end of each of its ticks, after everything else it sent in that tick. */
	private record TickMarker(long clientTick) implements CustomPayload {
		static final CustomPayload.Id<TickMarker> ID = new CustomPayload.Id<>(Identifier.of("waterbucket-test", "tick_marker"));
		static final PacketCodec<RegistryByteBuf, TickMarker> CODEC =
				PacketCodec.tuple(PacketCodecs.VAR_LONG, TickMarker::clientTick, TickMarker::new);

		@Override
		public Id<TickMarker> getId() {
			return ID;
		}
	}

	/** The server's answer to a marker: the last thing it sends in its first tick after the marker came in. */
	private record TickAnswer(long clientTick) implements CustomPayload {
		static final CustomPayload.Id<TickAnswer> ID = new CustomPayload.Id<>(Identifier.of("waterbucket-test", "tick_answer"));
		static final PacketCodec<RegistryByteBuf, TickAnswer> CODEC =
				PacketCodec.tuple(PacketCodecs.VAR_LONG, TickAnswer::clientTick, TickAnswer::new);

		@Override
		public Id<TickAnswer> getId() {
			return ID;
		}
	}

	private MinecraftClient client;
	private final AtomicLong clientTicks = new AtomicLong();
	private int screenshots = 0;

	// On the server thread: the last client tick whose marker came in, and the last one answered.
	private volatile long receivedClientTick = 0;
	private long sentAnswer = 0;
	// On the client thread: the last client tick the server's answer is in for.
	private volatile long answeredClientTick = 0;

	/** Frames drawn with a world open. */
	private final AtomicLong worldFrames = new AtomicLong();

	/** Set on the client thread while it runs the ticks of a stutter: those don't wait for the server. */
	private boolean stuttering = false;

	private volatile Recording<?> recording = null;

	/** What a test wanted to know about every client tick, read at the end of each one. */
	static final class Recording<T> {
		private final Function<MinecraftClient, T> probe;
		private final List<T> values = new ArrayList<>();

		private Recording(Function<MinecraftClient, T> probe) {
			this.probe = probe;
		}

		private synchronized void read(MinecraftClient client) {
			values.add(probe.apply(client));
		}

		/** One value per client tick since the recording started, oldest first. */
		synchronized List<T> values() {
			return new ArrayList<>(values);
		}
	}

	private ClientTestDriver() {
	}

	/**
	 * Call from the mod initializer. Runs the test once the client has started. The game
	 * closes when the test is done; a failed test exits with code 1.
	 */
	static void start(Consumer<ClientTestDriver> test) {
		ClientTestDriver driver = new ClientTestDriver();

		PayloadTypeRegistry.playC2S().register(TickMarker.ID, TickMarker.CODEC);
		PayloadTypeRegistry.playS2C().register(TickAnswer.ID, TickAnswer.CODEC);
		ServerPlayNetworking.registerGlobalReceiver(TickMarker.ID,
				(marker, context) -> driver.receivedClientTick = marker.clientTick());
		ServerTickEvents.END_SERVER_TICK.register(driver::endServerTick);
		ClientPlayNetworking.registerGlobalReceiver(TickAnswer.ID,
				(answer, context) -> driver.answeredClientTick = answer.clientTick());
		// After the mod's own tick handler, so a recording shows the tick as the mod left it.
		Identifier afterMods = Identifier.of("waterbucket-test", "after_mods");
		ClientTickEvents.END_CLIENT_TICK.addPhaseOrdering(Event.DEFAULT_PHASE, afterMods);
		ClientTickEvents.END_CLIENT_TICK.register(afterMods, driver::endClientTick);
		WorldRenderEvents.END.register(context -> driver.worldFrames.incrementAndGet());

		ClientLifecycleEvents.CLIENT_STARTED.register(client -> {
			driver.client = client;

			// The test must not depend on the window having focus or on first-run screens,
			// and it should stay quiet.
			client.options.pauseOnLostFocus = false;
			client.options.onboardAccessibility = false;
			client.options.tutorialStep = TutorialStep.NONE;
			client.options.getSoundVolumeOption(SoundCategory.MASTER).setValue(0.0);

			Thread thread = new Thread(() -> driver.run(test), "Test thread");
			thread.setDaemon(true);
			thread.start();
		});
	}

	private void endClientTick(MinecraftClient client) {
		long tick = clientTicks.incrementAndGet();

		// Keys are pressed by the test, so the mouse can stay with whoever is at the PC.
		if (client.mouse.isCursorLocked()) client.mouse.unlockCursor();

		Recording<?> current = recording;
		if (current != null && client.player != null) current.read(client);

		// In a stutter the client doesn't wait for anyone.
		if (stuttering) return;

		// In a running singleplayer world: stay in step with the server (see the class comment).
		// A paused game has no server ticks to wait for.
		if (client.getNetworkHandler() == null || client.isPaused() || !ClientPlayNetworking.canSend(TickMarker.ID)) return;
		ClientPlayNetworking.send(new TickMarker(tick));

		// Handle what comes in, the server's packets and the calls of the test, until the
		// server's answer to this tick was among it.
		long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(SERVER_TICK_TIMEOUT_MILLIS);
		while (answeredClientTick < tick) {
			if (client.runTask()) continue;
			if (System.nanoTime() > deadline) {
				LOGGER.warn("[gametest] the server did not answer within {} ms of client tick {}", SERVER_TICK_TIMEOUT_MILLIS, tick);
				return;
			}
			LockSupport.parkNanos(this, 100_000L);
		}
	}

	private void endServerTick(MinecraftServer server) {
		long received = receivedClientTick;
		if (received == sentAnswer) return;
		sentAnswer = received;
		for (ServerPlayerEntity player : server.getPlayerManager().getPlayerList()) {
			if (ServerPlayNetworking.canSend(player, TickAnswer.ID)) ServerPlayNetworking.send(player, new TickAnswer(received));
		}
	}

	private void run(Consumer<ClientTestDriver> test) {
		try {
			// The first screen after the loading overlay: the title screen.
			waitFor(c -> c.getOverlay() == null && c.currentScreen != null, 6000);
			String firstScreen = computeOnClient(c -> c.currentScreen.getClass().getName());
			LOGGER.info("[gametest] client started, first screen {}", firstScreen);

			test.accept(this);

			LOGGER.info("[gametest] all tests passed, closing the game");
			client.execute(client::scheduleStop);
		} catch (Throwable t) {
			LOGGER.error("[gametest] FAILED", t);
			// A non-zero exit code makes the Gradle task fail.
			System.exit(1);
		}
	}

	// ------------------------------------------------------------------
	// World
	// ------------------------------------------------------------------

	/** Creates and joins a new survival superflat world: cheats on, no structures, no mobs, fixed time and weather. */
	void createWorld() {
		runOnClient(c -> {
			GameRules rules = new GameRules();
			rules.get(GameRules.DO_DAYLIGHT_CYCLE).set(false, null);
			rules.get(GameRules.DO_WEATHER_CYCLE).set(false, null);
			rules.get(GameRules.DO_MOB_SPAWNING).set(false, null);

			LevelInfo levelInfo = new LevelInfo(WORLD_NAME, GameMode.SURVIVAL, false, Difficulty.NORMAL, true,
					rules, DataConfiguration.SAFE_MODE);
			c.createIntegratedServerLoader().createAndStart(WORLD_NAME, levelInfo, new GeneratorOptions(0L, false, false),
					registries -> registries.get(RegistryKeys.WORLD_PRESET).entryOf(WorldPresets.FLAT).value()
							.createDimensionsRegistryHolder(),
					c.currentScreen);
		});
		waitFor(c -> c.player != null && c.world != null && c.currentScreen == null, 1200);
	}

	/** Waits until the chunks around the player are built and drawn, and stay that way for 20 ticks. */
	void waitForChunksRender() {
		long end = clientTicks.get() + 1200;
		int calmTicks = 0;
		while (calmTicks < 20) {
			boolean drawn = computeOnClient(c -> c.world != null
					&& c.worldRenderer.getCompletedChunkCount() > 0
					&& c.worldRenderer.isTerrainRenderComplete());
			calmTicks = drawn ? calmTicks + 1 : 0;
			if (clientTicks.get() >= end) throw new AssertionError("the chunks were not drawn within 1200 ticks");
			waitTicks(1);
		}
	}

	// ------------------------------------------------------------------
	// Waiting
	// ------------------------------------------------------------------

	/** Waits for this many client ticks. */
	void waitTicks(int ticks) {
		long target = clientTicks.get() + ticks;
		long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(ticks * 50L) + TimeUnit.SECONDS.toNanos(THREAD_TIMEOUT_SECONDS);
		while (clientTicks.get() < target) {
			if (System.nanoTime() > deadline) throw new AssertionError("the client stopped ticking");
			try {
				Thread.sleep(5);
			} catch (InterruptedException e) {
				throw new AssertionError("interrupted while waiting", e);
			}
		}
	}

	/** Waits until the condition holds on the client, checked once per tick, for at most this many ticks. */
	void waitFor(Predicate<MinecraftClient> condition, int timeoutTicks) {
		long end = clientTicks.get() + timeoutTicks;
		while (!computeOnClient(condition::test)) {
			if (clientTicks.get() >= end) {
				throw new AssertionError("the expected state was not reached within " + timeoutTicks + " ticks");
			}
			waitTicks(1);
		}
	}

	/**
	 * Reads this at the end of every client tick from now on, after the mod has handled the
	 * tick, until the next call or {@link #stopRecording()}. Unlike a look from the test
	 * thread it misses no tick and sees nothing that came in after the tick.
	 */
	<T> Recording<T> record(Function<MinecraftClient, T> probe) {
		Recording<T> started = new Recording<>(probe);
		recording = started;
		return started;
	}

	void stopRecording() {
		recording = null;
	}

	// ------------------------------------------------------------------
	// Client and server threads
	// ------------------------------------------------------------------

	void runOnClient(Consumer<MinecraftClient> action) {
		join(client.submit(() -> action.accept(client)));
	}

	<T> T computeOnClient(Function<MinecraftClient, T> function) {
		return join(client.submit(() -> function.apply(client)));
	}

	void runOnServer(Consumer<MinecraftServer> action) {
		MinecraftServer server = server();
		join(server.submit(() -> action.accept(server)));
	}

	<T> T computeOnServer(Function<MinecraftServer, T> function) {
		MinecraftServer server = server();
		return join(server.submit(() -> function.apply(server)));
	}

	private MinecraftServer server() {
		MinecraftServer server = client.getServer();
		if (server == null) throw new AssertionError("no singleplayer world is open");
		return server;
	}

	private static <T> T join(CompletableFuture<T> future) {
		try {
			return future.get(THREAD_TIMEOUT_SECONDS, TimeUnit.SECONDS);
		} catch (ExecutionException | CompletionException e) {
			Throwable cause = e.getCause() != null ? e.getCause() : e;
			if (cause instanceof Error error) throw error;
			if (cause instanceof RuntimeException runtime) throw runtime;
			throw new AssertionError(cause);
		} catch (TimeoutException e) {
			throw new AssertionError("the game did not answer within " + THREAD_TIMEOUT_SECONDS + " seconds", e);
		} catch (InterruptedException e) {
			throw new AssertionError("interrupted while waiting", e);
		}
	}

	// ------------------------------------------------------------------
	// Input, screens, screenshots
	// ------------------------------------------------------------------

	/**
	 * Presses and releases the key this key binding is bound to, through
	 * {@code Keyboard#onKey}, the method the game is called on for a real key press.
	 */
	void pressKey(Function<GameOptions, KeyBinding> keyBinding) {
		pressKey(boundKey(keyBinding));
	}

	/** Presses and releases this key of the keyboard (a GLFW key code), whatever is bound to it. */
	void pressKey(int keyCode) {
		pressKey(InputUtil.Type.KEYSYM.createFromCode(keyCode));
	}

	private void pressKey(InputUtil.Key key) {
		runOnClient(c -> pressOrRelease(c, key, GLFW.GLFW_PRESS));
		waitTicks(1);
		runOnClient(c -> pressOrRelease(c, key, GLFW.GLFW_RELEASE));
	}

	/**
	 * A stutter, as after a frame that took too long: the key is pressed and the client runs
	 * this many ticks back to back, the first of which handles the key. Meanwhile the server
	 * stands still: it doesn't tick and reads nothing the client sends. Returns what
	 * {@code after} sees right after the last of those ticks, before the server goes on.
	 */
	<T> T pressKeyAndStutter(Function<GameOptions, KeyBinding> keyBinding, int ticks, Function<MinecraftClient, T> after) {
		InputUtil.Key key = boundKey(keyBinding);
		MinecraftServer server = server();

		// A task on the server thread that doesn't return until the client is done.
		CountDownLatch serverHeld = new CountDownLatch(1);
		CountDownLatch clientDone = new CountDownLatch(1);
		server.execute(() -> {
			serverHeld.countDown();
			await(clientDone, "the client did not finish its stutter");
		});
		await(serverHeld, "the server did not get to the task that holds it still");

		try {
			return computeOnClient(c -> {
				stuttering = true;
				try {
					pressOrRelease(c, key, GLFW.GLFW_PRESS);
					for (int i = 0; i < ticks; i++) c.tick();
					pressOrRelease(c, key, GLFW.GLFW_RELEASE);
					return after.apply(c);
				} finally {
					stuttering = false;
				}
			});
		} finally {
			clientDone.countDown();
		}
	}

	private InputUtil.Key boundKey(Function<GameOptions, KeyBinding> keyBinding) {
		InputUtil.Key key = computeOnClient(c -> KeyBindingHelper.getBoundKeyOf(keyBinding.apply(c.options)));
		if (key.getCategory() != InputUtil.Type.KEYSYM) {
			throw new AssertionError("only keyboard keys can be pressed, got " + key);
		}
		return key;
	}

	private static void pressOrRelease(MinecraftClient client, InputUtil.Key key, int action) {
		client.keyboard.onKey(client.getWindow().getHandle(), key.getCode(), 0, action, 0);
	}

	private static void await(CountDownLatch latch, String otherwise) {
		try {
			if (!latch.await(THREAD_TIMEOUT_SECONDS, TimeUnit.SECONDS)) throw new AssertionError(otherwise);
		} catch (InterruptedException e) {
			throw new AssertionError("interrupted while waiting", e);
		}
	}

	void setScreen(Supplier<Screen> screen) {
		runOnClient(c -> c.setScreen(screen.get()));
	}

	/** Saves what is on screen to the run directory's screenshots folder and returns the file. */
	Path takeScreenshot(String name) {
		String fileName = String.format("%04d_%s.png", screenshots++, name);
		Path file = client.runDirectory.toPath().resolve(ScreenshotRecorder.SCREENSHOTS_DIRECTORY).resolve(fileName);

		// A frame can be late by several ticks: wait for one that was drawn after this call.
		if (computeOnClient(c -> c.world != null)) {
			long drawn = worldFrames.get() + 2;
			long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(THREAD_TIMEOUT_SECONDS);
			while (worldFrames.get() < drawn) {
				if (System.nanoTime() > deadline) throw new AssertionError("the game stopped drawing");
				waitTicks(1);
			}
		}

		// The image is written on a worker thread; the callback runs when that is done.
		CompletableFuture<Void> written = new CompletableFuture<>();
		runOnClient(c -> ScreenshotRecorder.saveScreenshot(c.runDirectory, fileName, c.getFramebuffer(),
				message -> written.complete(null)));
		join(written);
		if (!Files.isRegularFile(file)) throw new AssertionError("the screenshot " + file + " was not written");
		return file;
	}
}
