# 给上游仓库的 issue / PR 正文

> 目标仓库：<https://github.com/Sorihiko/DangoMusic>
> 本仓库：`dango-party-server`（只装在服务端的 Fabric mod，GPL-3.0）
> 适用版本：Minecraft 26.3 / Fabric Loader 0.20.1 / Java 25 / DangoMusic 1.8.0

---

## 一、原 mod 的问题：专用服务器上「一起听歌」没有可用通道

`fabric.mod.json` 里是：

```json
"environment": "client",
"entrypoints": { "client": ["me.sorihiko.dango.fabric.DangoMusicFabric"] }
```

- `environment` 是 `client`，且只有 `client` 入口，没有服务端逻辑。
  把 jar 放进专用服 `mods/`，Fabric 会直接跳过它——服务器启动日志里
  `Loading N mods` 不会多出这一项（实测：43 → 43，而放进一个服务端 mod 后是 43 → 44）。
- 客户端 `ListenParty.pickForCreate()` 的逻辑是「当前服务器有 `dangomusic:party` 就用服务器，
  否则用 Firebase」。专用服上这个通道必然不存在，于是每次都退回 Firebase。
- Firebase 的匿名登录走 `identitytoolkit.googleapis.com`，国内直连超时；
  只有挂代理、或所有人在同一个 Firebase 项目里，才能用 Firebase 那条路。
- README 写的「局域网 / 内网穿透联机时直接经**房主的游戏**同步」，
  前提是**房主的游戏本身就是服务端**（单人存档点「对局域网开放」、或内网穿透指向房主的游戏）。
  用独立开服器（Paper/Fabric 专用服、面板服）时，房主只是其中一个客户端，这条路径不存在。

复现步骤（26.3 + Fabric 0.20.1 + 1.8.0）：

1. 专用服只装 `fabric-api`，启动 → 日志 `Loading 43 mods`；
2. 把 `DangoMusic-1.8.0+26.3-fabric.jar` 放进服务端 `mods/` 再启动 → 仍是 `Loading 43 mods`，
   mod 列表里没有 `dangomusic`；
3. 两个玩家进服，按 `M` → 一起听歌 → 建房 / 加入：房间码能用，但同步走的是 Firebase；
   国内无代理时表现为「连不上 Firebase 数据库」/「创建房间失败（-1）」。

## 二、这个服务端 mod 修复了什么

按 `ServerTransport` / `PartyNet` / `PartyServer` 的线上协议，在服务端**独立实现**同一条通道，
客户端一行代码都不用改：

| 项 | 实现 |
|---|---|
| 通道 | `dangomusic:party`，载荷 `Frame(String)`（`writeUtf(32767)`），与客户端 `PartyNetwork.Frame` 完全一致 |
| 分片 | `msgId|第几块|共几块|内容`，每块 8000 字符，与 `PartyNet` 一致；30s 未拼齐丢弃 |
| 请求 | `hello` / `time` / `get` / `put` / `putIf` / `patch` / `delete` / `listen` / `unlisten` |
| 应答 | `{"re":id,"status":200,"value":…,"etag":…,"protocol":1,"uid":…,"now":…}`；`412 / 403 / 400` |
| 推送 | `{"ev":sub,"data":…}`；先回应答再推送（与上游顺序一致），且不在持锁时做网络 I/O |
| ETag | `sha256(value ?: "null")` 前 12 字节十六进制；`putIf` 不一致回 412 |
| 时间戳 | 写入前把 `{".sv":"timestamp"}` 换成服务器时间 |
| 写权限 | 与 `database.rules.json` 对齐：房主改房间；成员只能改自己的 `members/{uid}`；`req` 需成员且 `memberControl=true`；房主 10 分钟无心跳可被接管 |
| 清理 | 断线：删掉他开的房间与他在别人房间里的成员记录，并把变化推给监听者 |
| 防御 | 每玩家最多 32 条监听、整棵树最多 256 个房间 |

效果：

- 房间数据只存在服务端内存，**不经过 Firebase、不需要代理、不需要额外端口**；
- 客户端握手成功后就锁定这条线路（`ListenParty` 在房间里不再换传输层）；
- 通道是可选语义：没装这个 mod 的服务器、原版客户端照常，玩家自动退回 Firebase；
- 卸载即恢复原状（删 jar 重启）。

## 三、验证

1. **协议自测 32 项全过**（不需要 Minecraft）：握手、开房、ETag 冲突 412、成员写自己 /
   改 `state` 403、成员控制开关、监听推送与退订、应答先于推送的顺序、
   监听与房间上限、房主与成员的离线清理、弃置房接管。
2. **实机**（专用服，26.3 + Fabric 0.20.1，客户端 1.8.0）：

```
Loading 44 mods:
- dango-party-server 1.0.0
[dango-party] Listen Together relay ready on channel dangomusic:party (protocol 1)
[dango-party] 82ac8675-… channel dangomusic:party: known by client
[dango-party] e1983b42-… channel dangomusic:party: known by client
[dango-party] handshake from 82ac8675-… (protocol 1)
[dango-party] handshake from e1983b42-… (protocol 1)
```

`known by client` 证明 Fabric API 的通道协商成功，`handshake from` 证明
`ServerTransport.ready()` 通过、客户端已经改走服务器。

## 四、局限与上游可以做的改进

- 房间只在内存，重启即清空（与 Firebase 临时房间语义一致）；如果需要持久化，
  可以在服务端加一层落盘，但会影响「房主 10 分钟无心跳可接管」的语义，需要一起改。
- 协议号固定 1；客户端若升级并改协议，服务端需同步。
- 上游若要更彻底地解决，最干净的做法是把这个 jar 的 `environment` 改成 `*`，
  并在 fabric 平台层加一个 `main` 入口注册 `dangomusic:party` 的服务端接收器 ——
  上游其实已经有 `PartyServer` / `PartyNet` / `PartyStore`，缺的只是专用服上的加载与注册。
  在维护者愿意接受这个改动之前，本仓库作为**服务端专用 mod** 是零侵入的替代方案。

## 五、复现与使用

```powershell
# 构建 -> build/libs/dango-party-server-1.0.0.jar
powershell -File build.ps1
# 构建并装进服务器
powershell -File build.ps1 -Deploy
```

服务端把 jar 放进 `mods/`（与 `fabric-api-*.jar` 同级）后重启；客户端无需任何改动。
详细说明见仓库 `README.md`。
