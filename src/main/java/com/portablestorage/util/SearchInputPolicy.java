package com.portablestorage.util;

public final class SearchInputPolicy {
    /**
     * 26.x 起 KeyEvent.key() 使用 SDL 扫描码（SDL_KeyboardEvent.scancode），
     * Escape 的扫描码为 41，不再是旧版 GLFW 的 256。
     */
    public static final int ESCAPE_KEY = 41;
    public static final int RIGHT_MOUSE_BUTTON = 1;

    public enum KeyAction {
        IGNORE,
        UNFOCUS,
        FORWARD_AND_CONSUME
    }

    private SearchInputPolicy() {
    }

    public static KeyAction resolveKeyAction(boolean visible, boolean active, boolean focused, int keyCode) {
        if (!visible || !active || !focused) {
            return KeyAction.IGNORE;
        }
        return keyCode == ESCAPE_KEY ? KeyAction.UNFOCUS : KeyAction.FORWARD_AND_CONSUME;
    }

    public static boolean shouldClearAndFocus(boolean visible, boolean active, boolean mouseOver, int button) {
        return visible && active && mouseOver && button == RIGHT_MOUSE_BUTTON;
    }

    public static boolean shouldUnfocusOnClickOutside(boolean visible, boolean active, boolean focused, boolean mouseOver) {
        return visible && active && focused && !mouseOver;
    }

    /**
     * 搜索框聚焦时，按键必须先交给搜索框处理，ESC 取消焦点，其他按键作为文本输入消费，
     * 不能被仓库快捷键（折叠/展开等）或屏幕快捷键抢先消费。
     */
    public static boolean searchTakesKeyPrecedence(boolean visible, boolean active, boolean focused) {
        return visible && active && focused;
    }
}
