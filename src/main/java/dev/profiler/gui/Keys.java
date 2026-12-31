package dev.profiler.gui;

import com.mojang.blaze3d.platform.InputConstants;
import dev.profiler.PlayerProfilerMod;
import dev.profiler.data.PlayerProfile;
import dev.profiler.ui.Text;
import net.fabricmc.fabric.api.client.keymapping.v1.KeyMappingHelper;
import net.minecraft.ChatFormatting;
import net.minecraft.client.KeyMapping;
import net.minecraft.client.Minecraft;
import net.minecraft.client.player.AbstractClientPlayer;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.Identifier;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;

import java.util.Optional;

/**
 * Two keys under Options > Controls > Player Profiler, both unbound by default (a mod that takes a key you
 * already use breaks something on first launch): open the main screen, open the profile of the player
 * you are looking at.
 */
public final class Keys {
    private Keys() {}

    private static KeyMapping openGui, lookAt;

    public static void register() {
        KeyMapping.Category cat = KeyMapping.Category.register(Identifier.fromNamespaceAndPath("player-profiler", "main"));
        openGui = KeyMappingHelper.registerKeyMapping(new KeyMapping("key.player-profiler.open_gui", InputConstants.Type.KEYBOARD, InputConstants.UNKNOWN.getValue(), cat));
        lookAt = KeyMappingHelper.registerKeyMapping(new KeyMapping("key.player-profiler.look_at", InputConstants.Type.KEYBOARD, InputConstants.UNKNOWN.getValue(), cat));
    }

    /** Client thread, every tick. */
    public static void tick(Minecraft mc) {
        if (openGui == null) return;
        while (openGui.consumeClick()) mc.gui.setScreen(new ProfilerScreen(null));
        while (lookAt.consumeClick()) {
            Player t = target(mc, 4.0);
            if (t == null) {
                PlayerProfilerMod.say(Text.prefix().append(Component.literal("no player under your crosshair").withStyle(ChatFormatting.GRAY)));
                continue;
            }
            PlayerProfile p = PlayerProfilerMod.store().get(t.getUUID().toString());
            if (p == null) {
                PlayerProfilerMod.say(Text.prefix().append(Component.literal("nothing recorded for " + t.getGameProfile().name() + " yet").withStyle(ChatFormatting.GRAY)));
                continue;
            }
            mc.gui.setScreen(new PlayerScreen(null, p));
        }
    }

    /** Nearest player whose hitbox, padded by a few degrees, the view ray hits (up to 96 blocks). */
    static Player target(Minecraft mc, double degrees) {
        if (mc.level == null || mc.player == null) return null;
        Vec3 eye = mc.player.getEyePosition();
        Vec3 end = eye.add(mc.player.getViewVector(1f).normalize().scale(96));
        double tan = Math.tan(Math.toRadians(degrees));
        Player best = null;
        double bestD = Double.MAX_VALUE;
        for (AbstractClientPlayer c : mc.level.players()) {
            if (c == mc.player || c.isRemoved() || c.isSpectator()) continue;
            AABB box = c.getBoundingBox();
            double dist = box.getCenter().distanceTo(eye);
            if (dist > 96) continue;
            AABB pad = box.inflate(Math.max(0.05, dist * tan));
            double d;
            if (pad.contains(eye)) d = dist * dist;
            else {
                Optional<Vec3> hit = pad.clip(eye, end);
                if (hit.isEmpty()) continue;
                d = hit.get().distanceToSqr(eye);
            }
            if (d < bestD) { bestD = d; best = c; }
        }
        return best;
    }
}
