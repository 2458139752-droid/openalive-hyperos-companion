# OpenAlive HyperOS Companion（澎湃息屏桥）

为小米澎湃 HyperOS 写的独立 LSPosed 配套桥接模块，作用是**优化 / 补齐息屏（AOD）段**：让 OpenAlive 的连贯动画在小米设备上息屏时也能正常显示，并藏掉官方 AOD 时钟 / 电量叠加、保留关屏连贯动画。

> **必须配合原作者的 OpenAlive 本体使用。** 本模块只是配套桥接，不含 OpenAlive 本体，单独装没有效果。
> 原项目：**Maga-King / OpenAlive** — https://github.com/Maga-King/OpenAlive
> 请先按原作者说明安装并配置好 OpenAlive 本体（锁屏 → 桌面连贯动画由原版负责），再装本模块补息屏段。

## 与 OpenAlive 的关系

- 本项目是独立编写的配套模块，**不修改、不分发 OpenAlive 本体**，不包含魅族 / Flyme 的壁纸、字体、UI 或其他素材。
- 锁屏 → 桌面连贯动画由原作者的 OpenAlive 负责，**本模块不碰那一段**，只补息屏（AOD）段。
- OpenAlive 的版权与素材授权归原作者 Maga-King 及其权利人所有，使用本体请遵循原仓库的许可与说明。

## 适配设备

- 小米设备 / 澎湃 HyperOS，小米 15 实测（HyperOS 3.0.3、Android 16、KernelSU + LSPosed API 102）。
- 其他小米机型 / HyperOS 版本未逐一实测，系统类名不同可能导致部分功能失效，欢迎反馈日志。

## 功能（v2.8）

- 息屏桥接：识别全屏 AOD 样式、同步 doze 状态，息屏时正常显示 OpenAlive 效果（需在系统息屏设置中选「跟随锁屏显示」）。
- 藏官方叠加：息屏时隐藏官方 AOD 时钟 / 日期 / 右上角电量，避免和 OpenAlive 画面叠在一起；关屏瞬间同步隐藏，不再残留约两秒。
- 关屏连贯动画：按电源键关屏保留连贯动画（`animate=true`）。
- 亮屏恢复：黑屏 → 亮屏时延迟约 0.8 秒再渐入恢复官方时钟，避免时钟先跳出来；直接解锁不受影响。
- 通知完全原生：锁屏 / 息屏通知不做堆叠、不做自绘层，就是系统原生样式。
- 流畅优先：连续开关屏做了防卡处理（扫描缓存、防抖合并、节流）。

## 已知取舍

- 桌面壁纸会被锁屏壁纸同步顶掉（全天候样式覆盖的副作用）。曾尝试只在息屏 / 锁屏未解锁时强制样式，但连续锁屏会卡、重启动画不流畅，最终按「流畅优先」退回，接受这个取舍。
- 全屏息屏本身耗电明显；本模块不做自动熄屏，息屏时长请在系统设置里自行控制。

## 安装

1. 先安装原作者的 OpenAlive 本体并确认锁屏 → 桌面连贯动画可用：https://github.com/Maga-King/OpenAlive
2. 设备需 Root + LSPosed。安装本模块 APK，在 LSPosed 中启用，作用域**同时勾选「系统界面」(`com.android.systemui`) 和「息屏显示」(`com.miui.aod`)**（清单作用域含 `android`、`com.android.systemui`、`com.miui.aod`，请全部勾选）。只勾一个会导致息屏段不生效。
3. 系统息屏设置选「跟随锁屏显示」。
4. 更新模块后需杀掉 `com.android.systemui` / `com.miui.aod` 进程或重启，否则旧代码还在跑。一条命令版（Termux，root）：

```bash
su -c 'killall com.android.systemui; killall com.miui.aod'
```

5. 异常时抓日志 tag `OpenAliveHyperOS`，例如关屏藏电量看 `battery hidden sync ... sinceScreenOffMs=...`。

## 构建

需要 JDK 17 与 Android SDK（platform android-35、build-tools 35.0.0）。把工具链路径设为环境变量 `ANDROID_TOOLCHAIN`（目录内含 `jdk17/` 与 `sdk/`），签名密码可用环境变量 `KEYSTORE_PASSWORD` / `KEY_PASSWORD` 覆盖，然后：

```bash
bash build.sh
```

产物在 `build/output.apk`。签名密钥在本地生成（`local-dev.jks`，已被 .gitignore 排除），不要把自己的 keystore 提交到仓库。

## 免责声明

个人实验项目，与小米、魅族及 OpenAlive 原作者无隶属或官方授权关系。使用 Root / LSPosed 模块有系统不稳定、应用兼容等风险，请自行评估并备份重要数据，保留通过 LSPosed 或 Recovery 禁用模块的途径。作者不对使用后果负责。

## 许可证

MIT（本仓库自有代码）。OpenAlive 本体及其素材的权利归原作者 Maga-King 与相关权利人所有，本仓库不包含其本体与素材。
