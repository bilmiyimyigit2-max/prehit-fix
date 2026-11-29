package com.example.autoprehit;

import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.command.v2.ClientCommandManager;
import net.fabricmc.fabric.api.client.command.v2.ClientCommandRegistrationCallback;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.client.keybinding.v1.KeyBindingHelper;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.network.ClientPlayNetworkHandler;
import net.minecraft.client.network.ClientPlayerEntity;
import net.minecraft.client.option.KeyBinding;
import net.minecraft.client.util.InputUtil;
import net.minecraft.entity.Entity;
import net.minecraft.entity.player.PlayerEntity;
import net.minecraft.entity.player.PlayerInventory;
import net.minecraft.item.SwordItem;
import net.minecraft.network.packet.c2s.play.UpdateSelectedSlotC2SPacket;
import net.minecraft.text.Text;
import net.minecraft.util.Hand;
import net.minecraft.util.hit.EntityHitResult;
import net.minecraft.util.math.Vec3d;
import org.lwjgl.glfw.GLFW;

import java.util.List;

/**
 * Auto PreHit v1.1
 *
 * Eski sürüm kılıca geçip aynı tick içinde vurup geri dönüyordu. Sunucu kılıcın hasar
 * değerini (attribute) bir sonraki tick'te işlediği için vuruş kılıçla değil elindeki
 * eşyayla (fişek) gidiyordu. Yeni mantık iki aşamalı:
 *   1) Hedef oyuncu yaklaşınca kılıca geç ("pre").
 *   2) Crosshair hitbox'a girince vur ve hemen eski slota dön.
 */
public class AutoPreHitClient implements ClientModInitializer {

    private static final double ARM_RANGE = 6.0;      // bu mesafede kılıca geçer
    private static final double ARM_ANGLE_DOT = 0.9;  // bakış yönüne yakınlık (~25 derece)
    private static final int MIN_ARM_TICKS = 1;       // sunucu kılıcı görsün diye bekleme
    private static final int MAX_ARM_TICKS = 15;      // hedef gelmezse geri dön
    private static final int LOCKOUT_TICKS = 12;      // vuruştan sonra tekrar kurulma bekleme

    private static KeyBinding toggleKey;
    private static boolean enabled = false;
    private static boolean armed = false;
    private static int armedTicks = 0;
    private static int swordSlot = -1;
    private static int prevSlot = -1;
    private static int lockout = 0;

    @Override
    public void onInitializeClient() {
        toggleKey = KeyBindingHelper.registerKeyBinding(new KeyBinding(
                "key.autoprehit.toggle",
                InputUtil.Type.KEYSYM,
                GLFW.GLFW_KEY_R,
                "category.autoprehit"
        ));
        ClientTickEvents.END_CLIENT_TICK.register(AutoPreHitClient::onTick);

        // Klavyesiz cihazlar (telefon/tablet) için: sohbete /autoprehit yazınca aç/kapa.
        ClientCommandRegistrationCallback.EVENT.register((dispatcher, registryAccess) ->
                dispatcher.register(ClientCommandManager.literal("autoprehit").executes(ctx -> {
                    toggle(MinecraftClient.getInstance());
                    return 1;
                })));
    }

    private static void toggle(MinecraftClient client) {
        enabled = !enabled;
        if (!enabled) restoreIfArmed(client);
        armed = false;
        lockout = 0;
        if (client.player != null) {
            client.player.sendMessage(
                    Text.literal("Auto PreHit: " + (enabled ? "AÇIK" : "KAPALI")), true);
        }
    }

    private static void onTick(MinecraftClient client) {
        while (toggleKey.wasPressed()) {
            toggle(client);
        }

        ClientPlayerEntity player = client.player;
        ClientPlayNetworkHandler net = client.getNetworkHandler();
        if (!enabled || player == null || net == null
                || client.world == null || client.interactionManager == null
                || client.currentScreen != null) {
            armed = false;
            return;
        }

        if (lockout > 0) lockout--;
        PlayerInventory inv = player.getInventory();

        if (armed) {
            tickArmed(client, player, net, inv);
            return;
        }

        if (lockout > 0 || player.isUsingItem()) return;
        // Elinde zaten kılıç varsa normal oyun: dokunma.
        if (inv.getStack(inv.selectedSlot).getItem() instanceof SwordItem) return;

        int sword = findBestSword(inv);
        if (sword < 0) return;
        if (!hasTargetInFront(client, player)) return;

        // 1. aşama: kılıca geç ve orada kal.
        armed = true;
        armedTicks = 0;
        prevSlot = inv.selectedSlot;
        swordSlot = sword;
        inv.selectedSlot = sword;
        net.sendPacket(new UpdateSelectedSlotC2SPacket(sword));
    }

    private static void tickArmed(MinecraftClient client, ClientPlayerEntity player,
                                  ClientPlayNetworkHandler net, PlayerInventory inv) {
        armedTicks++;

        // Oyuncu kendisi slot değiştirdiyse karışma.
        if (inv.selectedSlot != swordSlot) {
            armed = false;
            return;
        }

        Entity target = null;
        if (client.crosshairTarget instanceof EntityHitResult hit
                && hit.getEntity() instanceof PlayerEntity p && p.isAlive()) {
            target = p;
        }

        // 2. aşama: hitbox'a girdi -> vur ve eski slota dön.
        if (target != null && armedTicks > MIN_ARM_TICKS) {
            client.interactionManager.attackEntity(player, target);
            player.swingHand(Hand.MAIN_HAND);
            restore(net, inv);
            lockout = LOCKOUT_TICKS;
            return;
        }

        // Hedef kayboldu ya da çok bekledi: eski slota dön.
        if (armedTicks >= MAX_ARM_TICKS || !hasTargetInFront(client, player)) {
            restore(net, inv);
            lockout = 5;
        }
    }

    private static void restore(ClientPlayNetworkHandler net, PlayerInventory inv) {
        inv.selectedSlot = prevSlot;
        net.sendPacket(new UpdateSelectedSlotC2SPacket(prevSlot));
        armed = false;
    }

    private static void restoreIfArmed(MinecraftClient client) {
        if (armed && client.player != null && client.getNetworkHandler() != null) {
            restore(client.getNetworkHandler(), client.player.getInventory());
        }
    }

    private static boolean hasTargetInFront(MinecraftClient client, ClientPlayerEntity player) {
        Vec3d eye = player.getEyePos();
        Vec3d look = player.getRotationVec(1.0f);
        List<PlayerEntity> nearby = client.world.getEntitiesByClass(
                PlayerEntity.class,
                player.getBoundingBox().expand(ARM_RANGE),
                e -> e != player && e.isAlive() && !e.isSpectator());
        for (PlayerEntity e : nearby) {
            Vec3d to = e.getBoundingBox().getCenter().subtract(eye);
            double dist = to.length();
            if (dist > ARM_RANGE || dist < 1.0e-6) continue;
            if (look.dotProduct(to.multiply(1.0 / dist)) >= ARM_ANGLE_DOT) return true;
        }
        return false;
    }

    private static int findBestSword(PlayerInventory inv) {
        int best = -1;
        float bestDamage = -1f;
        for (int i = 0; i < 9; i++) {
            if (inv.getStack(i).getItem() instanceof SwordItem sword
                    && sword.getAttackDamage() > bestDamage) {
                bestDamage = sword.getAttackDamage();
                best = i;
            }
        }
        return best;
    }
    }
