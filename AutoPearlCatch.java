package com.cartpvp;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.mojang.blaze3d.platform.InputConstants;
import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.client.keymapping.v1.KeyMappingHelper;
import net.fabricmc.fabric.api.client.rendering.v1.level.LevelRenderEvents;
import net.fabricmc.fabric.api.event.player.UseItemCallback;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.client.KeyMapping;
import net.minecraft.client.Minecraft;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.network.chat.Component;
import net.minecraft.util.Mth;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.InteractionResult;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.ClipContext;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.HitResult;
import net.minecraft.world.phys.Vec3;
import org.lwjgl.glfw.GLFW;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;

public class AutoPearlCatch implements ClientModInitializer {

    static class Config {
        int catchDelayTicks = 1;   // jeda pearl -> wind charge (1 = paling cepat)
        int catchTurnMs = 45;      // putaran kamera saat pearl catch
        int smartTurnMs = 90;      // putaran kamera saat smart pearl
        int targetLeadTicks = 2;   // kompensasi lag posisi lawan
        double smartRange = 30.0;  // jarak maksimal mendeteksi lawan
    }

    private enum Step { IDLE, CATCH, SMART }

    private final Gson gson = new GsonBuilder().setPrettyPrinting().create();
    private Config config = new Config();
    private KeyMapping toggleKey;
    private boolean enabled = false;

    private Step step = Step.IDLE;
    private int wait = 0;
    private int returnTicks = 0;
    private int previousSlot = 0;
    private Vec3 pearlStart;
    private Vec3 pearlVelocity;
    private boolean throwing = false;   // true saat mod sendiri yang melempar
    private Player target;
    private final Map<Integer, Vec3> lastPositions = new HashMap<>();
    private final Map<Integer, Vec3> motions = new HashMap<>();

    private boolean looking = false;
    private long lookStart;
    private int turnMs = 90;
    private float fromYaw, fromPitch, turnYaw, turnPitch;

    @Override
    public void onInitializeClient() {
        loadConfig();
        toggleKey = KeyMappingHelper.registerKeyMapping(new KeyMapping(
                "key.autopearlcatch.toggle", InputConstants.Type.KEYSYM, GLFW.GLFW_KEY_G, Keys.CATEGORY));
        ClientTickEvents.END_CLIENT_TICK.register(this::tick);
        // Kamera digerakkan tiap frame supaya halus
        LevelRenderEvents.END_MAIN.register(context -> turnCamera(Minecraft.getInstance().player));

        // Pearl catch: mulai saat kamu sendiri melempar ender pearl
        UseItemCallback.EVENT.register((player, level, hand) -> {
            ItemStack stack = player.getItemInHand(hand);
            LocalPlayer self = Minecraft.getInstance().player;
            if (level.isClientSide() && enabled && !throwing && step == Step.IDLE && player == self
                    && stack.is(Items.ENDER_PEARL) && !self.getCooldowns().isOnCooldown(stack)
                    && aimedPlayer(Minecraft.getInstance(), self) == null) {
                // Lintasan pearl dihitung langsung dari arah pandang, tidak menunggu pearl muncul
                pearlStart = self.getEyePosition().add(0, -0.1, 0);
                pearlVelocity = self.getViewVector(1.0f).scale(1.5).add(ownMotion(self));
                previousSlot = self.getInventory().getSelectedSlot();
                Vec3 direction = solveCatch(self, config.catchDelayTicks);
                if (direction == null) {
                    message(self, "Pearl tidak terkejar, lempar ke atas (sekitar 45 derajat)");
                } else {
                    lookAlong(self, direction, config.catchTurnMs);
                    step = Step.CATCH;
                    wait = config.catchDelayTicks + 1;   // +1: akhir tick lemparan ikut terhitung
                }
            }
            return InteractionResult.PASS;
        });
    }

    private void tick(Minecraft client) {
        LocalPlayer player = client.player;
        if (player == null || client.level == null || client.gameMode == null) {
            reset();
            lastPositions.clear();
            motions.clear();
            return;
        }

        while (toggleKey.consumeClick()) {
            enabled = !enabled;
            reset();
            message(player, "Auto Pearl Catch + Smart Pearl: " + (enabled ? "AKTIF" : "MATI"));
        }

        trackPlayers(client);

        if (!enabled) return;
        if (client.screen != null) {
            reset();
            return;
        }

        if (returnTicks > 0 && --returnTicks == 0) {
            player.getInventory().setSelectedSlot(previousSlot);
        }

        switch (step) {
            case IDLE -> findTarget(client, player);
            // Tepat catchDelayTicks setelah pearl dilempar
            case CATCH -> {
                if (--wait <= 0) throwWindCharge(client, player);
            }
            case SMART -> {
                if (!looking) throwSmartPearl(client, player);
            }
        }
    }

    // ---------- PEARL CATCH ----------

    private void throwWindCharge(Minecraft client, LocalPlayer player) {
        step = Step.IDLE;
        looking = false;
        Vec3 direction = solveCatch(player, config.catchDelayTicks);
        if (direction == null) return;
        int slot = -1;
        for (int i = 0; i < 9; i++) {
            if (player.getInventory().getItem(i).is(Items.WIND_CHARGE)) {
                slot = i;
                break;
            }
        }
        if (slot < 0) {
            message(player, "Tidak ada wind charge di hotbar");
            return;
        }
        player.setYRot(yawOf(direction));
        player.setXRot(pitchOf(direction));
        player.getInventory().setSelectedSlot(slot);
        use(client, player);
        returnTicks = 2;
    }

    /** Arah wind charge (dilempar `delay` tick setelah pearl) supaya bertemu pearl secepat mungkin. */
    private Vec3 solveCatch(LocalPlayer player, int delay) {
        Vec3 position = pearlStart;
        Vec3 velocity = pearlVelocity;
        Vec3 start = player.getEyePosition();
        Vec3 own = ownMotion(player);

        for (int tick = 1; tick <= 60; tick++) {
            velocity = velocity.add(0, -0.03, 0).scale(0.99);
            for (int part = 1; part <= 20; part++) {
                double time = tick - 1 + part / 20.0;
                double flight = time - delay;
                if (flight < 1) continue;
                Vec3 point = position.add(velocity.scale(part / 20.0));
                Vec3 needed = point.subtract(start).scale(1.0 / flight).subtract(own);
                if (needed.length() <= 1.5) return needed.normalize();
            }
            position = position.add(velocity);
        }
        return null;
    }

    // ---------- SMART PEARL ----------

    /** Catat gerakan asli pemain lain (selisih posisi tiap tick). */
    private void trackPlayers(Minecraft client) {
        for (Player other : client.level.players()) {
            Vec3 last = lastPositions.put(other.getId(), other.position());
            if (last != null) motions.put(other.getId(), other.position().subtract(last));
        }
    }

    private void findTarget(Minecraft client, LocalPlayer player) {
        ItemStack held = player.getMainHandItem();
        if (!held.is(Items.ENDER_PEARL) || player.getCooldowns().isOnCooldown(held)) return;

        Player found = aimedPlayer(client, player);
        // Hanya lawan yang benar-benar di udara
        if (found == null || found.onGround()
                || !client.level.noCollision(found, found.getBoundingBox().move(0, -0.6, 0))) return;

        target = found;
        int turnTicks = (config.smartTurnMs + 49) / 50;
        Vec3 direction = solveTarget(client, player, turnTicks);
        if (direction == null) return;
        previousSlot = player.getInventory().getSelectedSlot();
        lookAlong(player, direction, config.smartTurnMs);
        step = Step.SMART;
    }

    /** Pemain lain yang hitbox-nya kena crosshair (tidak terhalang blok). */
    private Player aimedPlayer(Minecraft client, LocalPlayer player) {
        Vec3 eye = player.getEyePosition();
        Vec3 end = eye.add(player.getViewVector(1.0f).scale(config.smartRange));
        HitResult wall = client.level.clip(new ClipContext(eye, end,
                ClipContext.Block.COLLIDER, ClipContext.Fluid.NONE, player));
        double best = wall.getType() == HitResult.Type.MISS
                ? config.smartRange : wall.getLocation().distanceTo(eye);
        Player found = null;
        for (Player other : client.level.players()) {
            if (other == player || !other.isAlive() || other.isSpectator()) continue;
            var hit = other.getBoundingBox().inflate(0.1).clip(eye, end);
            if (hit.isPresent() && hit.get().distanceTo(eye) < best) {
                best = hit.get().distanceTo(eye);
                found = other;
            }
        }
        return found;
    }

    private void throwSmartPearl(Minecraft client, LocalPlayer player) {
        step = Step.IDLE;
        if (!target.isAlive() || !player.getMainHandItem().is(Items.ENDER_PEARL)) return;
        // Hitung ulang dengan posisi lawan terbaru
        Vec3 direction = solveTarget(client, player, 0);
        if (direction == null) return;
        player.setYRot(yawOf(direction));
        player.setXRot(pitchOf(direction));
        use(client, player);
    }

    /** Arah pearl supaya mengenai badan lawan yang sedang jatuh. */
    private Vec3 solveTarget(Minecraft client, LocalPlayer player, int delay) {
        AABB box = target.getBoundingBox();
        Vec3 motion = motions.getOrDefault(target.getId(), Vec3.ZERO);
        double vertical = motion.y;
        for (int i = 0; i < delay + config.targetLeadTicks; i++) {
            vertical = (vertical - 0.08) * 0.98;
            box = fall(client, box, motion.x, vertical, motion.z);
        }

        Vec3 start = player.getEyePosition().add(0, -0.1, 0);
        Vec3 own = ownMotion(player);
        double travel = 0;      // jarak tempuh per 1 satuan kecepatan awal
        double factor = 1;
        double gravitySpeed = 0;
        double drop = 0;        // turunnya pearl karena gravitasi

        for (int tick = 1; tick <= 50; tick++) {
            vertical = (vertical - 0.08) * 0.98;
            AABB next = fall(client, box, motion.x, vertical, motion.z);
            double previousTravel = travel;
            double previousDrop = drop;
            factor *= 0.99;
            travel += factor;
            gravitySpeed = (gravitySpeed + 0.03) * 0.99;
            drop += gravitySpeed;

            for (int part = 1; part <= 20; part++) {
                double f = part / 20.0;
                Vec3 point = box.getCenter().lerp(next.getCenter(), f);
                double s = previousTravel + (travel - previousTravel) * f;
                double g = previousDrop + (drop - previousDrop) * f;
                Vec3 needed = point.subtract(start).add(0, g, 0).scale(1.0 / s).subtract(own);
                if (needed.length() <= 1.5) return needed.normalize();
            }
            box = next;
        }
        return null;
    }

    /** Geser hitbox lawan satu tick, berhenti di lantai. */
    private static AABB fall(Minecraft client, AABB box, double x, double y, double z) {
        AABB next = box.move(x, y, z);
        if (client.level.noCollision(next)) return next;
        return box.move(x, 0, z);
    }

    // ---------- BANTUAN ----------

    private void use(Minecraft client, LocalPlayer player) {
        throwing = true;
        if (client.gameMode.useItem(player, InteractionHand.MAIN_HAND).consumesAction()) {
            player.swing(InteractionHand.MAIN_HAND);
        }
        throwing = false;
    }

    private static Vec3 ownMotion(LocalPlayer player) {
        Vec3 motion = player.getDeltaMovement();
        return new Vec3(motion.x, player.onGround() ? 0 : motion.y, motion.z);
    }

    private static float yawOf(Vec3 d) {
        return (float) Math.toDegrees(Math.atan2(d.z, d.x)) - 90.0f;
    }

    private static float pitchOf(Vec3 d) {
        return (float) -Math.toDegrees(Math.atan2(d.y, Math.sqrt(d.x * d.x + d.z * d.z)));
    }

    private void lookAlong(LocalPlayer player, Vec3 direction, int milliseconds) {
        fromYaw = player.getYRot();
        fromPitch = player.getXRot();
        turnYaw = Mth.wrapDegrees(yawOf(direction) - fromYaw);
        turnPitch = pitchOf(direction) - fromPitch;
        turnMs = milliseconds;
        lookStart = System.nanoTime();
        looking = true;
    }

    private void turnCamera(LocalPlayer player) {
        if (!looking || player == null) return;
        float t = (System.nanoTime() - lookStart) / (Math.max(1, turnMs) * 1_000_000.0f);
        t = Math.min(t, 1.0f);
        float eased = t * t * (3.0f - 2.0f * t);
        player.setYRot(fromYaw + turnYaw * eased);
        player.setXRot(fromPitch + turnPitch * eased);
        if (t >= 1.0f) looking = false;
    }

    private void reset() {
        step = Step.IDLE;
        looking = false;
        returnTicks = 0;
    }

    private static void message(LocalPlayer player, String text) {
        player.sendOverlayMessage(Component.literal(text));
    }

    private void loadConfig() {
        Path path = FabricLoader.getInstance().getConfigDir().resolve("autopearlcatch.json");
        try {
            if (Files.exists(path)) {
                Config loaded = gson.fromJson(Files.readString(path), Config.class);
                if (loaded != null) config = loaded;
            } else {
                Files.writeString(path, gson.toJson(config));
            }
        } catch (IOException | RuntimeException e) {
            System.err.println("[AutoPearlCatch] Config gagal dibaca: " + e.getMessage());
        }
    }
}
