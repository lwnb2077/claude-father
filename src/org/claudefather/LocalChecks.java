package org.claudefather;

import android.app.LocaleManager;
import android.content.Context;
import android.content.pm.PackageManager;
import android.net.ConnectivityManager;
import android.net.LinkAddress;
import android.net.LinkProperties;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.RouteInfo;
import android.os.Build;
import android.os.LocaleList;
import android.provider.Settings;
import android.system.ErrnoException;
import android.system.OsConstants;
import android.telephony.SubscriptionManager;
import android.telephony.TelephonyManager;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.net.Inet4Address;
import java.net.Inet6Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.NetworkInterface;
import java.net.Proxy;
import java.net.Socket;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Enumeration;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.TimeZone;
import java.util.TreeSet;
import java.util.concurrent.TimeUnit;

/**
 * 只读本机状态的检查，不联网（探测 127.0.0.1 端口除外）。
 * 原则：读不到、读到一半、检查期间状态变了，一律不算通过。
 */
final class LocalChecks {

    static final String CLAUDE_PACKAGE = "com.anthropic.claude";

    /** 常见代理客户端的本机监听端口。 */
    private static final int[] PROXY_PORTS = {
            1080, 1081, 2080, 2081, 7890, 7891, 7892, 7893, 7897, 8080, 8118, 8888, 9090, 10808, 10809, 20170, 20171
    };

    /** 中国大陆、香港、澳门的时区（含旧别名）。 */
    private static final Set<String> CHINA_ZONES = new HashSet<>(Arrays.asList(
            "Asia/Shanghai", "Asia/Urumqi", "Asia/Chongqing", "Asia/Chungking", "Asia/Harbin", "Asia/Kashgar",
            "PRC", "Asia/Hong_Kong", "Hongkong", "Asia/Macau", "Asia/Macao"));

    /** 一次检查的结果，外加当时的网络特征（用来判断出口 IP 的结果是否还作数）。 */
    static final class Snapshot {
        final List<Item> items = new ArrayList<>();
        String netSig = "";
        /** 当前网络的默认网关和 DNS，供“记为可信网络”使用。 */
        String gateway;
        final Set<String> dns = new TreeSet<>();
        boolean vpnActive;
    }

    private interface Probe {
        Item run() throws Exception;
    }

    private LocalChecks() {
    }

    static Snapshot collect(Context ctx, Prefs prefs) {
        Snapshot s = new Snapshot();
        try {
            fill(ctx, prefs, s);
        } catch (RuntimeException e) {
            s.items.add(Item.fail("本机检查", describe(e), "重新检查"));
        }
        return s;
    }

    private static void fill(Context ctx, Prefs prefs, Snapshot s) {
        final boolean vpnMode = Prefs.MODE_VPN.equals(prefs.mode());
        final ConnectivityManager cm = ctx.getSystemService(ConnectivityManager.class);
        final Network active = cm == null ? null : cm.getActiveNetwork();
        final NetworkCapabilities caps = active == null ? null : cm.getNetworkCapabilities(active);
        final LinkProperties link = active == null ? null : cm.getLinkProperties(active);
        s.vpnActive = caps != null && isVpn(caps);
        s.netSig = signature(active, link);
        readNetwork(link, s);

        List<Item> out = s.items;
        out.add(guard("基站", () -> checkCellular(ctx)));
        out.add(guard("SIM 卡", () -> checkSim(ctx)));
        if (vpnMode) {
            out.add(guard("VPN", () -> checkVpnOn(caps)));
            out.add(guard("系统代理", () -> checkProxy(cm, link, true)));
            out.add(guard("IPv6", () -> checkIpv6Vpn(link)));
        } else {
            out.add(guard("当前网络", () -> checkTransport(caps)));
            out.add(guard("VPN 与隧道", () -> checkNoVpn(cm)));
            out.add(guard("系统代理", () -> checkProxy(cm, link, false)));
            out.add(guard("可信网络", () -> checkTrusted(link, prefs)));
            out.add(guard("IPv6", () -> checkIpv6Router(link)));
            out.add(guard("本机代理端口", LocalChecks::checkLocalPorts));
        }
        out.add(guard("时区", () -> checkTimezone(ctx)));
        out.add(guard("系统语言", () -> checkLocale(ctx)));
        out.add(guard("Claude 定位权限", () -> checkClaudeLocation(ctx)));
        out.add(guard("调试", () -> checkDebugging(ctx)));
        // 放在最后：前面的步骤要花时间，期间网络变了就不能把结果拼成一次通过
        Item stable = guard("网络稳定", () -> checkStable(cm, active, link));
        if (stable.level != Item.PASS) {
            out.add(stable);
        }
    }

    /** 读不到就按不通过处理，不放行未知状态。 */
    private static Item guard(String name, Probe probe) {
        try {
            return probe.run();
        } catch (Exception e) {
            return Item.fail(name, describe(e), "重新检查；一直这样就先别打开 Claude");
        }
    }

    private static String describe(Exception e) {
        String m = e.getMessage();
        return "读不到：" + (m == null || m.isEmpty() ? e.getClass().getSimpleName() : m);
    }

    // ---------------------------------------------------------------- 基站与 SIM

    /** 已就绪的一张 SIM。 */
    private static final class Sim {
        final int slot;
        final TelephonyManager tm;

        Sim(int slot, TelephonyManager tm) {
            this.slot = slot;
            this.tm = tm;
        }
    }

    private static int modemCount(TelephonyManager tm) {
        return Build.VERSION.SDK_INT >= 30 ? tm.getActiveModemCount() : tm.getPhoneCount();
    }

    /** 逐个卡槽确认状态，返回已就绪的 SIM；状态不明确时抛出。 */
    private static List<Sim> readySims(Context ctx, TelephonyManager tm) {
        if (tm == null) {
            throw new IllegalStateException("电话服务不可用");
        }
        List<Sim> result = new ArrayList<>();
        int count = modemCount(tm);
        if (count < 1) {
            // 没有蜂窝模块的设备（平板、电视盒子）
            return result;
        }
        if (Build.VERSION.SDK_INT < 29) {
            // 旧系统没有“卡槽→订阅”的公开接口，只能看默认那张卡
            int state = tm.getSimState();
            if (state == TelephonyManager.SIM_STATE_READY) {
                result.add(new Sim(0, tm));
            } else if (state != TelephonyManager.SIM_STATE_ABSENT && state != TelephonyManager.SIM_STATE_UNKNOWN
                    && state != TelephonyManager.SIM_STATE_NOT_READY) {
                throw new IllegalStateException("SIM 状态未就绪");
            }
            return result;
        }
        SubscriptionManager sm = ctx.getSystemService(SubscriptionManager.class);
        for (int slot = 0; slot < count; slot++) {
            int state = tm.getSimState(slot);
            if (state == TelephonyManager.SIM_STATE_ABSENT || state == TelephonyManager.SIM_STATE_NOT_READY
                    || state == TelephonyManager.SIM_STATE_UNKNOWN) {
                // 没插卡，或 eSIM 已停用，或开着飞行模式
                continue;
            }
            if (state != TelephonyManager.SIM_STATE_READY) {
                throw new IllegalStateException("卡槽 " + (slot + 1) + " 的 SIM 还没就绪");
            }
            int subId;
            if (Build.VERSION.SDK_INT >= 34) {
                subId = SubscriptionManager.getSubscriptionId(slot);
            } else {
                int[] ids = sm == null ? null : sm.getSubscriptionIds(slot);
                if (ids == null || ids.length != 1) {
                    throw new IllegalStateException("卡槽 " + (slot + 1) + " 对不上订阅");
                }
                subId = ids[0];
            }
            if (!SubscriptionManager.isUsableSubscriptionId(subId)) {
                throw new IllegalStateException("卡槽 " + (slot + 1) + " 的订阅无效");
            }
            result.add(new Sim(slot, tm.createForSubscriptionId(subId)));
        }
        return result;
    }

    private static Item checkCellular(Context ctx) {
        TelephonyManager tm = ctx.getSystemService(TelephonyManager.class);
        List<Sim> sims = readySims(ctx, tm);
        Set<String> countries = new TreeSet<>();
        Set<String> operators = new TreeSet<>();
        List<String> names = new ArrayList<>();
        addLower(countries, tm.getNetworkCountryIso());
        add(operators, tm.getNetworkOperator());
        add(names, tm.getNetworkOperatorName());
        if (Build.VERSION.SDK_INT >= 30) {
            int count = modemCount(tm);
            for (int slot = 0; slot < count; slot++) {
                addLower(countries, tm.getNetworkCountryIso(slot));
            }
        }
        for (Sim sim : sims) {
            addLower(countries, sim.tm.getNetworkCountryIso());
            add(operators, sim.tm.getNetworkOperator());
            add(names, sim.tm.getNetworkOperatorName());
        }
        if (countries.isEmpty() && operators.isEmpty()) {
            return Item.pass("基站", "没连基站");
        }
        List<String> bad = new ArrayList<>();
        List<String> all = new ArrayList<>();
        for (String c : countries) {
            all.add(Regions.name(c));
            if (!Regions.supported(c)) {
                bad.add(Regions.name(c));
            }
        }
        for (String op : operators) {
            if (Regions.chinaMcc(op) && bad.isEmpty()) {
                bad.add("中国");
            }
        }
        if (bad.isEmpty()) {
            return Item.pass("基站", all.isEmpty() ? String.join("、", operators) : String.join("、", all));
        }
        String who = names.isEmpty() ? "" : "（" + String.join("、", names) + "）";
        return Item.fail("基站", "手机连着" + String.join("、", bad) + "的基站" + who + "，应用读得到这个国家码",
                "打开飞行模式，再单独打开 Wi‑Fi。只停用 SIM 不够，没卡时手机也会搜基站");
    }

    private static Item checkSim(Context ctx) {
        TelephonyManager tm = ctx.getSystemService(TelephonyManager.class);
        List<Sim> sims = readySims(ctx, tm);
        List<String> all = new ArrayList<>();
        List<String> bad = new ArrayList<>();
        for (Sim sim : sims) {
            String iso = nz(sim.tm.getSimCountryIso()).trim().toLowerCase(Locale.ROOT);
            String op = nz(sim.tm.getSimOperator()).trim();
            if (!iso.matches("[a-z]{2}") || !op.matches("[0-9]{5,6}")) {
                return Item.fail("SIM 卡", "卡槽 " + (sim.slot + 1) + " 的 SIM 信息还没读全", "等 SIM 加载完，这里会自己更新");
            }
            String label = Regions.name(iso) + "卡";
            all.add(label);
            if (!Regions.supported(iso) || Regions.chinaMcc(op)) {
                bad.add(label);
            }
        }
        if (bad.isEmpty()) {
            return Item.pass("SIM 卡", all.isEmpty() ? "没有启用的卡" : String.join("、", all));
        }
        return Item.fail("SIM 卡", "启用着" + String.join("、", bad) + "，应用读得到发卡国家",
                "用 Claude 前在 设置 › 网络和互联网 › SIM 卡 里停用它，或取出实体卡");
    }

    // ---------------------------------------------------------------- 网络

    private static boolean isVpn(NetworkCapabilities c) {
        return c.hasTransport(NetworkCapabilities.TRANSPORT_VPN)
                || !c.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN);
    }

    /** 路由器模式：默认网络得是 Wi‑Fi 或网线，直连到路由器。 */
    private static Item checkTransport(NetworkCapabilities caps) {
        if (caps == null) {
            return Item.fail("当前网络", "没有网络", "连上翻墙路由器的 Wi‑Fi");
        }
        if (isVpn(caps)) {
            return Item.fail("当前网络", "手机上开着 VPN，而现在选的是“路由器翻墙”",
                    "关掉手机上的 VPN；如果你本来就是靠手机 VPN 翻墙，换一种使用方式", Item.ACT_MODE_VPN);
        }
        if (caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)) {
            return Item.fail("当前网络", "正在用蜂窝数据，路由器管不到这条线路",
                    "连上翻墙路由器的 Wi‑Fi；如果你是靠手机 VPN 翻墙，换一种使用方式", Item.ACT_MODE_VPN);
        }
        boolean wifi = caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI);
        boolean wired = caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET);
        if (!wifi && !wired) {
            return Item.fail("当前网络", "默认网络不是 Wi‑Fi", "连上翻墙路由器的 Wi‑Fi");
        }
        if (caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_CAPTIVE_PORTAL)) {
            return Item.fail("当前网络", "这个 Wi‑Fi 要网页登录，不是自家路由器", "换回翻墙路由器的 Wi‑Fi");
        }
        return Item.pass("当前网络", wifi ? "Wi‑Fi 直连" : "网线直连");
    }

    /** 手机 VPN 模式：VPN 必须连着，否则流量直连。 */
    private static Item checkVpnOn(NetworkCapabilities caps) {
        if (caps == null) {
            return Item.fail("VPN", "没有网络", "先连上网络和 VPN");
        }
        if (caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) {
            return Item.pass("VPN", "已连接");
        }
        return Item.fail("VPN", "VPN 没连上，现在打开 Claude 会直连",
                "先连上 VPN 再回来；如果你是靠路由器翻墙、手机不开 VPN，换一种使用方式", Item.ACT_MODE_ROUTER);
    }

    /** 路由器模式：手机上不该有任何 VPN 或隧道网卡。 */
    private static Item checkNoVpn(ConnectivityManager cm) throws Exception {
        if (cm == null) {
            throw new IllegalStateException("网络服务不可用");
        }
        List<String> found = new ArrayList<>();
        Network[] networks = cm.getAllNetworks();
        if (networks != null) {
            for (Network n : networks) {
                NetworkCapabilities c = cm.getNetworkCapabilities(n);
                if (c == null) {
                    throw new IllegalStateException("检查期间网络变了");
                }
                if (isVpn(c)) {
                    LinkProperties lp = cm.getLinkProperties(n);
                    add(found, lp != null && lp.getInterfaceName() != null ? lp.getInterfaceName() : "VPN");
                }
            }
        }
        // 隧道网卡：代理客户端的 tun，或 Wi‑Fi 通话向运营商注册时建立的 ipsec
        for (NetworkInterface ni : interfaces()) {
            String name = ni.getName();
            if (ni.isUp() && isTunnel(name)) {
                add(found, name);
            }
        }
        if (found.isEmpty()) {
            return Item.pass("VPN 与隧道", "没有");
        }
        return Item.fail("VPN 与隧道", "发现 VPN 或隧道网卡：" + String.join("、", found),
                "断开 VPN，并在 设置 › 应用 里强行停止代理客户端。ipsec 开头的是 Wi‑Fi 通话，停用对应的 SIM");
    }

    private static boolean isTunnel(String name) {
        return name.startsWith("tun") || name.startsWith("tap") || name.startsWith("ppp")
                || name.startsWith("wg") || name.startsWith("ipsec");
    }

    private static Item checkProxy(ConnectivityManager cm, LinkProperties link, boolean vpnMode) {
        if (cm == null || link == null) {
            throw new IllegalStateException("代理设置不可用");
        }
        boolean configured = cm.getDefaultProxy() != null
                || link.getHttpProxy() != null
                || !nz(System.getProperty("http.proxyHost")).isEmpty()
                || !nz(System.getProperty("https.proxyHost")).isEmpty();
        if (!configured) {
            return Item.pass("系统代理", "未设置");
        }
        if (vpnMode) {
            return Item.warn("系统代理", "VPN 设了系统代理，应用读得到代理地址", "在 VPN 客户端里关掉“HTTP 代理/系统代理”选项，只留 VPN 隧道");
        }
        return Item.fail("系统代理", "系统或当前 Wi‑Fi 设了代理，应用读得到代理地址", "在这个 Wi‑Fi 的详情里把代理改成“无”");
    }

    /** 把当前网络的默认网关和 DNS 读进快照。 */
    private static void readNetwork(LinkProperties link, Snapshot s) {
        if (link == null) {
            return;
        }
        for (RouteInfo r : link.getRoutes()) {
            if (r.isDefaultRoute() && r.getDestination().getAddress() instanceof Inet4Address && r.hasGateway()) {
                String gw = r.getGateway().getHostAddress();
                // 有多个默认网关时不取任何一个，交给可信网络检查去报
                s.gateway = s.gateway == null || s.gateway.equals(gw) ? gw : "";
            }
        }
        for (InetAddress dns : link.getDnsServers()) {
            s.dns.add(plain(dns));
        }
    }

    private static Item checkTrusted(LinkProperties link, Prefs prefs) {
        if (link == null) {
            return Item.fail("可信网络", "没有网络", "连上翻墙路由器的 Wi‑Fi");
        }
        String saved = prefs.trustedGateway();
        if (saved == null) {
            return Item.fail("可信网络", "还没告诉我哪个网络是翻墙路由器",
                    "确认现在连的就是翻墙路由器的 Wi‑Fi，再点下面的按钮。以后换到别的网络，这里会拦下来", Item.ACT_TRUST);
        }
        Set<String> savedDns = prefs.trustedDns();
        List<String> why = new ArrayList<>();
        int defaults = 0;
        for (RouteInfo r : link.getRoutes()) {
            if (!r.isDefaultRoute() || !(r.getDestination().getAddress() instanceof Inet4Address)) {
                continue;
            }
            defaults++;
            if (!r.hasGateway() || !saved.equals(r.getGateway().getHostAddress())) {
                add(why, "网关不是记下的 " + saved);
            }
        }
        if (defaults == 0) {
            why.add("没有 IPv4 网关");
        }
        boolean any = false;
        for (InetAddress dns : link.getDnsServers()) {
            any = true;
            String d = plain(dns);
            if (!savedDns.contains(d)) {
                add(why, "多了一个没记过的 DNS " + d);
            }
        }
        if (!any) {
            why.add("没有 DNS");
        }
        // 私人 DNS“自动”不指定服务器，仍然走路由器；指定了服务器才会绕开
        if (Build.VERSION.SDK_INT >= 28 && link.getPrivateDnsServerName() != null) {
            why.add("指定了私人 DNS 服务器，域名解析会绕开路由器");
        }
        if (why.isEmpty()) {
            return Item.pass("可信网络", saved);
        }
        return Item.fail("可信网络", String.join("；", why),
                "换回翻墙路由器的 Wi‑Fi，私人 DNS 改成“关闭”或“自动”。如果是路由器地址变了，在最下面的设置里重新记一次");
    }

    private static Item checkIpv6Router(LinkProperties link) throws Exception {
        if (link == null) {
            throw new IllegalStateException("没有网络");
        }
        Set<String> found = new TreeSet<>();
        for (LinkAddress la : link.getLinkAddresses()) {
            InetAddress a = la.getAddress();
            if (a instanceof Inet6Address && !isPrivate(a)) {
                found.add(plain(a));
            }
        }
        // 网卡枚举对普通应用可能不完整，所以上面先用默认网络的地址交叉核对
        for (NetworkInterface ni : interfaces()) {
            if (!ni.isUp() || ni.isLoopback()) {
                continue;
            }
            for (InetAddress a : Collections.list(ni.getInetAddresses())) {
                if (a instanceof Inet6Address && !isPrivate(a)) {
                    found.add(plain(a));
                }
            }
        }
        if (found.isEmpty()) {
            return Item.pass("IPv6", "没有公网地址");
        }
        return Item.fail("IPv6", "手机拿到了公网 IPv6 地址，多数翻墙路由器不代理 IPv6，这部分流量会直连",
                "在路由器上关掉 IPv6，或只下发内网前缀");
    }

    private static Item checkIpv6Vpn(LinkProperties vpnLink) throws Exception {
        if (vpnLink == null) {
            throw new IllegalStateException("没有网络");
        }
        boolean vpnHasV6 = false;
        for (RouteInfo r : vpnLink.getRoutes()) {
            if (r.isDefaultRoute() && r.getDestination().getAddress() instanceof Inet6Address) {
                vpnHasV6 = true;
            }
        }
        if (vpnHasV6) {
            return Item.pass("IPv6", "由 VPN 接管");
        }
        String vpnIf = vpnLink.getInterfaceName();
        Set<String> outside = new TreeSet<>();
        for (NetworkInterface ni : interfaces()) {
            if (!ni.isUp() || ni.isLoopback() || ni.getName().equals(vpnIf) || isTunnel(ni.getName())) {
                continue;
            }
            for (InetAddress a : Collections.list(ni.getInetAddresses())) {
                if (a instanceof Inet6Address && !isPrivate(a)) {
                    outside.add(ni.getName());
                }
            }
        }
        if (outside.isEmpty()) {
            return Item.pass("IPv6", "没有公网地址");
        }
        return Item.fail("IPv6", "手机有公网 IPv6 地址，而 VPN 只接管了 IPv4，IPv6 流量会绕过 VPN",
                "在 VPN 客户端里打开 IPv6 路由，或在路由器、蜂窝接入点设置里关掉 IPv6");
    }

    private static Item checkLocalPorts() throws Exception {
        List<String> open = new ArrayList<>();
        List<String> unknown = new ArrayList<>();
        InetAddress loopback = InetAddress.getByAddress(new byte[]{127, 0, 0, 1});
        for (int port : PROXY_PORTS) {
            try (Socket s = new Socket(Proxy.NO_PROXY)) {
                s.connect(new InetSocketAddress(loopback, port), 120);
                open.add(String.valueOf(port));
            } catch (IOException e) {
                // 只有明确的“连接被拒绝”才说明没有程序在监听；超时等其他错误不能当作没有
                if (!isConnectionRefused(e)) {
                    unknown.add(String.valueOf(port));
                }
            }
        }
        if (open.isEmpty() && unknown.isEmpty()) {
            return Item.pass("本机代理端口", "没有程序在监听");
        }
        List<String> why = new ArrayList<>();
        if (!open.isEmpty()) {
            why.add("本机端口 " + String.join("、", open) + " 有程序在监听，多半是代理客户端");
        }
        if (!unknown.isEmpty()) {
            why.add("端口 " + String.join("、", unknown) + " 探测不出结果");
        }
        return Item.fail("本机代理端口", String.join("；", why), "在 设置 › 应用 里强行停止代理客户端");
    }

    private static Item checkStable(ConnectivityManager cm, Network active, LinkProperties link) {
        if (cm == null) {
            return Item.pass("网络稳定", "");
        }
        Network current = cm.getActiveNetwork();
        boolean same = active == null ? current == null : active.equals(current);
        LinkProperties latest = current == null ? null : cm.getLinkProperties(current);
        boolean stable = same && (link == null ? latest == null : link.equals(latest));
        return stable ? Item.pass("网络稳定", "")
                : Item.fail("网络稳定", "检查到一半网络变了，这次结果不作数", "等网络稳定，这里会自己重查");
    }

    /** 网络特征：出口 IP 是在哪个网络上查的，换了网络结果就作废。 */
    private static String signature(Network active, LinkProperties link) {
        if (active == null || link == null) {
            return "none";
        }
        StringBuilder sb = new StringBuilder(String.valueOf(active.getNetworkHandle()));
        sb.append('|').append(link.getInterfaceName());
        for (RouteInfo r : link.getRoutes()) {
            if (r.isDefaultRoute() && r.hasGateway()) {
                sb.append('|').append(r.getGateway().getHostAddress());
            }
        }
        for (InetAddress dns : link.getDnsServers()) {
            sb.append('|').append(dns.getHostAddress());
        }
        return sb.toString();
    }

    // ---------------------------------------------------------------- 系统设置

    private static Item checkTimezone(Context ctx) {
        String id = TimeZone.getDefault().getID();
        String canonical = android.icu.util.TimeZone.getCanonicalID(id);
        boolean china = CHINA_ZONES.contains(id) || (canonical != null && CHINA_ZONES.contains(canonical));
        if (china) {
            return Item.fail("时区", "时区是 " + id + "，属于不支持的地区",
                    "设置 › 系统 › 日期和时间：关掉“自动设置时区”，手动选出口所在地的时区。同为东八区可选新加坡");
        }
        if (readSwitch(ctx, Settings.Global.AUTO_TIME_ZONE)) {
            return Item.warn("时区", id + "，但“自动设置时区”开着，手机一连上国内基站就会被改回中国时区",
                    "设置 › 系统 › 日期和时间：关掉“自动设置时区”");
        }
        return Item.pass("时区", id);
    }

    private static Item checkLocale(Context ctx) {
        LocaleList locales;
        if (Build.VERSION.SDK_INT >= 33) {
            LocaleManager manager = ctx.getSystemService(LocaleManager.class);
            if (manager == null) {
                throw new IllegalStateException("语言服务不可用");
            }
            locales = manager.getSystemLocales();
        } else {
            locales = LocaleList.getDefault();
        }
        if (locales == null || locales.isEmpty()) {
            throw new IllegalStateException("语言列表为空");
        }
        List<String> bad = new ArrayList<>();
        List<String> all = new ArrayList<>();
        for (int i = 0; i < locales.size(); i++) {
            Locale l = locales.get(i);
            String tag = l.toLanguageTag().replaceAll("-u-.*$", "");
            all.add(tag);
            String c = l.getCountry();
            if ("CN".equals(c) || "HK".equals(c) || "MO".equals(c)) {
                bad.add(tag);
            }
        }
        if (bad.isEmpty()) {
            return Item.pass("系统语言", String.join("、", all));
        }
        return Item.fail("系统语言", "语言列表里有 " + String.join("、", bad) + "，地区是中国大陆、香港或澳门",
                "设置 › 系统 › 语言：把中文的地区改成新加坡（简体）或台湾（繁体），并删掉列表里的旧条目");
    }

    private static Item checkClaudeLocation(Context ctx) {
        PackageManager pm = ctx.getPackageManager();
        try {
            pm.getPackageInfo(CLAUDE_PACKAGE, 0);
        } catch (PackageManager.NameNotFoundException e) {
            return Item.warn("Claude 定位权限", "没找到 Claude 应用（没装，或装在工作资料、私人空间里），查不了它的权限",
                    "两个应用装在同一个用户空间里才查得到");
        }
        List<String> granted = new ArrayList<>();
        if (holds(pm, android.Manifest.permission.ACCESS_FINE_LOCATION)) {
            granted.add("精确位置");
        }
        if (holds(pm, android.Manifest.permission.ACCESS_COARSE_LOCATION)) {
            granted.add("大致位置");
        }
        if (Build.VERSION.SDK_INT >= 29 && holds(pm, android.Manifest.permission.ACCESS_BACKGROUND_LOCATION)) {
            granted.add("后台位置");
        }
        if (granted.isEmpty()) {
            return Item.pass("Claude 定位权限", "没给");
        }
        return Item.fail("Claude 定位权限", "Claude 拿着" + String.join("、", granted) + "权限，能直接读到你在哪",
                "设置 › 应用 › Claude › 权限 › 位置信息：改成“不允许”");
    }

    private static boolean holds(PackageManager pm, String permission) {
        return pm.checkPermission(permission, CLAUDE_PACKAGE) == PackageManager.PERMISSION_GRANTED;
    }

    /**
     * 调试开关。新系统的设置接口对普通应用隐藏了“开发者选项”“USB 调试”的真实值
     * （Pixel 7、Android 17 实测：实际开着，读到的是关），但系统属性 sys.usb.config
     * 仍然读得到 adb。所以两条路都查，能看到什么就报什么，只作提示。
     */
    private static Item checkDebugging(Context ctx) {
        Set<String> on = new TreeSet<>();
        if (readSwitchQuiet(ctx, Settings.Global.DEVELOPMENT_SETTINGS_ENABLED)) {
            on.add("开发者选项");
        }
        if (readSwitchQuiet(ctx, Settings.Global.ADB_ENABLED)) {
            on.add("USB 调试");
        }
        if (readSwitchQuiet(ctx, "adb_wifi_enabled")) {
            on.add("无线调试");
        }
        String usb = prop("sys.usb.config") + "," + prop("sys.usb.state");
        if (usb.contains("adb")) {
            on.add("USB 调试");
        }
        if (on.isEmpty() && "running".equals(prop("init.svc.adbd"))) {
            on.add("调试服务");
        }
        if (on.isEmpty()) {
            return Item.pass("调试", "没发现开着的");
        }
        return Item.warn("调试", String.join("、", on) + "开着，应用读得到。这和地区无关，只说明手机处在调试状态",
                "用完就在 设置 › 系统 › 开发者选项 里关掉");
    }

    /** 键不存在按系统自己的语义视为关闭；存在但不是 0/1 说明读到的不是可信值。 */
    private static boolean readSwitch(Context ctx, String key) {
        String v = Settings.Global.getString(ctx.getContentResolver(), key);
        if (v == null || "0".equals(v)) {
            return false;
        }
        if ("1".equals(v)) {
            return true;
        }
        throw new IllegalStateException("系统开关 " + key + " 的值不对");
    }

    private static boolean readSwitchQuiet(Context ctx, String key) {
        try {
            return readSwitch(ctx, key);
        } catch (RuntimeException e) {
            // 非公开的键在部分系统上拒绝读取：那样别的应用同样读不到
            return false;
        }
    }

    /** 以普通应用身份读系统属性；读不到返回空串。 */
    private static String prop(String key) {
        Process p = null;
        try {
            p = new ProcessBuilder("/system/bin/getprop", key).redirectErrorStream(true).start();
            if (!p.waitFor(800, TimeUnit.MILLISECONDS)) {
                return "";
            }
            try (BufferedReader r = new BufferedReader(new InputStreamReader(p.getInputStream()))) {
                String line = r.readLine();
                return line == null ? "" : line.trim();
            }
        } catch (Exception e) {
            return "";
        } finally {
            if (p != null) {
                p.destroy();
            }
        }
    }

    // ---------------------------------------------------------------- 工具

    private static List<NetworkInterface> interfaces() throws Exception {
        Enumeration<NetworkInterface> e = NetworkInterface.getNetworkInterfaces();
        if (e == null) {
            throw new IllegalStateException("网卡列表为空");
        }
        return Collections.list(e);
    }

    private static boolean isConnectionRefused(Throwable error) {
        for (Throwable t = error; t != null; t = t.getCause()) {
            if (t instanceof ErrnoException) {
                return ((ErrnoException) t).errno == OsConstants.ECONNREFUSED;
            }
        }
        return false;
    }

    /** 回环、链路本地、站点本地、唯一本地（fc00::/7）都算内网。 */
    static boolean isPrivate(InetAddress a) {
        if (a.isLoopbackAddress() || a.isLinkLocalAddress() || a.isSiteLocalAddress()) {
            return true;
        }
        byte[] b = a.getAddress();
        return b.length == 16 && (b[0] & 0xfe) == 0xfc;
    }

    static String plain(InetAddress a) {
        String s = a.getHostAddress();
        int pct = s == null ? -1 : s.indexOf('%');
        return pct > 0 ? s.substring(0, pct) : String.valueOf(s);
    }

    private static void add(java.util.Collection<String> list, String v) {
        String s = nz(v).trim();
        if (!s.isEmpty() && !list.contains(s)) {
            list.add(s);
        }
    }

    private static void addLower(java.util.Collection<String> list, String v) {
        add(list, nz(v).toLowerCase(Locale.ROOT));
    }

    static String nz(String s) {
        return s == null ? "" : s;
    }
}
