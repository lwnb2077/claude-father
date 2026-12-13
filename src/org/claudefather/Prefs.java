package org.claudefather;

import android.content.Context;
import android.content.SharedPreferences;

import java.util.Arrays;
import java.util.Collection;
import java.util.HashSet;
import java.util.Set;
import java.util.TreeSet;

/** 用户的两项设置：使用方式，以及路由器模式下哪个网络算可信。只存在本机。 */
final class Prefs {
    static final String MODE_ROUTER = "router";
    static final String MODE_VPN = "vpn";

    private final SharedPreferences sp;

    Prefs(Context c) {
        sp = c.getSharedPreferences("claude_father", Context.MODE_PRIVATE);
    }

    /** 还没选过返回 null。 */
    String mode() {
        return sp.getString("mode", null);
    }

    void setMode(String mode) {
        sp.edit().putString("mode", mode).apply();
    }

    String trustedGateway() {
        return sp.getString("trust_gw", null);
    }

    Set<String> trustedDns() {
        String s = sp.getString("trust_dns", "");
        return s.isEmpty() ? new HashSet<>() : new HashSet<>(Arrays.asList(s.split(",")));
    }

    void trust(String gateway, Collection<String> dns) {
        sp.edit().putString("trust_gw", gateway)
                .putString("trust_dns", String.join(",", new TreeSet<>(dns))).apply();
    }

    void clearTrust() {
        sp.edit().remove("trust_gw").remove("trust_dns").apply();
    }
}
