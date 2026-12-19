package com.portablestorage.client.gui;

import com.portablestorage.config.ModConfig;

import net.minecraft.ChatFormatting;
import net.minecraft.network.chat.Component;
import net.minecraft.world.entity.player.Player;

/**
 * 调试仪表 HUD 的语言选择。
 *
 * <p>为什么仪表需要独立的语言开关：调试时经常需要在“中文界面 + 英文日志”之间对照，
 * 而把整个游戏切语言太重。这里只影响这块调试 HUD。
 *
 * <p>默认跟随游戏语言；右键仪表后改为手动模式，并写入客户端配置，下次启动仍保持。
 */
public final class WarehouseMeterLanguage {
    private WarehouseMeterLanguage() {
    }

    /** 当前是否使用中文。未手动切换过时跟随游戏语言。 */
    public static boolean chinese() {
        if (ModConfig.debugHudLanguageOverridden) {
            return ModConfig.debugHudChinese;
        }
        // Minecraft.getLanguageManager().getSelected() 在部分版本会返回 null，这里用国家/语言码兜底。
        String code = net.minecraft.client.Minecraft.getInstance().getLanguageManager().getSelected();
        return code != null && code.startsWith("zh");
    }

    /** 右键切换：中文 -> 跟随游戏语言 -> 中文 ... 并在聊天栏提示当前状态。 */
    public static void toggle(Player player) {
        boolean next = !chinese();
        ModConfig.debugHudChinese = next;
        ModConfig.debugHudLanguageOverridden = true;
        ModConfig.save();
        if (player != null) {
            // 用聊天栏而不是动作栏：HUD 已经在屏幕上占了一片区域，动作栏容易被它盖住。
            player.sendSystemMessage(Component
                    .translatable("item.portablestorage.debug.meter.lang",
                            next ? Component.translatable("item.portablestorage.debug.meter.lang.chinese")
                                    : Component.translatable("item.portablestorage.debug.meter.lang.auto"))
                    .withStyle(ChatFormatting.AQUA));
        }
    }

    /** 取一条 HUD 文案：中文模式用 {@code zh}，否则用 {@code en}。 */
    public static String pick(String zh, String en) {
        return chinese() ? zh : en;
    }
}