# StreamX

Telegram Android 客户端 [Nagram](https://github.com/NextAlone/Nagram) 的实验分支，专注**媒体播放**这一条线上的修补与改造。

> 实验性代码，可用性不做保证，随时可能重写或回退。

## 在做什么

- 复现并修复「视频播放设置」相关的行为不一致：倍速、自动播放、循环、画质切换
- 网络抖动时让播放器更快回落到可用状态，而不是长期卡在缓冲
- 摸清流式播放与预览的边界情况，确认无回归后再考虑上提

主线只有 `dev` 一个分支：**dev 是唯一正确来源**，其余分支和快照都视为临时产物。

## 与上游的关系

- 基于 Nagram（其上游为 Telegram for Android）
- 不是 Telegram 官方客户端，与 Telegram 无任何隶属关系
- 本项目以 **GPL-3.0** 发布，见 [LICENSE](LICENSE)

## 构建

需要自备 Telegram API 凭据（[my.telegram.org](https://my.telegram.org) 申请），仓库中不含任何凭据：

```properties
# local.properties，或同名环境变量
TELEGRAM_APP_ID=0
TELEGRAM_APP_HASH=00000000000000000000000000000000
```

```bash
./gradlew assembleRelease
```

环境：JDK 17+、Android SDK、NDK（具体版本以 `TMessagesProj/build.gradle` 为准）。

## 发行

[Releases](https://github.com/Yuanixx/StreamX/releases) 里是本项目自构建的 dev 包，仅用于安装测试：

- `dev-*`：指定提交的定点构建
- `staging`：dev 最新提交的自动构建

目前只发 `arm64-v8a`。这里不是 Telegram 的正式发行渠道，不要把包分发给他人使用。
