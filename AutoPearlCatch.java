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
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.item.Items;
import net.minecraft.world.phys.Vec3;
import org.lwjgl.glfw.GLFW;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashSet;
import java.util.Set;

public class AutoPearlCatch implements ClientModInitializer {

    static class Config {
        int lookMs = 150;      // lama kamera berputar (milidetik)
        int leadTicks = 1;     // kompensasi lag, naikkan kalau main di server
    }

    private enum Step { IDLE, FIND_PEARL, AIMING }

    private final Gson gson = new GsonBuilder().setPrettyPrinting().create();
    private Config config = new Config();
    private KeyMapping toggleKey;
    private boolean enabled = false;

    private Step step = Step.IDLE;
    private int timeout = 0;
    private int returnTicks = 0;
    private int previousSlot = 0;
    private Entity pearl;
    private final Set<Integer> oldPearls = new HashSet<>();

    private boolean looking = false;
    private long lookStart;
    private float fromYaw, fromPitch, turnYaw, turnPitch;

    @Override
    public void onInitializeClient() {
        loadConfig();
        toggleKey = KeyMappingHelper.registerKeyMapping(new KeyMapping(
                "key.autopearlcatch.toggle", InputConstants.Type.KEYSYM, GLFW.GLFW_KEY_G, Keys.CATEGORY));
        ClientTickEvents.END_CLIENT_TICK.register(this::tick);
        // Kamera digerakkan tiap frame supaya halus
        LevelRenderEvents.END_MAIN.register(context -> turnCamera(Minecraft.getInstance().player));

        // Mulai saat kamu sendiri melempar ender pearl
        UseItemCallback.EVENT.register((player, level, hand) -> {
            if (level.isClientSide() && enabled && step == Step.IDLE
                    && player.getItemInHand(hand).is(Items.ENDER_PEARL)) {
                Minecraft client = Minecraft.getInstance();
                oldPearls.clear();
                for (Entity entity : client.level.entitiesForRendering()) {
                    if (entity.getType() == EntityType.ENDER_PEARL) oldPearls.add(entity.getId());
                }
                previousSlot = client.player.getInventory().getSelectedSlot();
                step = Step.FIND_PEARL;
                timeout = 10;
            }
            return InteractionResult.PASS;
        });
    }

    private void tick(Minecraft client) {
        LocalPlayer player = client.player;
        if (player == null || client.level == null || client.gameMode == null) {
            reset();
            return;
        }

        while (toggleKey.consumeClick()) {
            enabled = !enabled;
            reset();
            message(player, "Auto Pearl Catch: " + (enabled ? "AKTIF" : "MATI"));
        }

        if (!enabled) return;
        if (client.screen != null) {
            reset();
            return;
        }

        if (returnTicks > 0 && --returnTicks == 0) {
            player.getInventory().setSelectedSlot(previousSlot);
        }

        if (step == Step.FIND_PEARL) findPearl(client, player);
        else if (step == Step.AIMING && !looking) throwWindCharge(client, player);
    }

    private void findPearl(Minecraft client, LocalPlayer player) {
        for (Entity entity : client.level.entitiesForRendering()) {
            if (entity.getType() != EntityType.ENDER_PEARL || oldPearls.contains(entity.getId())) continue;
            if (entity.tickCount > 4 || entity.position().distanceTo(player.getEyePosition()) > 8) continue;

            pearl = entity;
            int turnTicks = (config.lookMs + 49) / 50;
            Vec3 direction = solve(player, turnTicks + config.leadTicks);
            if (direction == null) {
                message(player, "Pearl tidak terkejar, lempar lebih ke atas");
                step = Step.IDLE;
                return;
            }
            lookAlong(player, direction);
            step = Step.AIMING;
            return;
        }
        if (--timeout <= 0) step = Step.IDLE;
    }

    private void throwWindCharge(Minecraft client, LocalPlayer player) {
        step = Step.IDLE;
        if (pearl.isRemoved()) return;

        // Hitung ulang dengan posisi pearl terbaru
        Vec3 direction = solve(player, config.leadTicks);
        if (direction == null) {
            message(player, "Pearl sudah tidak terkejar");
            return;
        }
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
        if (client.gameMode.useItem(player, InteractionHand.MAIN_HAND).consumesAction()) {
            player.swing(InteractionHand.MAIN_HAND);
        }
        // Balik ke slot pearl beberapa tick kemudian supaya perpindahannya terlihat
        returnTicks = 3;
    }

    /** Arah lempar wind charge supaya bertemu pearl, atau null kalau tidak bisa. */
    private Vec3 solve(LocalPlayer player, int delay) {
        Vec3 position = pearl.position().add(0, 0.125, 0);
        Vec3 velocity = pearl.getDeltaMovement();
        for (int i = 0; i < delay; i++) {
            velocity = velocity.add(0, -0.03, 0).scale(0.99);
            position = position.add(velocity);
        }
        Vec3 start = player.getEyePosition();
        Vec3 own = player.getDeltaMovement();
        own = new Vec3(own.x, player.onGround() ? 0 : own.y, own.z);

        for (int tick = 1; tick <= 60; tick++) {
            velocity = velocity.add(0, -0.03, 0).scale(0.99);
            Vec3 next = position.add(velocity);
            // Dicek per 0,1 tick supaya bidikannya lebih teliti
            for (int part = 1; part <= 10; part++) {
                double time = tick - 1 + part / 10.0;
                Vec3 target = position.add(velocity.scale(part / 10.0));
                Vec3 needed = target.subtract(start).scale(1.0 / time).subtract(own);
                if (time >= 1 && needed.length() <= 1.5) return needed.normalize();
            }
            position = next;
        }
        return null;
    }

    private static float yawOf(Vec3 d) {
        return (float) Math.toDegrees(Math.atan2(d.z, d.x)) - 90.0f;
    }

    private static float pitchOf(Vec3 d) {
        return (float) -Math.toDegrees(Math.atan2(d.y, Math.sqrt(d.x * d.x + d.z * d.z)));
    }

    private void lookAlong(LocalPlayer player, Vec3 direction) {
        fromYaw = player.getYRot();
        fromPitch = player.getXRot();
        turnYaw = Mth.wrapDegrees(yawOf(direction) - fromYaw);
        turnPitch = pitchOf(direction) - fromPitch;
        lookStart = System.nanoTime();
        looking = true;
    }

    private void turnCamera(LocalPlayer player) {
        if (!looking || player == null) return;
        float t = (System.nanoTime() - lookStart) / (Math.max(1, config.lookMs) * 1_000_000.0f);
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
