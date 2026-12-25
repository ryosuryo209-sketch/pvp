package com.cartpvp;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.mojang.blaze3d.platform.InputConstants;
import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.client.keymapping.v1.KeyMappingHelper;
import net.fabricmc.fabric.api.client.rendering.v1.level.LevelRenderEvents;
import net.fabricmc.fabric.api.event.player.UseBlockCallback;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.client.KeyMapping;
import net.minecraft.client.Minecraft;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.network.chat.Component;
import net.minecraft.util.Mth;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.InteractionResult;
import net.minecraft.world.item.BlockItem;
import net.minecraft.world.item.CrossbowItem;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.ClipContext;
import net.minecraft.world.level.block.BaseFireBlock;
import net.minecraft.world.level.block.BaseRailBlock;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.HitResult;
import net.minecraft.world.phys.Vec3;
import org.lwjgl.glfw.GLFW;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.function.Predicate;

public class AutoCartPvP implements ClientModInitializer {

    private enum Mode { BOW, CROSSBOW }

    /** Semua waktu dalam tick (20 tick = 1 detik). */
    static class Config {
        String mode = "BOW";
        int bowDrawTicks = 6;   // narik busur 0,3 detik
        int lookMs = 220;       // lama kamera berputar (milidetik)
        int stepDelay = 1;      // jeda antar aksi
    }

    private enum Step { IDLE, BOW_RAIL, BOW_CART, XBOW_WAIT_RAIL, XBOW_CART, XBOW_FIRE, XBOW_AIM }

    private final Gson gson = new GsonBuilder().setPrettyPrinting().create();
    private Config config = new Config();
    private Mode mode = Mode.BOW;
    private KeyMapping toggleKey;
    private KeyMapping modeKey;
    private boolean enabled = false;

    private Step step = Step.IDLE;
    private int wait = 0;
    private int timeout = 0;
    private BlockPos railPos;
    private BlockPos firePos;
    private BlockHitResult ground;   // blok tempat rail (mode bow)

    private boolean looking = false;
    private long lookStart;
    private float fromYaw, fromPitch, turnYaw, turnPitch;

    @Override
    public void onInitializeClient() {
        loadConfig();
        toggleKey = KeyMappingHelper.registerKeyMapping(new KeyMapping(
                "key.autocartpvp.toggle", InputConstants.Type.KEYSYM, GLFW.GLFW_KEY_V, Keys.CATEGORY));
        modeKey = KeyMappingHelper.registerKeyMapping(new KeyMapping(
                "key.autocartpvp.mode", InputConstants.Type.KEYSYM, GLFW.GLFW_KEY_B, Keys.CATEGORY));
        ClientTickEvents.END_CLIENT_TICK.register(this::tick);
        // Kamera digerakkan tiap frame (bukan tiap tick) supaya tidak patah-patah
        LevelRenderEvents.END_MAIN.register(context -> turnCamera(Minecraft.getInstance().player));

        // Mode crossbow: mulai saat kamu sendiri memasang rail
        UseBlockCallback.EVENT.register((player, world, hand, hit) -> {
            if (world.isClientSide() && enabled && mode == Mode.CROSSBOW && step == Step.IDLE
                    && hand == InteractionHand.MAIN_HAND && isRail(player.getItemInHand(hand))) {
                BlockPos clicked = hit.getBlockPos();
                railPos = world.getBlockState(clicked).canBeReplaced() ? clicked : clicked.relative(hit.getDirection());
                step = Step.XBOW_WAIT_RAIL;
                wait = config.stepDelay;
                timeout = 10;
            }
            return InteractionResult.PASS;
        });
    }

    private void tick(Minecraft client) {
        LocalPlayer player = client.player;
        if (player == null || client.gameMode == null || client.level == null) {
            reset();
            return;
        }

        while (toggleKey.consumeClick()) {
            enabled = !enabled;
            reset();
            message(player, "Mode CART PvP: " + (enabled ? "AKTIF (" + mode + ")" : "MATI"));
        }
        while (modeKey.consumeClick()) {
            mode = mode == Mode.BOW ? Mode.CROSSBOW : Mode.BOW;
            config.mode = mode.name();
            saveConfig();
            reset();
            message(player, "Mode: " + mode + (enabled ? "" : " (mod masih MATI)"));
        }

        if (!enabled) return;
        if (client.screen != null) {
            reset();
            return;
        }

        if (step == Step.IDLE) {
            if (mode == Mode.BOW) releaseBow(client, player);
            return;
        }
        if (looking) return;                // tunggu kamera selesai berputar
        if (wait > 0) {
            wait--;
            return;
        }

        switch (step) {
            case BOW_RAIL -> bowRail(client, player);
            case BOW_CART -> {
                placeCart(client, player);
                step = Step.IDLE;
            }
            case XBOW_WAIT_RAIL -> xbowStart(client, player);
            case XBOW_CART -> xbowCart(client, player);
            case XBOW_FIRE -> xbowFire(client, player);
            case XBOW_AIM -> {
                lookAt(Vec3.atBottomCenterOf(railPos).add(0, 0.35, 0));
                step = Step.IDLE;
            }
            default -> step = Step.IDLE;
        }
    }

    // ---------- MODE BOW ----------

    private void releaseBow(Minecraft client, LocalPlayer player) {
        if (!player.isUsingItem() || player.getUsedItemHand() != InteractionHand.MAIN_HAND) return;
        if (!player.getUseItem().is(Items.BOW)) return;
        int held = player.getTicksUsingItem();
        if (held < config.bowDrawTicks) return;
        if (findSlot(player, AutoCartPvP::isRail) < 0 || findSlot(player, s -> s.is(Items.TNT_MINECART)) < 0) {
            message(player, "CART: butuh rail dan TNT minecart di hotbar");
            return;
        }

        BlockHitResult landing = predictLanding(client, player, held);
        client.options.keyUse.setDown(false);
        client.gameMode.releaseUsingItem(player);

        if (landing == null || landing.getDirection() != Direction.UP) {
            message(player, "CART: panah tidak jatuh di atas blok");
            return;
        }
        BlockPos clicked = landing.getBlockPos();
        railPos = client.level.getBlockState(clicked).canBeReplaced() ? clicked : clicked.above();
        Vec3 point = Vec3.atBottomCenterOf(clicked).add(0, 1, 0);
        if (point.distanceTo(player.getEyePosition()) > 4.5) {
            message(player, "CART: jatuhnya terlalu jauh, bidik lebih tinggi");
            return;
        }
        if (railPos.equals(player.blockPosition())) {
            message(player, "CART: panah jatuh di kakimu, dibatalkan");
            return;
        }
        ground = new BlockHitResult(point, Direction.UP, clicked, false);
        lookAt(point);
        step = Step.BOW_RAIL;
        wait = 0;
    }

    /** Simulasi lintasan panah vanilla untuk mencari blok tempat jatuhnya. */
    private BlockHitResult predictLanding(Minecraft client, LocalPlayer player, int held) {
        float pull = held / 20.0f;
        pull = Math.min((pull * pull + pull * 2.0f) / 3.0f, 1.0f);
        Vec3 velocity = player.getViewVector(1.0f).scale(pull * 3.0);
        Vec3 own = player.getDeltaMovement();
        velocity = velocity.add(own.x, player.onGround() ? 0 : own.y, own.z);
        Vec3 pos = player.getEyePosition().add(0, -0.1, 0);

        for (int i = 0; i < 100; i++) {
            Vec3 next = pos.add(velocity);
            BlockHitResult hit = client.level.clip(new ClipContext(pos, next,
                    ClipContext.Block.COLLIDER, ClipContext.Fluid.NONE, player));
            if (hit.getType() == HitResult.Type.BLOCK) return hit;
            pos = next;
            velocity = velocity.scale(0.99).add(0, -0.05, 0);
        }
        return null;
    }

    private void bowRail(Minecraft client, LocalPlayer player) {
        if (!select(player, AutoCartPvP::isRail) || !use(client, player, ground)) {
            step = Step.IDLE;
            return;
        }
        step = Step.BOW_CART;
        wait = config.stepDelay;
    }

    // ---------- MODE CROSSBOW ----------

    private void xbowStart(Minecraft client, LocalPlayer player) {
        if (!isRailAt(client, railPos)) {
            if (--timeout <= 0) step = Step.IDLE;
            return;
        }
        if (findSlot(player, s -> s.is(Items.TNT_MINECART)) < 0
                || findSlot(player, s -> s.is(Items.FLINT_AND_STEEL)) < 0
                || findSlot(player, AutoCartPvP::isLoadedCrossbow) < 0) {
            message(player, "CART: butuh TNT cart, flint and steel, crossbow terisi");
            step = Step.IDLE;
            return;
        }
        // Api dipasang satu blok di depan rail, di sisi kamu
        double dx = player.getX() - (railPos.getX() + 0.5);
        double dz = player.getZ() - (railPos.getZ() + 0.5);
        Direction toPlayer = Math.abs(dx) > Math.abs(dz)
                ? (dx > 0 ? Direction.EAST : Direction.WEST)
                : (dz > 0 ? Direction.SOUTH : Direction.NORTH);
        firePos = railPos.relative(toPlayer);
        if (firePos.equals(player.blockPosition())) {
            message(player, "CART: rail terlalu dekat, pasang minimal 2 blok di depan");
            step = Step.IDLE;
            return;
        }
        step = Step.XBOW_CART;
    }

    private void xbowCart(Minecraft client, LocalPlayer player) {
        if (!placeCart(client, player)) {
            step = Step.IDLE;
            return;
        }
        lookAt(Vec3.atBottomCenterOf(firePos));
        step = Step.XBOW_FIRE;
        wait = config.stepDelay;
    }

    private void xbowFire(Minecraft client, LocalPlayer player) {
        BlockPos below = firePos.below();
        if (!client.level.getBlockState(firePos).canBeReplaced()
                || !client.level.getBlockState(below).isFaceSturdy(client.level, below, Direction.UP)) {
            message(player, "CART: tidak bisa pasang api di depan rail");
            step = Step.IDLE;
            return;
        }
        BlockHitResult hit = new BlockHitResult(Vec3.atBottomCenterOf(firePos), Direction.UP, below, false);
        if (!select(player, s -> s.is(Items.FLINT_AND_STEEL)) || !use(client, player, hit)
                || !(client.level.getBlockState(firePos).getBlock() instanceof BaseFireBlock)) {
            step = Step.IDLE;
            return;
        }
        select(player, AutoCartPvP::isLoadedCrossbow);
        step = Step.XBOW_AIM;
        wait = config.stepDelay;
    }

    // ---------- BANTUAN ----------

    private boolean placeCart(Minecraft client, LocalPlayer player) {
        if (!isRailAt(client, railPos) || !select(player, s -> s.is(Items.TNT_MINECART))) return false;
        return use(client, player,
                new BlockHitResult(Vec3.atCenterOf(railPos), Direction.UP, railPos, false));
    }

    private boolean use(Minecraft client, LocalPlayer player, BlockHitResult hit) {
        InteractionResult result = client.gameMode.useItemOn(player, InteractionHand.MAIN_HAND, hit);
        if (result.consumesAction()) player.swing(InteractionHand.MAIN_HAND);
        return result.consumesAction();
    }

    private void lookAt(Vec3 point) {
        LocalPlayer player = Minecraft.getInstance().player;
        if (player == null) return;
        Vec3 d = point.subtract(player.getEyePosition());
        float yaw = (float) Math.toDegrees(Math.atan2(d.z, d.x)) - 90.0f;
        float pitch = (float) -Math.toDegrees(Math.atan2(d.y, Math.sqrt(d.x * d.x + d.z * d.z)));
        fromYaw = player.getYRot();
        fromPitch = player.getXRot();
        turnYaw = Mth.wrapDegrees(yaw - fromYaw);
        turnPitch = pitch - fromPitch;
        lookStart = System.nanoTime();
        looking = true;
    }

    private void turnCamera(LocalPlayer player) {
        if (!looking || player == null) return;
        float t = (System.nanoTime() - lookStart) / (Math.max(1, config.lookMs) * 1_000_000.0f);
        t = Math.min(t, 1.0f);
        float eased = t * t * (3.0f - 2.0f * t);   // pelan - cepat - pelan
        player.setYRot(fromYaw + turnYaw * eased);
        player.setXRot(fromPitch + turnPitch * eased);
        if (t >= 1.0f) looking = false;
    }

    private void reset() {
        step = Step.IDLE;
        looking = false;
        wait = 0;
    }

    private static boolean isRailAt(Minecraft client, BlockPos pos) {
        return client.level.getBlockState(pos).getBlock() instanceof BaseRailBlock;
    }

    private static boolean isRail(ItemStack stack) {
        return stack.getItem() instanceof BlockItem item && item.getBlock() instanceof BaseRailBlock;
    }

    private static boolean isLoadedCrossbow(ItemStack stack) {
        return stack.is(Items.CROSSBOW) && CrossbowItem.isCharged(stack);
    }

    private static int findSlot(LocalPlayer player, Predicate<ItemStack> match) {
        for (int i = 0; i < 9; i++) {
            if (match.test(player.getInventory().getItem(i))) return i;
        }
        return -1;
    }

    private static boolean select(LocalPlayer player, Predicate<ItemStack> match) {
        int slot = findSlot(player, match);
        if (slot >= 0) player.getInventory().setSelectedSlot(slot);
        return slot >= 0;
    }

    private static void message(LocalPlayer player, String text) {
        player.sendOverlayMessage(Component.literal(text));
    }

    private Path configPath() {
        return FabricLoader.getInstance().getConfigDir().resolve("autocartpvp.json");
    }

    private void loadConfig() {
        try {
            if (Files.exists(configPath())) {
                Config loaded = gson.fromJson(Files.readString(configPath()), Config.class);
                if (loaded != null) config = loaded;
            }
            mode = "CROSSBOW".equals(config.mode) ? Mode.CROSSBOW : Mode.BOW;
        } catch (IOException | RuntimeException e) {
            System.err.println("[AutoCartPvP] Config gagal dibaca: " + e.getMessage());
        }
        saveConfig();
    }

    private void saveConfig() {
        try {
            Files.writeString(configPath(), gson.toJson(config));
        } catch (IOException e) {
            System.err.println("[AutoCartPvP] Config gagal disimpan: " + e.getMessage());
        }
    }
}
