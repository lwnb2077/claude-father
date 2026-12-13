package org.claudefather;

/** 一项检查的结果。 */
final class Item {
    static final int PASS = 0;
    /** 提示：值得知道，但不拦着。 */
    static final int WARN = 1;
    static final int FAIL = 2;

    /** 点了以后把当前网络记为可信网络。 */
    static final String ACT_TRUST = "trust";
    static final String ACT_MODE_VPN = "mode_vpn";
    static final String ACT_MODE_ROUTER = "mode_router";

    final String name;
    final int level;
    /** 通过时是读到的值，不通过时是哪里不对。 */
    final String text;
    /** 怎么处理；通过时为 null。 */
    final String fix;
    /** 可以直接在卡片上完成的动作；没有则为 null。 */
    final String action;

    private Item(String name, int level, String text, String fix, String action) {
        this.name = name;
        this.level = level;
        this.text = text;
        this.fix = fix;
        this.action = action;
    }

    static Item pass(String name, String text) {
        return new Item(name, PASS, text, null, null);
    }

    static Item warn(String name, String text, String fix) {
        return new Item(name, WARN, text, fix, null);
    }

    static Item fail(String name, String text, String fix) {
        return new Item(name, FAIL, text, fix, null);
    }

    static Item fail(String name, String text, String fix, String action) {
        return new Item(name, FAIL, text, fix, action);
    }

    static Item of(String name, boolean ok, String okText, String badText, String fix) {
        return ok ? pass(name, okText) : fail(name, badText, fix);
    }
}
