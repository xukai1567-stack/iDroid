// SPDX-License-Identifier: GPL-3.0-or-later

package io.github.xukai1567.idroid;

public final class MacKeyMapTest {
    private static void check(boolean cond, String msg) {
        if (!cond) throw new AssertionError(msg);
    }

    private static void checkEq(int actual, int expected, String msg) {
        if (actual != expected) {
            throw new AssertionError(msg + ": expected 0x" + Integer.toHexString(expected)
                    + " got 0x" + Integer.toHexString(actual));
        }
    }

    public static void main(String[] args) {
        // Letters A..Z (29..54) -> 0x04..0x1D
        checkEq(MacKeyMap.androidKeyCodeToHid(29), 0x04, "A");
        checkEq(MacKeyMap.androidKeyCodeToHid(54), 0x1D, "Z");

        // Digits 1..9 (8..16) -> 0x1E..0x26, 0 (7) -> 0x27
        checkEq(MacKeyMap.androidKeyCodeToHid(8), 0x1E, "1");
        checkEq(MacKeyMap.androidKeyCodeToHid(16), 0x26, "9");
        checkEq(MacKeyMap.androidKeyCodeToHid(7), 0x27, "0");

        // F1..F12 (131..142) -> 0x3A..0x45, F13..F24 (326..337) -> 0x68..0x73
        checkEq(MacKeyMap.androidKeyCodeToHid(131), 0x3A, "F1");
        checkEq(MacKeyMap.androidKeyCodeToHid(142), 0x45, "F12");
        checkEq(MacKeyMap.androidKeyCodeToHid(326), MacKeyMap.HID_F13, "F13");
        checkEq(MacKeyMap.androidKeyCodeToHid(337), MacKeyMap.HID_F13 + 11, "F24");

        // Numpad
        checkEq(MacKeyMap.androidKeyCodeToHid(143), MacKeyMap.HID_NUM_LOCK, "NumLock");
        checkEq(MacKeyMap.androidKeyCodeToHid(144), MacKeyMap.HID_KP_0, "Numpad 0");
        checkEq(MacKeyMap.androidKeyCodeToHid(145), MacKeyMap.HID_KP_1, "Numpad 1");
        checkEq(MacKeyMap.androidKeyCodeToHid(153), MacKeyMap.HID_KP_1 + 8, "Numpad 9");
        checkEq(MacKeyMap.androidKeyCodeToHid(154), MacKeyMap.HID_KP_DIVIDE, "Numpad /");
        checkEq(MacKeyMap.androidKeyCodeToHid(155), MacKeyMap.HID_KP_MULTIPLY, "Numpad *");
        checkEq(MacKeyMap.androidKeyCodeToHid(156), MacKeyMap.HID_KP_SUBTRACT, "Numpad -");
        checkEq(MacKeyMap.androidKeyCodeToHid(157), MacKeyMap.HID_KP_ADD, "Numpad +");
        checkEq(MacKeyMap.androidKeyCodeToHid(158), MacKeyMap.HID_KP_DOT, "Numpad .");
        checkEq(MacKeyMap.androidKeyCodeToHid(159), MacKeyMap.HID_KP_COMMA, "Numpad ,");
        checkEq(MacKeyMap.androidKeyCodeToHid(160), MacKeyMap.HID_RETURN, "Numpad Enter");
        checkEq(MacKeyMap.androidKeyCodeToHid(161), MacKeyMap.HID_KP_EQUALS, "Numpad =");

        // System / extended keys
        checkEq(MacKeyMap.androidKeyCodeToHid(124), MacKeyMap.HID_INSERT, "Insert");
        checkEq(MacKeyMap.androidKeyCodeToHid(120), MacKeyMap.HID_SYSRQ, "SysRq");
        checkEq(MacKeyMap.androidKeyCodeToHid(116), MacKeyMap.HID_SCROLL_LOCK, "ScrollLock");
        checkEq(MacKeyMap.androidKeyCodeToHid(121), MacKeyMap.HID_PAUSE, "Pause/Break");
        checkEq(MacKeyMap.androidKeyCodeToHid(82), MacKeyMap.HID_MENU, "Menu");

        // JIS keycodes
        checkEq(MacKeyMap.androidKeyCodeToHid(217), MacKeyMap.HID_JIS_RO, "KEYCODE_RO");
        checkEq(MacKeyMap.androidKeyCodeToHid(215), MacKeyMap.HID_JIS_KANA_HIRAGANA, "KEYCODE_KATAKANA_HIRAGANA");
        checkEq(MacKeyMap.androidKeyCodeToHid(216), MacKeyMap.HID_JIS_YEN, "KEYCODE_YEN");
        checkEq(MacKeyMap.androidKeyCodeToHid(214), MacKeyMap.HID_LANG1_KANA, "KEYCODE_HENKAN");
        checkEq(MacKeyMap.androidKeyCodeToHid(218), MacKeyMap.HID_LANG1_KANA, "KEYCODE_KANA");
        checkEq(MacKeyMap.androidKeyCodeToHid(213), MacKeyMap.HID_LANG2_EISU, "KEYCODE_MUHENKAN");
        checkEq(MacKeyMap.androidKeyCodeToHid(212), MacKeyMap.HID_LANG2_EISU, "KEYCODE_EISU");

        // Linux evdev scancode fallbacks (ISO/JIS/OEM)
        checkEq(MacKeyMap.scanCodeToHid(86), MacKeyMap.HID_NON_US_BACKSLASH, "ISO 102nd");
        checkEq(MacKeyMap.scanCodeToHid(89), MacKeyMap.HID_JIS_RO, "scancode RO");
        checkEq(MacKeyMap.scanCodeToHid(92), MacKeyMap.HID_JIS_HENKAN, "scancode HENKAN");
        checkEq(MacKeyMap.scanCodeToHid(93), MacKeyMap.HID_JIS_KANA_HIRAGANA, "scancode KATAKANAHIRAGANA");
        checkEq(MacKeyMap.scanCodeToHid(94), MacKeyMap.HID_JIS_MUHENKAN, "scancode MUHENKAN");
        checkEq(MacKeyMap.scanCodeToHid(124), MacKeyMap.HID_JIS_YEN, "scancode YEN");
        checkEq(MacKeyMap.scanCodeToHid(122), MacKeyMap.HID_LANG1_KANA, "scancode HANGEUL");
        checkEq(MacKeyMap.scanCodeToHid(123), MacKeyMap.HID_LANG2_EISU, "scancode HANJA");
        checkEq(MacKeyMap.scanCodeToHid(183), MacKeyMap.HID_F13, "scancode F13");
        checkEq(MacKeyMap.scanCodeToHid(194), MacKeyMap.HID_F13 + 11, "scancode F24");
        checkEq(MacKeyMap.scanCodeToHid(127), MacKeyMap.HID_MENU, "scancode Compose/Menu");
        checkEq(MacKeyMap.scanCodeToHid(99), MacKeyMap.HID_SYSRQ, "scancode SysRq");
        checkEq(MacKeyMap.scanCodeToHid(70), MacKeyMap.HID_SCROLL_LOCK, "scancode ScrollLock");
        checkEq(MacKeyMap.scanCodeToHid(119), MacKeyMap.HID_PAUSE, "scancode Pause");
        checkEq(MacKeyMap.scanCodeToHid(110), MacKeyMap.HID_INSERT, "scancode Insert");
        checkEq(MacKeyMap.scanCodeToHid(0), 0, "unmapped scancode");

        // Modifier checks & Alt<->Cmd swap
        for (int u = MacKeyMap.HID_LCTRL; u <= MacKeyMap.HID_RGUI; u++) {
            check(MacKeyMap.isModifier(u), "modifier 0x" + Integer.toHexString(u));
        }
        check(!MacKeyMap.isModifier(MacKeyMap.HID_RETURN), "Return is not modifier");
        check(!MacKeyMap.isModifier(0), "0 is not modifier");
        checkEq(MacKeyMap.swapAltCmdUsage(MacKeyMap.HID_LALT), MacKeyMap.HID_LGUI, "swap LALT");
        checkEq(MacKeyMap.swapAltCmdUsage(MacKeyMap.HID_LGUI), MacKeyMap.HID_LALT, "swap LGUI");
        checkEq(MacKeyMap.swapAltCmdUsage(MacKeyMap.HID_RALT), MacKeyMap.HID_RGUI, "swap RALT");
        checkEq(MacKeyMap.swapAltCmdUsage(MacKeyMap.HID_RGUI), MacKeyMap.HID_RALT, "swap RGUI");
        checkEq(MacKeyMap.swapAltCmdUsage(MacKeyMap.HID_LCTRL), MacKeyMap.HID_LCTRL, "unchanged LCTRL");
    }
}
