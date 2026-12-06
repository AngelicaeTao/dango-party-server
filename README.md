# dango-party-server

只装在 **服务端** 的 Fabric mod：给 [DangoMusic](https://github.com/Sorihiko/DangoMusic) 的「一起听歌」
提供专用服务器的中转通道。玩家客户端不需要额外装任何东西（本来就装着 DangoMusic）。

- Minecraft **26.3** / Fabric Loader **0.20.1** / Java **25**
- 对应客户端 DangoMusic **1.8.0**（协议号 1）

---

## 原 mod 的问题

DangoMusic 的 `fabric.mod.json` 是：

```json
"environment": "client",
"entrypoints": { "client": ["me.sorihiko.dango.fabric.DangoMusicFabric"] }
```

`environment` 是 `client`、只有一个 `client` 入口，**没有服务端逻辑**。所以：

1. 把它的 jar 丢进专用服 `mods/`，Fabric 会直接跳过（服务器日志里 `Loading N mods` 不会多出它）；
2. 客户端 `ListenParty.pickForCreate()` 会先问「当前服务器有没有 `dangomusic:party` 通道」，
   专用服上必然没有，于是**退回 Firebase**；
3. 而 Firebase 的登录走 `identitytoolkit.googleapis.com`（国内直连超时），
   只有开着代理、或大家用同一个 Firebase 项目时才能一起听；
4. 上游 README 那句「局域网 / 内网穿透联机时直接经房主的游戏同步」只在
   **房主的游戏本身就是服务端**（单人存档点“对局域网开放”）时成立，专用服不适用。

换句话说：**在专用服上「一起听歌」根本没有可用的同步通道**，装不装那个 jar 都一样。

## 这个 mod 修复了什么

按客户端 `ServerTransport` / `PartyNet` / `PartyServer` 的线上协议，在服务端重新实现了同一条通道：

| 项 | 值 |
|---|---|
| 通道 | `dangomusic:party` |
| 载荷 | `Frame(String)`，`writeUtf(32767)` / `readUtf(32767)` |
| 分片 | `msgId|第几块|共几块|内容`，每块 8000 字符；30s 未拼齐丢弃 |
| 请求 | `{"id":n,"op":"hello\|time\|get\|put\|putIf\|patch\|delete\|listen\|unlisten","path":"rooms/…","value":…,"etag":"…","sub":n}` |
| 应答 | `{"re":id,"status":200,"value":…,"etag":"…","protocol":1,"uid":"…","now":…}`；失败 `412 / 403 / 400` |
| 推送 | `{"ev":sub,"data":…}`，先应答再推送 |
| ETag | `sha256(value ?: "null")` 前 12 字节十六进制 |
| 时间戳 | 写入前把 `{".sv":"timestamp"}` 换成服务器时间 |
| 写权限 | 与 `database.rules.json` 一致：房主改房间；成员只能改自己 `members/{uid}`；`req` 需成员且 `memberControl=true`；房主 10 分钟无心跳可接管 |
| 清理 | 玩家断线：删掉他开的房间、删掉他在别人房间里的成员记录，并推给监听者 |

因为是**服务端单方面**实现，所以：

- 客户端握手成功后就把这条服务器线路锁定为同步通道（`ListenParty` 在房间里不再换线路）；
- 不依赖 Firebase、不需要代理、不需要开任何额外端口；
- 通道是可选语义：没装本 mod 的服务器 / 原版客户端照常，玩家自动退回 Firebase；
- 每个玩家默认最多 32 条监听、整棵树最多 256 个房间（防御用上限）。

## 安装与使用

**服务端**

1. 把 `dango-party-server-1.1.0.jar` 放进服务器 `mods/`（和 `fabric-api-*.jar` 放一起）；
2. 重启服务器。日志里应当出现：

```
Loading 44 mods:            ← 比装之前多 1
- dango-party-server 1.1.0
[dango-party] Listen Together relay ready on channel dangomusic:party (protocol 1)
```

**客户端**：什么都不用加，用原来那份 DangoMusic 1.8.0 就行。

> 想让「一起听歌」直接列出服务器上开着的房间、点一下就加入（而不是输房间号），需要一个改过界面的客户端，
> 见下面「房间列表」一节。不改客户端也能用，只是仍然输房间码。

**玩家**（游戏内）

1. 进服后按 `M` 打开播放器 → 点「一起听歌」→ **创建房间**，拿到房间码（形如 `D-ABCDE`）；
2. 把房间码发给朋友，他在同一页输入房间码 **加入**；
3. 房主正常放歌，成员会自动跳到同一首、同一秒；暂停 / 拖进度也同步；
4. 房主开着「允许成员控制」时，成员切歌 / 下一首 / 暂停 / 拖进度会经服务器转给房主执行，再同步给所有人；
5. 房主退出房间或掉线，房间关闭；服务器重启后所有房间清空（房间数据只在内存里）。

**验证是否真的走了服务器**

玩家进服 3 秒后会出现：

```
[dango-party] <uuid> channel dangomusic:party: known by client
```

真正开始用（打开一起听歌并建房/加入）时出现：

```
[dango-party] handshake from <uuid> (protocol 1)
```

看到 `handshake from` 就说明不再经过 Firebase 了。

**卸载**：删掉 `mods/dango-party-server-1.1.0.jar` 并重启；玩家自动回退到 Firebase 行为。

## 排错

| 现象 | 原因 / 处理 |
|---|---|
| 日志有 `relay ready` 没有 `known by client` | 客户端没装 DangoMusic，或版本不是 1.8.0（协议 1） |
| 有 `known by client` 但一直没 `handshake from` | 玩家只是没点「一起听歌」；`hello` 只在建房/加入时发 |
| 建房提示失败 | 看窗口里的提示文字；`创建房间失败（-1）` 是客户端还在用 Firebase 路径（说明没握手成功） |
| 房主掉线房间消失 | 设计如此（内存房间，房主断线即解散）；重进后重新建房 |
| 重启服务器后房间码失效 | 设计如此 |
| 想同时保留 Firebase 跨服一起听 | 本 mod 不影响 Firebase 分支：不同服务器的玩家仍可用 Firebase 那套 |

## 房间列表（需要改过的客户端）

服务端从 **1.1.0** 起支持一个扩展 op `list`：把当前开着的房间列给客户端（房主名、人数、正在放的歌、
是否在播放），并隐藏房主 90 秒没心跳的房间，最多 24 条。

- 请求：`{"id":n,"op":"list","limit":12}`
- 应答：`{"re":n,"status":200,"rooms":[{"code":"D-ABCDE","hostName":"…","members":2,"memberControl":true,"track":"…","artists":"…","playing":true,"pos":12345}]}`

客户端侧改动（`RoomSummary` / `RoomBrowser` + `ListenParty` 页面）在 fork 的分支：
<https://github.com/AngelicaeTao/DangoMusic/tree/feat/room-list> 。
只有**经服务器同步**时才会显示列表——Firebase 的数据库规则不允许列房间，所以那种情况下仍然用房间码。

界面行为：`一起听歌` 页在当前服务器同步时，把「输入房间码」换成最多 4 行房间列表（后台每 3 秒刷新一次，
渲染线程不做网络请求），点行或点「加入」直接进房间；不在服务器同步状态时保持原来的房间码输入。

## 构建

MC 26.1 起 Mojang 不再混淆（26.3 的 jar 里没有 `class_*`，是真实类名），所以不需要
Loom / 映射表 / 重映射 —— 直接用 javac 对着服务器自己的 jar 编译即可。
（`fabric-loom 1.19.7` 在 26.3 上会报 `Failed to find official mojang mappings for 26.3`，
该版本没有发布映射表。）

```powershell
# 只构建 -> build/libs/dango-party-server-1.1.0.jar
powershell -File build.ps1

# 构建并装进服务器 mods/
powershell -File build.ps1 -Deploy
```

需要 Java 25（`-JavaHome` 可指定，默认用 Mojang 的 `java-runtime-epsilon`）。
`build.ps1` 会把 `mods/fabric-api-*.jar` 内嵌的模块 jar 解到 `libs/api/` 当编译 classpath。

## 自测（不需要 Minecraft、不需要开服）

`src/test/java/.../ProtocolSelfTest.java` 直接驱动 `PartyStore`，覆盖 **32 项**：
握手、开房、ETag 冲突 412、成员写自己 / 改 `state` 403、成员控制开关、监听推送与退订、
应答先于推送的顺序、监听与房间数量上限、房主与成员的离线清理、弃置房接管。

```powershell
# main + test 编译后运行（classpath 用 MC jar + libraries + fabric-api 模块）
java -cp "build/classes;build/test-classes;<classpath>" xyz.dango.partyserver.ProtocolSelfTest
```

## 协议说明的边界

- 只实现客户端 1.8.0 用到的 9 个 op 和白名单里的 4 个路径（`rooms/…/members/…`、`rooms/…/req`、`rooms/…/state`）；
- 房间数据只在内存，重启即清空（与 Firebase 临时房间语义一致）；
- 协议号固定 1；客户端如果升级并改协议，这里要同步改。
