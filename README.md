# Claude Father

打开 Claude 安卓应用之前，先看一眼手机现在的环境对不对。

Claude 安卓版内置一套设备校验，能读到手机连着哪国的基站、SIM 是哪国的、有没有开 VPN、系统代理、DNS、时区、语言等几百项状态。这些里有不少是你平时随手就会改变的：关了飞行模式、换了个 Wi‑Fi、VPN 掉了。Claude Father 把其中你能控制的那些逐项读出来，告诉你哪项不对、怎么改。

<img src="docs/dark.png" width="280" alt="深色界面"> <img src="docs/light.png" width="280" alt="浅色界面">

它只读、只提示，不修改任何设置，不伪装任何信息，也不启动 Claude。

支持 Android 8.0 及以上的各品牌手机。安装包约 45 KB，纯 Java，没有第三方依赖。

## 它查什么

### 本机（不联网）

| 项目 | 不通过的情形 |
| --- | --- |
| 基站 | 手机连着不支持地区的基站。没插卡也会搜基站，所以在中国大陆只有开飞行模式才能清掉 |
| SIM 卡 | 启用着不支持地区的 SIM 或 eSIM |
| 时区 | 中国大陆、香港、澳门的时区；“自动设置时区”开着时给提示 |
| 系统语言 | 语言列表里有地区为 CN/HK/MO 的条目 |
| Claude 定位权限 | Claude 应用拿着位置权限 |
| 调试 | 读得到的调试开关开着（只提示） |
| IPv6 | 手机有公网 IPv6 而翻墙线路没接管它 |

按翻墙方式不同，还有：

| 路由器翻墙（手机不开 VPN） | 手机 VPN 翻墙 |
| --- | --- |
| 默认网络必须是 Wi‑Fi 或网线，不能是蜂窝数据 | VPN 必须连着 |
| 手机上不能有 VPN 或隧道网卡 | VPN 设了系统代理时给提示 |
| 不能设系统代理 | |
| 网关和 DNS 必须是你记下的那个“可信网络” | |
| 本机常见代理端口不能有程序在监听 | |

第一次打开时按手机上有没有开 VPN 自动选一种，可以在最下面的设置里改。

支持地区以 [Anthropic 官方清单](https://www.anthropic.com/supported-countries) 为准（2026-11-12 生效版，185 个国家和地区及其属地），写在 `Regions.java` 里。

### 出口 IP（点了按钮才联网）

| 项目 | 怎么查 | 不通过或提示的情形 |
| --- | --- | --- |
| 海外出口 | 访问一个被墙网站的 Cloudflare trace（medium.com，不通则换 quora.com、pixiv.net） | 连不上，或出口不在支持地区 |
| Claude 出口 | 访问 `claude.ai/cdn-cgi/trace`。**每次都会先问你**，不同意就不查 | 出口不在支持地区 |
| 普通网站出口 | `www.cloudflare.com/cdn-cgi/trace` | 只展示。分流环境下这里是国内直连，属正常 |
| 出口类型 | ip-api.com | 机房 IP、被标记为代理时给提示 |
| 时区与出口 | 比较手机时区和出口所在时区 | 不一致时给提示 |
| DNS 出口 | edns.ip-api.com | 域名解析从中国大陆、香港、澳门发出 |
| UDP 出口 | 向 stun.cloudflare.com 发一个 STUN 请求 | UDP 从不支持地区出去时给提示 |

“海外出口”不一定等于 Claude 实际走的出口：如果你给 Claude 单独分流，两者会不同。想看到真实的那个，只能同意请求 claude.ai；这会在打开 Claude 之前留下一次来自这台手机的请求，要不要由你定。

结果只在当前网络上、10 分钟内作数。

## 它做不到什么

- **拦不住你直接点 Claude 图标。** 安卓不允许普通应用阻止别的应用启动。建议把 Claude 图标从桌面挪走，养成先点它的习惯。
- **只代表点开那一刻。** Claude 开着的时候你再关飞行模式，它照样读得到。
- **不保证覆盖 Claude 读取的全部信号。** 校验脚本由服务器下发且加密，实际读了什么无法从安装包里确定。这里只覆盖用户自己会改变的那部分。
- **读不到 Wi‑Fi 通话的注册状态**，只能靠有没有 ipsec 隧道网卡间接判断。
- **新系统的设置接口会对普通应用隐藏部分开关。** 在 Pixel 7（Android 17）上实测，开发者选项和 USB 调试实际开着，从设置接口读到的却是关；但无线调试读得到，USB 调试也能从系统属性 `sys.usb.config` 看出来。所以调试项两条路都查。
- **出口类型和风险判断来自第三方数据**，不是 Anthropic 的内部评分。
- **不能代替遵守服务条款。** Anthropic 的政策以用户真实所在地为准，这个工具不改变这一点，后果自负。

## 隐私

- 不申请位置、电话、存储等任何危险权限，只有 `INTERNET` 和 `ACCESS_NETWORK_STATE`。
- 不点“查出口 IP”就不访问任何外部地址（探测本机 `127.0.0.1` 端口不算）。
- 没有统计、没有上报、没有自己的服务器。设置只存在本机。
- ip-api.com 的免费接口只有 HTTP，所以对出口 IP 属性和 DNS 出口的查询是明文的，内容只有被查的出口 IP。

## 安装

到 [Releases](../../releases) 下载 APK，在手机上点开安装。

## 自己构建

不用 Gradle。需要 Android SDK（build-tools 35.0.1 和 platforms/android-35）、JDK 17、Python 3，在 Windows 上用 PowerShell 7 运行：

```powershell
pwsh -File build.ps1 -InitSigningKey
```

第一次加 `-InitSigningKey` 生成签名密钥（默认放在被忽略的 `signing/` 目录，可用 `-SigningDir` 指到仓库外），以后去掉这个参数。产物在 `dist/`。目前只有 Windows 的构建脚本。

## 代码结构

| 文件 | 内容 |
| --- | --- |
| `LocalChecks.java` | 本机检查 |
| `IpProbe.java` | 出口 IP 检测 |
| `Regions.java` | 支持地区清单 |
| `MainActivity.java` | 界面，规矩见 [DESIGN.md](DESIGN.md) |

## 说明

本项目与 Anthropic 无关。Claude 是 Anthropic 的商标。

[MIT 许可](LICENSE)。

---

**English.** Claude Father is a tiny Android app (8.0+) that shows, before you open the Claude app, the device and network state other apps can read: cell network country, SIM country, VPN, proxy, gateway and DNS, IPv6, time zone, locale, and optionally your exit IP as seen by public services. It is read-only: it changes no settings, spoofs nothing, and does not launch Claude. It makes no network requests until you tap the exit-IP button. Not affiliated with Anthropic.
