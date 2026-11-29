# StatusBarPerfMon

HyperOS 3 状态栏实时性能监控 Xposed 模块（基于 libxposed API 102），支持在状态栏实时显示 CPU 与内存占用。

## 主要特性

- **多位置挂载**：支持“右侧图标旁”（原生网速槽位，自动适配控制中心动效与锁屏 PIN 隐藏，并可选网速左侧/右侧）、“最右侧”与“左侧时钟旁”。
- **灵活排版与格式**：支持双行/单行紧凑布局、内存百分比 / 已用总量 / 剩余可用三种格式、`CPU/RAM` 与 `C/M` 标签风格及 0.5s–3s 刷新间隔。
- **样式与自适应着色**：支持网速同款 / 系统默认 / MiSans / 等宽字体、字号/行距/边距调节、一键匹配原生网速样式，以及深浅色状态栏自动反色。
- **稳定采集机制**：优先通过 `system_server` Binder 桥接采集 `/proc/stat` 与 `/proc/meminfo`，无系统框架作用域时平滑降级到直读或内存模式，息屏自动暂停采样。

## 使用要求

- Android 12+（`minSdk = 31`），适配 HyperOS 3 SystemUI
- 支持 libxposed API 102 的框架（如 LSPosed）
- 推荐作用域：
  - `com.android.systemui`（系统界面，必需）
  - `android`（系统框架，推荐，用于绕过 SELinux 限制读取完整 CPU 数据）

## 开源许可证

本项目基于 [GNU General Public License v3.0](LICENSE) 开源。
