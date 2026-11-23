# 04 本地投屏 / 截图（cast-agent）

## 1. 投屏协议判定：阿里 YunOS 私有协议，非 DLNA/UPnP

依据：
- 投屏代码路径中没有任何 `AVTransport`/`SetAVTransportURI`/SOAP/cling/CyberLink 引用（全库 grep 命中均与投屏无关）。
- 协议由两个自建部分组成：
  1. **控制通道**：手机作 TCP 客户端，直连电视媒体控制端口，跑 HTTP/1.1 风格私有文本协议（YunOS 自定义 header，如 `yunos-session-id`）。
  2. **媒体通道**：手机内嵌 NanoHTTPD 改造的 HTTP 文件服务器，电视凭 URL 回拉手机上的媒体文件。

## 2. 整体架构与连接建立

- 设备发现/连接走 IDC 通道（`com.tmalltv.tv.lib.ali_tvidclib`，与遥控器同链路）。IDC 建立后触发投屏初始化：
  - `localprojection/biz/LprojBizBu.java:17-33` `onEstablished()` → `ProjectionMgr.createInst()` + `initMediaProjection()`
  - `LprojBizBu.java:73-87`：控制端口默认 **13520**；若 ddh 参数含 key `mediaprojection` 的 JSON，取 `projectionport` 覆盖；目标地址 `idcDevInfo.mDevAddr`（电视 IP）。
- 手机 HTTP 媒体服务器：
  - `ui/localprojection/UiLocalProjectionBu.java:60-69` 进入本地媒体功能时 `initMediaServer()`，把 `手机IP:端口` 注入 PhotoHelper/MusicDataMgr/VideoDataMgr；WiFi 变化时重启（`:19-27`）。
  - `mediaserver/MediaServer.java:20-34`：**从 8192 起逐端口尝试绑定直到成功**；`:46-66` IP 取 `wlan0` 的 IPv4。

## 3. 媒体推送流程（选片 → 播放）

1. 选媒体 → 注册内容节点并拼 URL：
   - 视频 `video/VideoDataMgr.java:99-111`：`video-item-<id>` → `http://<手机IP:port>/video-item-<id>`，`ContentTree.addNode(id, ContentNode(id, item, 本地路径))`
   - 音乐 `music/MusicDataMgr.java:165-185`：`addMediaNode` 注册音频 `ContentTree` 节点（key=`audio-item-<id>`，fullPath=本地路径）；缩略图 URL 设在同一 `MediaItem` 上（`:183`），`musicAlbumPic` 来自 `mAlbumPicMap`（`MediaStore.Audio.Albums.album_art` 列的本地绝对路径）。该封面**不经 `ContentTree` 节点注册**，电视回拉 `thumbnail_url` 时 `HttpServer.serve()` 查不到对应节点，回退为以 URL 路径作文件路径（`myRootDir=new File("/")`，绝对路径直接 serve），故封面可正常回拉
   - 图片 `activity/ImagePreviewFragment.java:383-417`（`image-item-<id>`）
   - 前缀常量 `mediaserver/ContentTree.java:7-13`（video=1/audio=2/image=3）
2. 播放：`mediacontrol/TVProjectionPlayer.java:395-433`（`setMultimediaURI`）→ `projection().setMedia(type,url,title,thumbnail)`（`:415`）；类型映射 "1"→video、"2"→audio、"3"→image（`:403-411`）。
3. `MediaProjectionClientImpl.setMedia()`（`:243-252`）：首次新起线程 TCP 连电视（`:402`），10 秒超时（`:591-601`）；已连接则复用长连接。
4. 发 **POST /setmedia**，电视凭 `content_url` 回拉手机 HTTP 服务播放。
5. 电视经同一连接回发 `POST /event?state=...` 上报状态，手机回 200 OK（`MediaClientMessageProcessor.java:138-145,174-176`）。
6. 图片预览会 `POST /preload` 预载下一张（`ImagePreviewFragment.java:408-417`）。

## 4. 私有控制协议：消息字段级格式

裸 TCP 长连接，HTTP/1.1 风格文本。手机=客户端，电视=服务端。

请求（`core/RequestMessage.java:25-29`、`core/MediaMessage.java:13-38`）：
```
<METHOD> <URI> HTTP/1.1\r\n
<Header>: <value>\r\n ...
Content-Length: N\r\n\r\n
<body>
```
响应（`core/ResponseMessage.java:47-50`）：`HTTP/1.1 200 OK \r\n...`

**投屏指令**（`core/MediaMessageFactory.java:117-136`）：
```
POST /setmedia HTTP/1.1
yunos-mediatype: video|audio|image
yunos-session-id: <UUID，进程启动生成，MediaProjectionClientImpl.java:37>
Content-Length: N

{"content_url":"http://<手机IP:port>/video-item-12",
 "content_name":"标题",
 "thumbnail_url":"http://.../封面",   // 仅音乐传非空值（工厂对所有 setmedia 均发该头，仅音乐调用方传入）
 "exclusive":true,
 "start_position":0}
```

**播放控制**（均带 `yunos-session-id`）：

| 指令 | 报文 |
|---|---|
| 播放 | `POST /play` |
| 暂停 | `POST /pause` |
| 停止/退出 | `POST /stop` |
| 跳转 | `POST /seek?value=<N>`（N 高置信为毫秒） |
| 音量 | `POST /volume?value=<N>` |
| 倍速 | `POST /rate?value=<N>`（**N 必须为整数**；传小数如 `1.0`/`1.5` TV 固件挂死连接；实证 2026-07-28） |
| 查询进度 | `GET /playback-info` → JSON `{"name","duration","position","volume","rate"}`（字符串值） |
| 服务信息 | `GET /server-info` → JSON `{features,protocol_vers,server_vers,server_code,display_name}` |
| 预载 | `POST /preload`，body `{"content_url":...}` |
| 图片缩放 | `POST /zoom?scale=<f>&cx=<f>&cy=<f>` |

**电视→手机状态事件**：
```
POST /event?state=<null|prepared|playing|paused|loading|stopped|completed|error|occupied>[&duration=<N>&position=<N>]
```
状态字符串取自 `MediaConstants.MediaReverseEventState` 枚举（`:56-85`），`MediaClientMessageProcessor` 经 `lookup()` 大小写不敏感映射；`null` 为枚举初始/未知态，线协议一般不出现。手机回 `HTTP/1.1 200 OK`，映射到 `IStateListener` 回调；`occupied`=电视被其他投屏占用。

工厂另有 `PUT /image`（直推 JPEG：`yunos-assetaction: cacheOnly|displayCached`、`yunos-assetkey`、body 为文件流）和 `POST /reverse`（101 Switching Protocols 反向通道）。**这两方法本 APP 内无调用方**，应是共享库供电视端用；本 APP 图片走 URL 拉流。**（不确定项）**

## 5. 手机本地 HTTP 服务细节

- `mediaserver/HttpServer.java`：NanoHTTPD 单文件改造，ServerSocket 每连接一线程（`:56-67`）。
- 端口 8192 起扫描绑定；URL 规则：`serve()`（`:73-99`）去前导 `/` → 查 `ContentTree` HashMap → 命中则换本地真实路径 → 调用真正的 `serveFile()`（约 `:565`）按文件返回；未命中节点时以 URL 路径作为文件路径回退（音乐缩略图即走此分支，`HttpServer` 以 `myRootDir=new File("/")` 为根，绝对路径直接 serve）。
- 支持 **Range / 206 Partial Content**（`:650-696`）+ `Accept-Ranges: bytes`，电视可拖进度；MIME 按扩展名（`:707-710`）。
- 拒绝 `..` 穿越（`:580-582`）；未注册路径 404。
- 退出功能/WiFi 断开时 `stopHttpServer()`。

## 6. 截图功能（电视画面回传）

走 **IDC 命令通道**（二进制私有 packet，与遥控器同链路），非投屏 HTTP-like 通道：

1. `ui/screenshot/fragment/ScreenShotFragment.java:332-341`：发 `IdcPacket_Cmd_ScreenShot_Req`（packet id **20900**）。Cmd 类包 body 为**两段 LPString**：`LPString({"cmdReqID":N})`（`IdcPacket_CmdReqBase.param_encode`）+ `LPString({"resize_ratio":0,"resize_w":1280,"resize_h":720,"compress_quality":90})`（`resize_h` 实际取自 `LoginConstant.RESULT_WINDWANE_CLOSEW`，值为 720）。
2. 电视截屏→缩放 1280x720→JPEG q90，回 `IdcPacket_Cmd_ScreenShot_Resp`（id **21000**），body = `LPString({"cmdReqID":N})` + `LPString({"dummy":0})` + `LPBytes(jpeg)`，字节在 `mImgData`。
3. 保存 `DCIM/电视截屏/<时间戳>.jpg`（`ui/screenshot/util/PhotoSaveUtil.java:14,17,35`，`TV_SCREEN = "/电视截屏/"` 为确定中文目录名，无通配符），触发媒体扫描。
4. 单击 1 张；长按连拍 300ms/帧，原版 `ScreenShotCfg.SCREENSHOT_MAX_NUM = 18`。原版页面只在本次已连接设备的 `mVer >= ScreenShotCfg.SCREENSHOT_RCS_VER = 2100200800` 时开放截图；该值来自IDC LoginResp的首个int，经`IdcDevInfoInner.setLoginResp`保存，不能用IB版本字符串或Android OS版本代替。

2026-11-16重新核对用户提供的原APK：包名`com.yunos.tvhelper`、versionName `5.2.2`、versionCode `2100500202`（aapt badging）；SHA-256为`0f511b9ee0b2725185a4887c8bb9e4048791019ce6bd6640ef09ba61ab29708f`。jadx核对入口为`ScreenShotCfg`常量初始化、`ScreenShotFragment.initView / mIdcListener.onEstablished`比较，以及`IdcComm.notifyEstablished → IdcDevInfoInner.setLoginResp → IdcPacket_LoginResp.param_decode`。这里只记录协议事实，不收录反编译实现。原App的接纳门限不等于新固件实测支持证据；TVLink的5帧上限是自身资源政策。

## 7. 录屏：不存在

- 无 MediaProjectionManager/VirtualDisplay 业务调用；`record_*` 资源全属 TTS 语音录制；VideoPlayActivity 是本地播放页。

## 8. 关键文件索引

| 功能 | 文件：行 |
|---|---|
| 协议常量 | `localprojection/biz/core/MediaConstants.java:9-30` |
| 全部指令构造 | `localprojection/biz/core/MediaMessageFactory.java:36-211` |
| TCP 客户端 | `localprojection/biz/client/MediaProjectionClientImpl.java:402,243-341` |
| 事件/响应解析 | `localprojection/biz/client/MediaClientMessageProcessor.java:101-182` |
| 端口 13520+ddh | `localprojection/biz/LprojBizBu.java:16,73-87` |
| 手机 HTTP 服务 | `ui/localprojection/mediaserver/HttpServer.java`、`MediaServer.java:20-34` |
| URL→文件映射 | `ui/localprojection/mediaserver/ContentTree.java:7-13` |
| 视频 URL | `ui/localprojection/video/VideoDataMgr.java:99-111` |
| 音乐 URL+封面 | `ui/localprojection/music/MusicDataMgr.java:165-185`、`mediacontrol/MusicPlayerCenter.java:107` |
| 图片投屏+预载 | `ui/localprojection/activity/ImagePreviewFragment.java:383-417` |
| 播控封装 | `ui/localprojection/mediacontrol/TVProjectionPlayer.java:282-433` |
| 截图请求 | `ui/screenshot/fragment/ScreenShotFragment.java:332-341` |
| 截图 packet | `ali_tvidclib/packet/IdcPacket_Cmd_ScreenShot_Req/Resp.java`（id 20900/21000） |
| 截图保存 | `ui/screenshot/util/PhotoSaveUtil.java:17,35` |

## 不确定项（手机端事实均已确认，仅对端行为属推测）

> 经源码核对：以下三项中**手机端的发送侧/连接侧事实均已从反编译源码确认**，本 APK 内不再是"不可确定"；仅"对端（电视/共享库）如何解释或用途"因 TV 端不在本 APK 内而仍属推测，保留如下。

1. seek/duration/position 单位：**发送侧已确认为毫秒**。`TVMusicPlayer.java:409,420-434` 与 `VideoTVProjectionPlayer.java:179,186-199` 在 TV 模式下将毫秒值存入 `mMsce`（`SeekToRunnable.setMsce(i)`）后 `tvplayer_.seek(mMsce)` 发往电视；非 TV 模式直接 `MediaPlayer.seekTo(i)`（毫秒体系）。该值即 `POST /seek?value=<mMsce>` 的 value。→ 手机端发送单位确定；100% 确认电视端按毫秒解释需 TV 端源码。
2. `PUT /image`、`POST /reverse` 调用方：**已确认本 APK 无调用点**（`MediaMessageFactory.java:93`、`:71` 仅定义，全库 grep 无调用）。用途（共享库死代码或电视端配套）属推测，无法从手机端源码证伪。
3. 控制连接独立性：**已确认手机端为两条独立 TCP**——IDC 信令通道（`LprojBizBu.java:19-25` 的 `onEstablished` 来自 `IdcApiBu.idcComm()`）与 `setServerInfo(mDevAddr, 13520|projectionport)` 另建的控制 TCP（`LprojBizBu.java:73-87`）。"电视端投屏服务独立监听"为对端行为，手机端仅见 ddh `projectionport` 配置，可推理但需电视端确认。

## 端口校准（TVLink 真机实证）

> 2026-07-28 实测（TV 192.168.1.105，IB ver=3.29，重启后）：
> - **13520：关闭**（`Connection refused`）
> - **13521：开放**，`GET /server-info` 返回 `{"features":"127","display_name":"TV","server_code":"2100302020","protocol_vers":"1.0","server_vers":"3.2.0"}`
>
> 原 App 源码注释的"默认 13520"与本 TV 实际不符。推测：13520 是旧固件/其他厂商端口，本 TV 固件将 cast 控制服务监听在 **13521**（与 IDC 探测端口同号，但独立 TCP）。TVLink 兜底策略：ddh/mDNS 未提供端口时依次尝试 13520 → 13521，不写死单一端口，兼容不同固件。
