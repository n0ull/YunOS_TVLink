# 04 本地投屏与截屏

来源：`com.yunos.tvhelper` v5.2.2 反编译（`jadx_out/sources/`）。本页维护 YunOS 私有投屏控制协议、本地 HTTP 供片规则与 IDC 截屏报文事实；真机端口校准与实测记录见[设备验证记录](../history/device-validation-2026-07.md)。

## 1. 投屏协议判定：YunOS 私有协议（非 DLNA/UPnP）

全库无 `AVTransport`/`SetAVTransportURI`/SOAP/cling/CyberLink 投屏调用。协议由两部分组成：

1. **控制通道**：手机作 TCP 客户端直连电视媒体控制端口，运行 HTTP/1.1 风格私有文本协议（含自定义头 `yunos-session-id` 等）。
2. **媒体通道**：手机内嵌 HTTP 文件服务器（原 App 基于 NanoHTTPD 改造），电视凭 URL 回拉手机媒体流。

## 2. 连接建立与媒体推送流程

- **控制端口**：IDC 登录成功后从 `ddhParams["mediaprojection"]` JSON 的 `projectionport` 字段取值，原 App 缺省 **13520**（`LprojBizBu`）；实测部分固件关闭 13520 而监听 **13521**（见[设备验证记录](../history/device-validation-2026-07.md)），TVLink 未获 ddh 端口时依次尝试 `13520 → 13521`。
- **本地 HTTP 服务**：从端口 `8192` 起递增尝试绑定（`MediaServer`），原 App 取 `wlan0` IPv4。
- **推送流程**：
  1. 选媒后注册路径节点（`video-item-<id>`、`audio-item-<id>`、`image-item-<id>`），拼出 `http://<手机IP:port>/<path>`；音乐另附封面 `thumbnail_url`。
  2. `MediaProjectionClientImpl.setMedia()` 复用或新建到电视控制端口的 TCP 长连接（超时 10s），发 `POST /setmedia`；电视随后回拉 `content_url`。
  3. 电视可在同一控制连接上反向发送 `POST /event?state=...`，手机回 `200 OK`；部分固件不推送 `/event`，需客户端轮询 `GET /playback-info`（见[设备验证记录](../history/device-validation-2026-07.md)）。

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
| 跳转进度 | `POST /seek?value=<ms>` | 反编译确认发送侧（`TVMusicPlayer`/`VideoTVProjectionPlayer`）与回传侧（`MediaClientMessageProcessor` → `TVProjectionPlayer.onPlaybackInfo` 除以 1000）均为**毫秒**，见[产品规格](../spec.md#7-未决问题) |
| 音量 | `POST /volume?value=<N>` | |
| 倍速 | `POST /rate?value=<N>` | **N 必须为整数**；传小数（如 `1.0`）会致实测 TV 固件挂死连接，见[设备验证记录](../history/device-validation-2026-07.md) |
| 查询进度 | `GET /playback-info` | 返回 JSON `{"name","duration","position","volume","rate"}`（字符串值，时长与进度为毫秒） |
| 服务信息 | `GET /server-info` | 返回 JSON `{features,protocol_vers,server_vers,server_code,display_name}` |
| 预载 / 图片缩放 | `POST /preload`、`POST /zoom?scale=<f>&cx=<f>&cy=<f>` | 原 App 能力，TVLink 未实现 |
| 电视状态推送 | `POST /event?state=<prepared|playing|paused|loading|stopped|completed|error|occupied>[&duration=<N>&position=<N>]` | 大小写不敏感匹配，手机须回 `HTTP/1.1 200 OK` |

`MediaMessageFactory` 另定义有 `PUT /image` 与 `POST /reverse`，在原 App 内零调用点。

## 4. 手机本地 HTTP 供片细节

- 端口从 `8192` 起探测绑定，支持 `Range` / `206 Partial Content` + `Accept-Ranges: bytes` 供电视拖动进度。
- 拒绝 `..` 路径穿越；未注册路径返回 `404`。
- 原 App 音乐封面未走 `ContentTree` 注册而直接回退 `/` 文件路径（存在任意文件读取风险）；TVLink 严格仅服务已注册的不可猜 UUID 路径且校验电视源 IP（见[产品规格](../spec.md#s10p1投屏)）。

## 5. 电视截屏（走 IDC 命令通道）

截屏不走投屏 HTTP 通道，而走 IDC 直发 Cmd（基础帧头见[01 报告](01-device-discovery.md#2-idc-协议基础与握手)）：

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
