# 04 本地投屏与截屏

投屏时，电视通过网址向手机取文件。截屏时，电视通过 IDC 把图片发回手机。两者使用不同的连接和版本号。下文按[原版应用](README.md#反编译来源)的行为说明，另列 TVLink 的选择和[真机实测结果](../history/device-validation-2026-07.md)。

## 1. 投屏协议判定：YunOS 私有协议（非 DLNA/UPnP）

全库无 `AVTransport`/`SetAVTransportURI`/SOAP/cling/CyberLink 投屏调用。协议由两部分组成：

1. **投屏控制连接**由手机发起。手机通过 TCP 直连电视媒体控制端口，使用 HTTP/1.1 风格的私有文本协议（含自定义头 `yunos-session-id` 等）。
2. **媒体文件传输连接**由电视发起。电视凭 URL 向手机内嵌的 HTTP 文件服务器请求媒体（原 App 基于 NanoHTTPD 改造）。

## 2. 连接建立与媒体推送流程

- **控制端口**取自 IDC 登录响应 `ddhParams["mediaprojection"]` JSON 的 `projectionport` 字段。原 App 缺省为 **13520**（`LprojBizBu`）。[部分实测固件](../history/device-validation-2026-07.md)仅监听 **13521**。TVLink 在登录响应未提供端口时沿用所选设备的端口线索，仍无有效端口时才依次尝试 `13520 → 13521`。
- **推送流程**：
  1. 选媒后注册路径节点（`video-item-<id>`、`audio-item-<id>`、`image-item-<id>`），拼出 `http://<手机IP:port>/<path>`；音乐另附封面 `thumbnail_url`。
  2. `MediaProjectionClientImpl.setMedia()` 复用或新建到电视控制端口的 TCP 长连接（超时 10s），发 `POST /setmedia`；电视随后回拉 `content_url`。
  3. 电视可在同一投屏控制连接上反向发送 `POST /event?state=...`，手机回 `200 OK`；部分固件不推送 `/event`，需客户端轮询 `GET /playback-info`（见[设备验证记录](../history/device-validation-2026-07.md)）。

## 3. 私有控制协议格式

裸 TCP 长连接，HTTP/1.1 文本帧（`RequestMessage` / `ResponseMessage` / `MediaMessageFactory`）。请求均带 `yunos-session-id`（进程级 UUID）：

```http
POST /setmedia HTTP/1.1
yunos-mediatype: video|audio|image
yunos-session-id: <UUID>
Content-Length: N

{"content_url":"http://<手机IP:port>/video-item-12","content_name":"标题","thumbnail_url":"http://.../封面","exclusive":true,"start_position":0}
```

| 指令 | 报文 | 说明 |
|---|---|---|
| 播放 / 暂停 / 退出 | `POST /play`、`POST /pause`、`POST /stop` | |
| 跳转进度 | `POST /seek?value=<ms>` | 发送毫秒值，见[进度单位](#进度单位) |
| 音量 | `POST /volume?value=<N>` | |
| 倍速 | `POST /rate?value=<N>` | **N 必须为整数**；传小数（如 `1.0`）会致实测 TV 固件挂死连接，见[设备验证记录](../history/device-validation-2026-07.md) |
| 查询进度 | `GET /playback-info` | 返回 JSON `{"name","duration","position","volume","rate"}`（字符串值，时长与进度为毫秒） |
| 服务信息 | `GET /server-info` | 返回 JSON `{features,protocol_vers,server_vers,server_code,display_name}` |
| 预载 / 图片缩放 | `POST /preload`、`POST /zoom?scale=<f>&cx=<f>&cy=<f>` | 原 App 能力，TVLink 未实现 |
| 电视状态推送 | `POST /event?state=<state>[&duration=<N>&position=<N>]` | 状态值为 `prepared`、`playing`、`paused`、`loading`、`stopped`、`completed`、`error` 或 `occupied`。匹配时忽略大小写，手机须回 `HTTP/1.1 200 OK` |

`MediaMessageFactory` 另定义有 `PUT /image` 与 `POST /reverse`，在原 App 内零调用点。

### 进度单位

原 APK 的 `TVMusicPlayer` 和 `VideoTVProjectionPlayer` 将毫秒值传给 `MediaMessageFactory.createMediaSeekActionMessage(int)`。回传时，`MediaClientMessageProcessor` 原样读取 `duration`、`position`，`TVProjectionPlayer.onPlaybackInfo` 除以 1000 后格式化为秒文本，上层播放器再乘以 1000 还原为毫秒。

因此 TVLink 按毫秒发送和解释进度，确认窗口见 [S10](../spec.md#s10-投屏)。[7 月 21 日的设备记录](../history/device-validation-2026-07.md)证实轮询能更新进度。不同机型对跳转值的实际响应仍需分别实测。

## 4. 手机本地 HTTP 供片细节

- 原版应用的 `MediaServer` 取 `wlan0` 的 IPv4 地址，从端口 `8192` 起递增尝试绑定。支持 `Range` / `206 Partial Content` + `Accept-Ranges: bytes` 供电视拖动进度。
- 拒绝 `..` 路径穿越；未注册路径返回 `404`。
- 原版应用的音乐封面跳过 `ContentTree` 注册，直接使用文件路径。TVLink 为封面和主媒体分别注册带随机 UUID 的路径，两者遵守相同的[文件访问限制](../spec.md#31-电视如何读取投屏文件)。

## 5. 电视截屏（走 IDC 命令通道）

截屏使用[电视控制通道（IDC）](01-device-discovery.md#2-idc-协议基础与握手)直发 Cmd，无需先建立投屏控制连接。

- **请求**：`IdcPacket_Cmd_ScreenShot_Req`（packetId **20900**），body 为两段 `LPString`：
  1. `LPString({"cmdReqID":N})`（`IdcPacket_CmdReqBase`）
  2. `LPString({"resize_ratio":0,"resize_w":1280,"resize_h":720,"compress_quality":90})`
- **应答**：`IdcPacket_Cmd_ScreenShot_Resp`（packetId **21000**），body 为三段：`LPString({"cmdReqID":N})` + `LPString({"dummy":0})` + `LPBytes(jpeg)`。
- **版本门**：原 App 仅在本次 IDC `LoginResp` 首个 int `mVer >= 2100200800`（`ScreenShotCfg.SCREENSHOT_RCS_VER`）时开放截屏；该值与 IB 版本、Cast `server_vers`/`server_code` 属不同版本域，不可混比。
- **连拍参数**：原 App 连拍间隔 `300ms`、上限 `18` 帧（TVLink 策略为 5 帧）；原 App 无录屏功能（无 `MediaProjectionManager`/`VirtualDisplay` 调用）。

## 6. 关键反编译出处与未确认项

- 投屏协议：`localprojection/biz/core/{MediaConstants,MediaMessageFactory}.java`、`localprojection/biz/client/{MediaProjectionClientImpl,MediaClientMessageProcessor}.java`、`localprojection/biz/LprojBizBu.java`
- 媒体与播控：`ui/localprojection/mediaserver/{HttpServer,MediaServer,ContentTree}.java`、`ui/localprojection/mediacontrol/TVProjectionPlayer.java`、`ui/localprojection/{video/VideoDataMgr,music/MusicDataMgr,activity/ImagePreviewFragment}.java`
- 截屏：`ui/screenshot/{fragment/ScreenShotFragment,util/PhotoSaveUtil}.java`、`ScreenShotCfg`、`ali_tvidclib/packet/IdcPacket_Cmd_ScreenShot_{Req,Resp}.java`
- **未确认项**：`PUT /image` 与 `POST /reverse` 的电视端语义（原 App 无调用）；不同电视机型对 `/seek` 与 `/playback-info` 单位及 `SCREENSHOT_RCS_VER` 门限的行为仍需随真机实测复核。
