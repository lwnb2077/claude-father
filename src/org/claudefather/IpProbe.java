package org.claudefather;

import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.HttpURLConnection;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.URL;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TimeZone;

/**
 * 出口 IP 检测。只在用户点了按钮之后运行，会访问下面这些公开服务：
 *
 * 1. 被墙网站的 Cloudflare trace（medium.com / quora.com / pixiv.net，取第一个通的）：海外出口
 * 2. claude.ai 的 Cloudflare trace：Claude 实际看到的出口。仅当用户这一次明确同意
 * 3. www.cloudflare.com 的 trace：没被墙的网站看到的出口（分流时通常是国内直连）
 * 4. ip-api.com：出口 IP 的运营商、是否机房/代理、所在时区（免费接口只有 HTTP）
 * 5. edns.ip-api.com：域名解析实际从哪里发出（DNS 出口）
 * 6. STUN（stun.cloudflare.com / stun.l.google.com）：UDP 出口
 */
final class IpProbe {

    private static final String[] BLOCKED_TRACE = {
            "https://medium.com/cdn-cgi/trace",
            "https://www.quora.com/cdn-cgi/trace",
            "https://www.pixiv.net/cdn-cgi/trace",
    };
    private static final String CLAUDE_TRACE = "https://claude.ai/cdn-cgi/trace";
    private static final String PLAIN_TRACE = "https://www.cloudflare.com/cdn-cgi/trace";
    private static final String[][] STUN = {{"stun.cloudflare.com", "3478"}, {"stun.l.google.com", "19302"}};

    interface Progress {
        void step(String text);
    }

    static final class Result {
        final List<Item> items = new ArrayList<>();
        long at;
        String netSig;
        boolean askedClaude;
    }

    /** 一个出口：IP 和 Cloudflare 判定的国家码。 */
    private static final class Exit {
        final String ip;
        final String loc;

        Exit(String ip, String loc) {
            this.ip = ip;
            this.loc = loc;
        }
    }

    private IpProbe() {
    }

    static Result run(String netSig, boolean askClaude, Progress progress) {
        Result r = new Result();
        r.netSig = netSig;
        r.askedClaude = askClaude;
        Map<String, String> countryOf = new HashMap<>();

        progress.step("正在查海外出口");
        Exit abroad = null;
        for (String url : BLOCKED_TRACE) {
            abroad = trace(url);
            if (abroad != null) {
                break;
            }
        }
        if (abroad == null) {
            r.items.add(Item.fail("海外出口", "三个被墙的网站都连不上，翻墙没有生效", "检查路由器或 VPN 是否在正常工作"));
        } else {
            countryOf.put(abroad.ip, abroad.loc);
            r.items.add(exitItem("海外出口", abroad, "换一个出口在支持地区的节点"));
        }

        Exit claude = null;
        if (askClaude) {
            progress.step("正在查 Claude 看到的出口");
            claude = trace(CLAUDE_TRACE);
            if (claude == null) {
                r.items.add(Item.fail("Claude 出口", "claude.ai 连不上", "检查 Claude 相关域名的分流规则"));
            } else {
                countryOf.put(claude.ip, claude.loc);
                r.items.add(exitItem("Claude 出口", claude, "把 Claude 相关域名分流到支持地区的节点"));
            }
        }

        progress.step("正在查普通网站看到的出口");
        Exit plain = trace(PLAIN_TRACE);
        if (plain != null) {
            countryOf.put(plain.ip, plain.loc);
            boolean direct = !Regions.supported(plain.loc);
            r.items.add(Item.pass("普通网站出口", plain.ip + "  " + Regions.name(plain.loc)
                    + (direct ? "（没被墙的网站走直连，分流环境下正常）" : "")));
        }

        // Claude 实际走的那个出口优先；没查就用海外出口代替
        Exit main = claude != null ? claude : abroad;
        if (main != null) {
            progress.step("正在查出口 IP 的属性");
            addAttributes(r, main, claude != null);
        }

        progress.step("正在查 DNS 出口");
        addDns(r);

        progress.step("正在查 UDP 出口");
        addUdp(r, countryOf);

        r.at = System.currentTimeMillis();
        return r;
    }

    private static Item exitItem(String name, Exit e, String fix) {
        String text = e.ip + "  " + Regions.name(e.loc);
        return Regions.supported(e.loc) ? Item.pass(name, text)
                : Item.fail(name, text + "，不在 Anthropic 的支持地区内", fix);
    }

    private static void addAttributes(Result r, Exit main, boolean isClaude) {
        // 没问 claude.ai 时，下面两项说的是海外出口；Claude 单独分流的话不一定适用
        String scope = isClaude ? "" : "这说的是海外出口。Claude 单独分流的话，选“也问 claude.ai”再看。";
        try {
            JSONObject j = new JSONObject(get("http://ip-api.com/json/" + main.ip
                    + "?fields=status,message,countryCode,city,timezone,offset,isp,org,as,mobile,proxy,hosting"));
            if (!"success".equals(j.optString("status"))) {
                throw new IllegalStateException(j.optString("message", "查询失败"));
            }
            String owner = firstNonEmpty(j.optString("as"), j.optString("org"), j.optString("isp"));
            List<String> flags = new ArrayList<>();
            if (j.optBoolean("hosting")) {
                flags.add("机房 IP");
            }
            if (j.optBoolean("proxy")) {
                flags.add("被标记为代理或 VPN");
            }
            if (j.optBoolean("mobile")) {
                flags.add("移动网络");
            }
            if (j.optBoolean("hosting") || j.optBoolean("proxy")) {
                r.items.add(Item.warn("出口类型", String.join("、", flags) + "。" + owner
                        + "。这类 IP 更容易被要求验证身份", scope + "有条件就换成住宅或运营商 IP，并固定长期使用同一个"));
            } else {
                r.items.add(Item.pass("出口类型", (flags.isEmpty() ? "住宅或运营商 IP" : String.join("、", flags)) + "  " + owner));
            }

            String zone = j.optString("timezone");
            if (j.has("offset")) {
                int ipOffset = j.optInt("offset");
                int myOffset = TimeZone.getDefault().getOffset(System.currentTimeMillis()) / 1000;
                if (ipOffset == myOffset) {
                    r.items.add(Item.pass("时区与出口", "一致，都是 " + utc(myOffset)));
                } else {
                    r.items.add(Item.warn("时区与出口", "手机是 " + utc(myOffset) + "，出口在 " + utc(ipOffset)
                            + "（" + zone + "）", scope + "把手机时区手动改成 " + zone + "，或换一个和手机时区一致的出口"));
                }
            }
        } catch (Exception e) {
            r.items.add(Item.warn("出口类型", "没查到（ip-api.com 连不上或限流）", "过一会儿再查"));
        }
    }

    private static void addDns(Result r) {
        try {
            String host = random(32) + ".edns.ip-api.com";
            JSONObject j = new JSONObject(get("http://" + host + "/json"));
            JSONObject dns = j.optJSONObject("dns");
            if (dns == null) {
                throw new IllegalStateException("no dns");
            }
            String ip = dns.optString("ip");
            String geo = dns.optString("geo");
            String lower = geo.toLowerCase(Locale.ROOT);
            boolean china = lower.startsWith("china") || lower.startsWith("hong kong") || lower.startsWith("macao")
                    || lower.startsWith("macau");
            if (china) {
                r.items.add(Item.fail("DNS 出口", ip + "  " + geo + "。域名解析是从国内发出去的，和海外出口对不上",
                        "让 DNS 也走代理：路由器用 fake-ip 或远端解析，VPN 客户端打开“DNS 走代理”"));
            } else {
                r.items.add(Item.pass("DNS 出口", ip + "  " + geo));
            }
        } catch (Exception e) {
            r.items.add(Item.warn("DNS 出口", "没查到（edns.ip-api.com 连不上）", "过一会儿再查"));
        }
    }

    private static void addUdp(Result r, Map<String, String> countryOf) {
        String ip = null;
        for (String[] server : STUN) {
            ip = stun(server[0], Integer.parseInt(server[1]));
            if (ip != null) {
                break;
            }
        }
        if (ip == null) {
            r.items.add(Item.pass("UDP 出口", "UDP 出不去，不会从这里泄露"));
            return;
        }
        String loc = countryOf.get(ip);
        if (loc == null) {
            try {
                JSONObject j = new JSONObject(get("http://ip-api.com/json/" + ip + "?fields=status,countryCode"));
                loc = j.optString("countryCode", "");
            } catch (Exception e) {
                loc = "";
            }
        }
        if (loc.isEmpty()) {
            r.items.add(Item.warn("UDP 出口", ip + "，查不到归属地", "过一会儿再查"));
        } else if (Regions.supported(loc)) {
            r.items.add(Item.pass("UDP 出口", ip + "  " + Regions.name(loc)));
        } else {
            r.items.add(Item.warn("UDP 出口", ip + "  " + Regions.name(loc) + "。UDP 没走代理，语音通话这类功能会暴露这个地址",
                    "在路由器或 VPN 里让 UDP 也走代理，或直接拦掉 STUN"));
        }
    }

    // ---------------------------------------------------------------- 网络

    /** Cloudflare 的 /cdn-cgi/trace，返回 key=value 文本。 */
    private static Exit trace(String url) {
        try {
            String ip = null;
            String loc = null;
            for (String line : get(url).split("\n")) {
                if (line.startsWith("ip=")) {
                    ip = line.substring(3).trim();
                } else if (line.startsWith("loc=")) {
                    loc = line.substring(4).trim();
                }
            }
            return ip == null || loc == null ? null : new Exit(ip, loc);
        } catch (Exception e) {
            return null;
        }
    }

    private static String get(String url) throws Exception {
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        try {
            c.setConnectTimeout(5000);
            c.setReadTimeout(6000);
            c.setUseCaches(false);
            c.setRequestProperty("Accept", "*/*");
            int code = c.getResponseCode();
            if (code != 200) {
                throw new IllegalStateException("HTTP " + code);
            }
            try (InputStream in = c.getInputStream()) {
                ByteArrayOutputStream out = new ByteArrayOutputStream();
                byte[] buf = new byte[4096];
                int n;
                while ((n = in.read(buf)) > 0 && out.size() < 65536) {
                    out.write(buf, 0, n);
                }
                return out.toString("UTF-8");
            }
        } finally {
            c.disconnect();
        }
    }

    /** 发一个 STUN 绑定请求（RFC 5389），返回服务器看到的本机公网 IPv4；不通返回 null。 */
    private static String stun(String host, int port) {
        try (DatagramSocket socket = new DatagramSocket()) {
            InetAddress target = null;
            for (InetAddress a : InetAddress.getAllByName(host)) {
                if (a instanceof Inet4Address) {
                    target = a;
                    break;
                }
            }
            if (target == null) {
                return null;
            }
            byte[] req = new byte[20];
            req[1] = 0x01;
            req[4] = 0x21;
            req[5] = 0x12;
            req[6] = (byte) 0xA4;
            req[7] = 0x42;
            byte[] id = new byte[12];
            new SecureRandom().nextBytes(id);
            System.arraycopy(id, 0, req, 8, 12);
            socket.setSoTimeout(2500);
            socket.send(new DatagramPacket(req, req.length, target, port));
            byte[] buf = new byte[512];
            DatagramPacket resp = new DatagramPacket(buf, buf.length);
            socket.receive(resp);
            int len = resp.getLength();
            if (len < 20 || buf[0] != 0x01 || buf[1] != 0x01) {
                return null;
            }
            int pos = 20;
            while (pos + 4 <= len) {
                int type = ((buf[pos] & 0xff) << 8) | (buf[pos + 1] & 0xff);
                int alen = ((buf[pos + 2] & 0xff) << 8) | (buf[pos + 3] & 0xff);
                int v = pos + 4;
                if ((type == 0x0020 || type == 0x0001) && alen >= 8 && v + 8 <= len && buf[v + 1] == 0x01) {
                    int[] o = new int[4];
                    for (int i = 0; i < 4; i++) {
                        o[i] = buf[v + 4 + i] & 0xff;
                        if (type == 0x0020) {
                            o[i] ^= req[4 + i] & 0xff;
                        }
                    }
                    return o[0] + "." + o[1] + "." + o[2] + "." + o[3];
                }
                pos = v + ((alen + 3) & ~3);
            }
            return null;
        } catch (Exception e) {
            return null;
        }
    }

    private static String random(int n) {
        String chars = "abcdefghijklmnopqrstuvwxyz0123456789";
        SecureRandom rnd = new SecureRandom();
        StringBuilder sb = new StringBuilder(n);
        for (int i = 0; i < n; i++) {
            sb.append(chars.charAt(rnd.nextInt(chars.length())));
        }
        return sb.toString();
    }

    private static String utc(int offsetSeconds) {
        int m = Math.abs(offsetSeconds) / 60;
        String s = "UTC" + (offsetSeconds < 0 ? "-" : "+") + (m / 60);
        return m % 60 == 0 ? s : s + ":" + String.format(Locale.ROOT, "%02d", m % 60);
    }

    private static String firstNonEmpty(String... values) {
        for (String v : values) {
            if (v != null && !v.trim().isEmpty()) {
                return v.trim();
            }
        }
        return "";
    }
}
