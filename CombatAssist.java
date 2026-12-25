package com.cartpvp;

import com.mojang.blaze3d.platform.InputConstants;
import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.client.keymapping.v1.KeyMappingHelper;
import net.fabricmc.fabric.api.event.client.player.ClientPreAttackCallback;
import net.minecraft.client.KeyMapping;
import net.minecraft.client.Minecraft;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.network.chat.Component;
import net.minecraft.tags.ItemTags;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.phys.EntityHitResult;
import org.lwjgl.glfw.GLFW;

import java.util.function.Predicate;

/** Shield breaker dan attribute swap, jalan saat kamu klik serang. */
public class CombatAssist implements ClientModInitializer {

    private KeyMapping shieldKey;
    private KeyMapping swapKey;
    private boolean shieldBreaker = false;
    private boolean attributeSwap = false;

    private int returnSlot = -1;
    private int returnTicks = 0;

    @Override
    public void onInitializeClient() {
        shieldKey = KeyMappingHelper.registerKeyMapping(new KeyMapping(
                "key.autocartpvp.shield", InputConstants.Type.KEYSYM, GLFW.GLFW_KEY_H, Keys.CATEGORY));
        swapKey = KeyMappingHelper.registerKeyMapping(new KeyMapping(
                "key.autocartpvp.swap", InputConstants.Type.KEYSYM, GLFW.GLFW_KEY_J, Keys.CATEGORY));
        ClientTickEvents.END_CLIENT_TICK.register(this::tick);
        ClientPreAttackCallback.EVENT.register(this::preAttack);
    }

    private void tick(Minecraft client) {
        LocalPlayer player = client.player;
        if (player == null) {
            returnSlot = -1;
            return;
        }
        while (shieldKey.consumeClick()) {
            shieldBreaker = !shieldBreaker;
            message(player, "Shield Breaker: " + (shieldBreaker ? "AKTIF" : "MATI"));
        }
        while (swapKey.consumeClick()) {
            attributeSwap = !attributeSwap;
            message(player, "Attribute Swap: " + (attributeSwap ? "AKTIF" : "MATI"));
        }
        if (returnSlot >= 0 && --returnTicks <= 0) {
            player.getInventory().setSelectedSlot(returnSlot);
            returnSlot = -1;
        }
    }

    /** Dipanggil sebelum serangan vanilla. Selalu return false supaya serangan tetap jalan. */
    private boolean preAttack(Minecraft client, LocalPlayer player, int clickCount) {
        if (clickCount == 0 || returnSlot >= 0 || client.gameMode == null) return false;
        if (!(client.hitResult instanceof EntityHitResult hit)
                || !(hit.getEntity() instanceof LivingEntity target)) return false;

        int original = player.getInventory().getSelectedSlot();
        ItemStack held = player.getMainHandItem();
        int mace = findSlot(player, s -> s.is(Items.MACE));

        if (shieldBreaker && target instanceof Player enemy && enemy.isBlocking()) {
            int axe = findSlot(player, s -> s.is(ItemTags.AXES));
            if (axe < 0) return false;
            player.getInventory().setSelectedSlot(axe);
            // Stun slam: kapak dulu, lalu mace di tick yang sama kalau sedang jatuh
            if (mace >= 0 && player.fallDistance > 1.5) {
                client.gameMode.attack(player, target);
                player.swing(InteractionHand.MAIN_HAND);
                player.getInventory().setSelectedSlot(mace);
            }
            scheduleReturn(original);
        } else if (attributeSwap && mace >= 0 && held.is(ItemTags.SWORDS)) {
            // Pukul dengan atribut pedang, efek enchant dari mace
            player.getInventory().setSelectedSlot(mace);
            scheduleReturn(original);
        }
        return false;
    }

    private void scheduleReturn(int slot) {
        returnSlot = slot;
        returnTicks = 2;
    }

    private static int findSlot(LocalPlayer player, Predicate<ItemStack> match) {
        for (int i = 0; i < 9; i++) {
            if (match.test(player.getInventory().getItem(i))) return i;
        }
        return -1;
    }

    private static void message(LocalPlayer player, String text) {
        player.sendOverlayMessage(Component.literal(text));
    }
}
