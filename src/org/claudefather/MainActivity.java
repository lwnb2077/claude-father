package org.claudefather;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.ActivityNotFoundException;
import android.content.Intent;
import android.content.res.ColorStateList;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.List;
import java.util.Locale;

/**
 * 打开 Claude 之前先看一眼的那一屏。
 *
 * 本应用不启动也不绑定 Claude：Claude 的主界面会读取启动来源，
 * 由本应用代为启动会把本应用的包名交给它。通过后由用户回桌面自己点。
 *
 * 界面规矩见仓库根目录的 DESIGN.md。
 */
public final class MainActivity extends Activity {

    /** 停在前台时每隔这么久静默复查一次本机状态。 */
    private static final long RECHECK_MS = 3000;
    /** 出口 IP 的结果过这么久就不再作数。 */
    private static final long IP_TTL_MS = 10 * 60 * 1000;

    private final Handler main = new Handler(Looper.getMainLooper());
    private final Runnable recheck = () -> runChecks(true);

    private Prefs prefs;
    private int bg, surface, ink, muted, line, pass, warn, warnInk, warnBg, fail, failInk, failBg;

    private TextView stamp;
    private View signal;
    private TextView headline;
    private TextView sub;
    private LinearLayout content;
    private TextView action;

    private int runId;
    private boolean resumed;
    private boolean running;
    private LocalChecks.Snapshot last;
    private IpProbe.Result ip;
    private boolean ipRunning;
    private String ipStep = "";
    private String rendered = "";

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        prefs = new Prefs(this);
        bg = getColor(R.color.bg);
        surface = getColor(R.color.surface);
        ink = getColor(R.color.ink);
        muted = getColor(R.color.muted);
        line = getColor(R.color.line);
        pass = getColor(R.color.pass);
        warn = getColor(R.color.warn);
        warnInk = getColor(R.color.warn_ink);
        warnBg = getColor(R.color.warn_bg);
        fail = getColor(R.color.fail);
        failInk = getColor(R.color.fail_ink);
        failBg = getColor(R.color.fail_bg);

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setFitsSystemWindows(true);
        root.setBackgroundColor(bg);
        root.setPadding(dp(24), dp(18), dp(24), dp(20));

        LinearLayout top = new LinearLayout(this);
        top.setGravity(Gravity.CENTER_VERTICAL);
        TextView name = text(13, 600, muted);
        name.setText("Claude Father");
        top.addView(name, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        stamp = text(13, 400, muted);
        top.addView(stamp);
        root.addView(top);

        signal = new View(this);
        LinearLayout.LayoutParams sl = new LinearLayout.LayoutParams(dp(44), dp(6));
        sl.topMargin = dp(30);
        root.addView(signal, sl);

        headline = text(32, 700, ink);
        headline.setLetterSpacing(-0.01f);
        root.addView(headline, margins(0, 16, 0, 0));

        sub = text(15, 400, muted);
        sub.setLineSpacing(0, 1.35f);
        root.addView(sub, margins(0, 8, 0, 0));

        ScrollView scroll = new ScrollView(this);
        scroll.setVerticalScrollBarEnabled(false);
        scroll.setOverScrollMode(View.OVER_SCROLL_IF_CONTENT_SCROLLS);
        content = new LinearLayout(this);
        content.setOrientation(LinearLayout.VERTICAL);
        content.setPadding(0, 0, 0, dp(12));
        scroll.addView(content);
        LinearLayout.LayoutParams scl = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f);
        scl.topMargin = dp(24);
        root.addView(scroll, scl);

        action = text(16, 600, ink);
        action.setGravity(Gravity.CENTER);
        action.setClickable(true);
        action.setFocusable(true);
        LinearLayout.LayoutParams al = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(56));
        al.topMargin = dp(12);
        root.addView(action, al);

        setContentView(root);
    }

    @Override
    protected void onResume() {
        super.onResume();
        resumed = true;
        if (prefs.mode() == null) {
            // 第一次打开：手机上开着 VPN 就按手机 VPN 的用法来，否则按路由器翻墙
            LocalChecks.Snapshot probe = LocalChecks.collect(this, prefs);
            prefs.setMode(probe.vpnActive ? Prefs.MODE_VPN : Prefs.MODE_ROUTER);
        }
        runChecks(false);
    }

    @Override
    protected void onPause() {
        // 离开前台后旧结果作废，回来必须重新检查
        resumed = false;
        ++runId;
        running = false;
        main.removeCallbacks(recheck);
        showPending();
        super.onPause();
    }

    private void showPending() {
        rendered = "";
        last = null;
        stamp.setText("");
        signal.setBackground(pill(line, dp(3)));
        headline.setText("正在检查");
        sub.setText("");
        content.removeAllViews();
        action.setVisibility(View.INVISIBLE);
    }

    /** @param silent 为真时不清空界面，只在结果变了以后替换（用于前台定时复查）。 */
    private void runChecks(boolean silent) {
        main.removeCallbacks(recheck);
        if (!resumed) {
            return;
        }
        if (running && silent) {
            main.postDelayed(recheck, RECHECK_MS);
            return;
        }
        final int id = ++runId;
        running = true;
        if (!silent) {
            showPending();
        }
        new Thread(() -> {
            final LocalChecks.Snapshot snap = LocalChecks.collect(this, prefs);
            main.post(() -> {
                if (id != runId || !resumed || isFinishing() || isDestroyed()) {
                    return;
                }
                running = false;
                last = snap;
                render();
                main.postDelayed(recheck, RECHECK_MS);
            });
        }, "local-checks").start();
    }

    // ---------------------------------------------------------------- 出口 IP

    private boolean ipFresh() {
        return ip != null && last != null && ip.netSig.equals(last.netSig)
                && System.currentTimeMillis() - ip.at < IP_TTL_MS;
    }

    private void askIpCheck() {
        new AlertDialog.Builder(this)
                .setTitle("查出口 IP")
                .setMessage("会访问 medium.com、cloudflare.com、ip-api.com 和一个 STUN 服务器，它们会看到你的出口 IP。\n\n"
                        + "要不要同时问一次 claude.ai？问了才知道 Claude 实际看到的是哪个出口，"
                        + "但会在打开 Claude 之前，先留下一次来自这台手机的请求。不问的话，用上面那些海外网站看到的出口代替。")
                .setPositiveButton("只查海外出口", (d, w) -> startIpCheck(false))
                .setNeutralButton("也问 claude.ai", (d, w) -> startIpCheck(true))
                .setNegativeButton("取消", null)
                .show();
    }

    private void startIpCheck(boolean askClaude) {
        if (ipRunning || last == null) {
            return;
        }
        ipRunning = true;
        ipStep = "正在查";
        ip = null;
        render();
        final String sig = last.netSig;
        new Thread(() -> {
            final IpProbe.Result r = IpProbe.run(sig, askClaude, step -> main.post(() -> {
                ipStep = step;
                if (resumed) {
                    render();
                }
            }));
            main.post(() -> {
                ipRunning = false;
                ip = r;
                if (resumed && last != null) {
                    render();
                }
            });
        }, "ip-probe").start();
    }

    // ---------------------------------------------------------------- 画界面

    private void render() {
        if (last == null) {
            return;
        }
        stamp.setText(new SimpleDateFormat("HH:mm:ss", Locale.ROOT).format(new Date()) + " 查过");
        boolean fresh = ipFresh();
        List<Item> local = last.items;
        List<Item> net = fresh ? ip.items : null;

        // 内容没变就不重画，免得每 3 秒闪一下、滚动位置被重置
        StringBuilder sigb = new StringBuilder(prefs.mode()).append(ipRunning).append(ipStep).append(fresh)
                .append(ip == null ? 0 : ip.at).append(ip != null && ip.askedClaude).append(prefs.trustedGateway());
        for (Item it : local) {
            sigb.append('|').append(it.name).append(it.level).append(it.text);
        }
        String sig = sigb.toString();
        if (sig.equals(rendered)) {
            return;
        }
        rendered = sig;

        int fails = count(local, Item.FAIL) + (net == null ? 0 : count(net, Item.FAIL));
        int warns = count(local, Item.WARN) + (net == null ? 0 : count(net, Item.WARN));
        int passes = count(local, Item.PASS);

        if (fails > 0) {
            signal.setBackground(pill(fail, dp(3)));
            headline.setText("先别打开 Claude");
            sub.setText("有 " + fails + " 项要处理。处理完这里会自己更新。");
        } else if (!fresh) {
            signal.setBackground(pill(pass, dp(3)));
            headline.setText("本机没问题");
            sub.setText("手机这边 " + passes + " 项都符合" + (warns > 0 ? "，另有 " + warns + " 条提示" : "")
                    + "。出口 IP 还没查，想确认就点下面的“查出口 IP”。");
        } else if (!ip.askedClaude) {
            signal.setBackground(pill(pass, dp(3)));
            headline.setText("本机没问题");
            sub.setText("海外出口也符合" + (warns > 0 ? "，另有 " + warns + " 条提示" : "")
                    + "。没有问 claude.ai，如果你给 Claude 单独分流，它实际走的出口可能不是这个。");
        } else {
            signal.setBackground(pill(pass, dp(3)));
            headline.setText("可以打开 Claude");
            sub.setText("本机和出口都符合" + (warns > 0 ? "，另有 " + warns + " 条提示" : "")
                    + "。这只是此刻的状态，用 Claude 的时候别动网络。");
        }

        content.removeAllViews();
        addCards(local, Item.FAIL);
        if (net != null) {
            addCards(net, Item.FAIL);
        }
        addCards(local, Item.WARN);
        if (net != null) {
            addCards(net, Item.WARN);
        }

        addLabel("出口 IP");
        addIpBlock(fresh);

        addLabel("本机");
        boolean first = true;
        for (Item it : local) {
            if (it.level == Item.PASS) {
                addRow(it.name, it.text, first, null);
                first = false;
            }
        }
        if (first) {
            addNote("还没有符合的项目。");
        }

        addLabel("设置");
        boolean vpn = Prefs.MODE_VPN.equals(prefs.mode());
        addRow("翻墙方式", vpn ? "手机 VPN" : "路由器", true, v -> chooseMode());
        if (!vpn) {
            String gw = prefs.trustedGateway();
            addRow("可信网络", gw == null ? "没设" : gw, false, v -> editTrust());
        }
        addRow("源码和说明", "github.com/" + BuildInfo.REPO, false, v -> openRepo());

        action.setVisibility(View.VISIBLE);
        if (fails == 0) {
            styleAction(true);
            action.setText("回到桌面");
            action.setOnClickListener(v -> goHome());
        } else {
            styleAction(false);
            action.setText("重新检查");
            action.setOnClickListener(v -> runChecks(false));
        }
    }

    private static int count(List<Item> items, int level) {
        int n = 0;
        for (Item it : items) {
            if (it.level == level) {
                n++;
            }
        }
        return n;
    }

    /** 不通过和提示各自成卡，放在最上面。 */
    private void addCards(List<Item> items, int level) {
        boolean isFail = level == Item.FAIL;
        for (Item it : items) {
            if (it.level != level) {
                continue;
            }
            LinearLayout card = new LinearLayout(this);
            card.setOrientation(LinearLayout.VERTICAL);
            card.setBackground(pill(isFail ? failBg : warnBg, dp(20)));
            card.setPadding(dp(20), dp(18), dp(20), dp(20));

            TextView name = text(13, 600, isFail ? failInk : warnInk);
            name.setText(it.name);
            card.addView(name);

            TextView what = text(16, 500, ink);
            what.setLineSpacing(0, 1.3f);
            what.setText(it.text);
            card.addView(what, margins(0, 6, 0, 0));

            if (it.fix != null) {
                TextView fix = text(15, 400, ink);
                fix.setAlpha(0.82f);
                fix.setLineSpacing(0, 1.4f);
                fix.setText(it.fix);
                card.addView(fix, margins(0, 10, 0, 0));
            }
            if (it.action != null) {
                TextView b = text(15, 600, bg);
                b.setGravity(Gravity.CENTER);
                b.setBackground(ripple(pill(ink, dp(22)), dp(22)));
                b.setText(actionLabel(it.action));
                b.setClickable(true);
                b.setFocusable(true);
                final String act = it.action;
                b.setOnClickListener(v -> runAction(act));
                LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(44));
                lp.topMargin = dp(16);
                card.addView(b, lp);
            }
            content.addView(card, margins(0, 0, 0, 12));
        }
    }

    private static String actionLabel(String action) {
        switch (action) {
            case Item.ACT_TRUST:
                return "把现在这个网络记为可信";
            case Item.ACT_MODE_VPN:
                return "我是靠手机 VPN 翻墙";
            default:
                return "我是靠路由器翻墙";
        }
    }

    private void runAction(String action) {
        switch (action) {
            case Item.ACT_TRUST:
                trustCurrent();
                break;
            case Item.ACT_MODE_VPN:
                setMode(Prefs.MODE_VPN);
                break;
            default:
                setMode(Prefs.MODE_ROUTER);
                break;
        }
    }

    private void addIpBlock(boolean fresh) {
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setBackground(pill(surface, dp(20)));
        box.setPadding(dp(20), dp(6), dp(20), dp(18));

        if (ipRunning) {
            TextView t = text(15, 400, muted);
            t.setText(ipStep + "…");
            box.addView(t, margins(0, 14, 0, 0));
        } else if (fresh) {
            boolean first = true;
            for (Item it : ip.items) {
                if (it.level == Item.PASS) {
                    box.addView(row(it.name, it.text, first, null));
                    first = false;
                }
            }
            TextView when = text(13, 400, muted);
            when.setLineSpacing(0, 1.35f);
            when.setText(new SimpleDateFormat("HH:mm", Locale.ROOT).format(new Date(ip.at)) + " 查的"
                    + (ip.askedClaude ? "" : "，没有问 claude.ai") + "。换了网络或过 10 分钟就不作数。");
            box.addView(when, margins(0, 12, 0, 0));
            box.addView(ipButton("再查一次"));
        } else {
            TextView t = text(15, 400, muted);
            t.setLineSpacing(0, 1.4f);
            t.setText(ip != null ? "网络变了或时间久了，上次的结果不作数了。"
                    : "还没查。查的时候才联网，会问你要不要同时请求 claude.ai。");
            box.addView(t, margins(0, 14, 0, 0));
            box.addView(ipButton("查出口 IP"));
        }
        content.addView(box, margins(0, 0, 0, 0));
    }

    private View ipButton(String label) {
        TextView b = text(15, 600, ink);
        b.setGravity(Gravity.CENTER);
        GradientDrawable shape = pill(0, dp(22));
        shape.setStroke(dp(1), muted);
        b.setBackground(ripple(shape, dp(22)));
        b.setText(label);
        b.setClickable(true);
        b.setFocusable(true);
        b.setOnClickListener(v -> askIpCheck());
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(44));
        lp.topMargin = dp(16);
        b.setLayoutParams(lp);
        return b;
    }

    private void addLabel(String label) {
        TextView t = text(13, 600, muted);
        t.setText(label);
        content.addView(t, margins(0, 24, 0, 8));
    }

    private void addNote(String note) {
        TextView t = text(15, 400, muted);
        t.setText(note);
        content.addView(t, margins(0, 8, 0, 0));
    }

    private void addRow(String name, String value, boolean first, View.OnClickListener onClick) {
        content.addView(row(name, value, first, onClick));
    }

    /** 一行读数：左边是项目，右边是读到的值。通过的值用绿色，不画图标；设置行的值用正文色。 */
    private View row(String name, String value, boolean first, View.OnClickListener onClick) {
        LinearLayout wrap = new LinearLayout(this);
        wrap.setOrientation(LinearLayout.VERTICAL);
        if (!first) {
            View rule = new View(this);
            rule.setBackgroundColor(line);
            wrap.addView(rule, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 1));
        }
        LinearLayout r = new LinearLayout(this);
        r.setPadding(0, dp(15), 0, dp(15));
        TextView n = text(16, 500, ink);
        n.setText(name);
        r.addView(n);
        TextView v = text(15, 500, onClick == null ? pass : ink);
        v.setLineSpacing(0, 1.3f);
        v.setGravity(Gravity.END);
        v.setPadding(dp(20), dp(1), 0, 0);
        v.setText(value);
        r.addView(v, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        if (onClick != null) {
            r.setClickable(true);
            r.setFocusable(true);
            r.setOnClickListener(onClick);
            r.setBackground(new RippleDrawable(ColorStateList.valueOf(line), null, pill(0xFFFFFFFF, 0)));
        }
        wrap.addView(r);
        return wrap;
    }

    private void styleAction(boolean primary) {
        GradientDrawable shape = pill(primary ? ink : 0, dp(28));
        if (!primary) {
            shape.setStroke(dp(1), muted);
        }
        action.setBackground(ripple(shape, dp(28)));
        action.setTextColor(primary ? bg : ink);
    }

    // ---------------------------------------------------------------- 设置

    private void chooseMode() {
        final String[] values = {Prefs.MODE_ROUTER, Prefs.MODE_VPN};
        String[] labels = {"路由器翻墙，手机上不开 VPN", "手机上开 VPN 翻墙"};
        int checked = Prefs.MODE_VPN.equals(prefs.mode()) ? 1 : 0;
        new AlertDialog.Builder(this)
                .setTitle("你是怎么翻墙的")
                .setSingleChoiceItems(labels, checked, (d, which) -> {
                    d.dismiss();
                    setMode(values[which]);
                })
                .setNegativeButton("取消", null)
                .show();
    }

    private void setMode(String mode) {
        prefs.setMode(mode);
        runChecks(false);
    }

    private void editTrust() {
        String gw = prefs.trustedGateway();
        String now = last == null || last.gateway == null || last.gateway.isEmpty() ? null : last.gateway;
        AlertDialog.Builder b = new AlertDialog.Builder(this).setTitle("可信网络");
        b.setMessage((gw == null ? "还没设。" : "记下的路由器是 " + gw + "，DNS 是 " + String.join("、", prefs.trustedDns()) + "。")
                + (now == null ? "\n\n现在没连到带网关的网络。" : "\n\n现在连着的网络，路由器是 " + now + "。")
                + "\n\n只有连着记下的这个网络时才算通过。");
        if (now != null) {
            b.setPositiveButton("记为现在这个", (d, w) -> trustCurrent());
        }
        if (gw != null) {
            b.setNeutralButton("清除", (d, w) -> {
                prefs.clearTrust();
                runChecks(false);
            });
        }
        b.setNegativeButton("取消", null).show();
    }

    private void trustCurrent() {
        if (last == null || last.gateway == null || last.gateway.isEmpty() || last.dns.isEmpty()) {
            new AlertDialog.Builder(this).setMessage("现在的网络读不到唯一的网关和 DNS，记不了。先连上翻墙路由器的 Wi‑Fi。")
                    .setPositiveButton("好", null).show();
            return;
        }
        prefs.trust(last.gateway, last.dns);
        runChecks(false);
    }

    private void openRepo() {
        try {
            startActivity(new Intent(Intent.ACTION_VIEW, android.net.Uri.parse("https://github.com/" + BuildInfo.REPO)));
        } catch (ActivityNotFoundException | SecurityException e) {
            // 没有浏览器就算了
        }
    }

    private void goHome() {
        Intent home = new Intent(Intent.ACTION_MAIN);
        home.addCategory(Intent.CATEGORY_HOME);
        home.setFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        try {
            startActivity(home);
            finish();
        } catch (ActivityNotFoundException | SecurityException e) {
            sub.setText("回不了桌面，请用系统的主屏幕手势。");
        }
    }

    // ---------------------------------------------------------------- 小工具

    private TextView text(float sp, int weight, int color) {
        TextView t = new TextView(this);
        t.setTextSize(TypedValue.COMPLEX_UNIT_SP, sp);
        t.setTextColor(color);
        if (Build.VERSION.SDK_INT >= 28) {
            t.setTypeface(Typeface.create(Typeface.DEFAULT, weight, false));
        } else {
            t.setTypeface(weight >= 600 ? Typeface.DEFAULT_BOLD : Typeface.DEFAULT);
        }
        return t;
    }

    private static GradientDrawable pill(int color, float radius) {
        GradientDrawable d = new GradientDrawable();
        d.setColor(color);
        d.setCornerRadius(radius);
        return d;
    }

    private RippleDrawable ripple(GradientDrawable shape, float radius) {
        return new RippleDrawable(ColorStateList.valueOf(0x33808080), shape, pill(0xFFFFFFFF, radius));
    }

    private LinearLayout.LayoutParams margins(int l, int t, int r, int b) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.setMargins(dp(l), dp(t), dp(r), dp(b));
        return lp;
    }

    private int dp(int v) {
        return Math.round(v * getResources().getDisplayMetrics().density);
    }
}
