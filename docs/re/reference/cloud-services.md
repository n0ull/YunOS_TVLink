# 原App云端服务参考

对象：`com.yunos.tvhelper` v5.2.2。本文保留反编译的云端API、签名与推送资料，不是TVLink功能计划；服务当前是否可用未经本次清理验证。TVLink仅实现局域网能力，不使用这些云端业务。
局域网RPM/Cmd/VConn及LAN鉴权已移至[IDC业务](../05-idc-modules.md)。

## 0. 总览：三条通道

| 通道 | 用途 | 传输 |
|---|---|---|
| **mtop 网关**（云端） | 几乎全部云端业务 API | mtopsdk（HTTP/HTTPS，网关域名见下） |
| **IDC 私有 TCP 协议**（局域网） | 手机↔电视互联：遥控、应用管理、投屏、账号同步 | TCP 13510/13511 + JSON 包 |
| **ACCS/Agoo 长连接**（云端推送） | 推送通道，消息体再用 mtop 拉取 | 淘宝 ACCS（SDK 内部） |

自有 OkHttp 封装（`utils/http/OkHttp.java`）全 App 只有一处实际调用：下载升级 APK 文件（`ui/trunk/update/ui/UpdateUiLogic.java:119`，URL 来自 mtop 升级接口响应）。

## 1. 环境 / 域名清单

证据：`support/api/MtopPublic.java:13-18`

| 网关 | 正式 | 预发 | 日常（测试） |
|---|---|---|---|
| 淘宝系（TAO） | `acs.m.taobao.com` | `acs.wapa.taobao.com` | `acs.waptest.taobao.com` |
| 优酷系（YOUKU） | `acs.youku.com` | `pre-acs.youku.com` | `daily-acs.youku.com` |

- 路由规则（`support/biz/mtop/Mtoper.java:50-57`）：API 名以 `mtop.youku.` / `mtop.vip.youku.` 开头 → 优酷域，且一律 **POST**；其余 → 淘宝域（GET 默认）。
- 环境切换由 `LegoApp.env()` 决定（DAILY/PREPARE/ONLINE）。
- H5/Weex 资源（`utils/cfg/ServerUrl.java:5-10`）：主页 bundle 正式 `https://g.alicdn.com/yuntv/tvhelper_weex/page/home-android-online.js`、beta `.../home-android-daily.js`；家庭监控 `https://g.alicdn.com/yuntv/tmall-tvhelper/page/family_monitor.js`；视频通话 `https://g.alicdn.com/yuntv/tmall-tvhelper/page/video_chat.js`；反馈 `http://h5.m.taobao.com/yuntv/feedback.html`。
- 其他常量：优酷扫码登录跳转 `http://qr.youku.com/pr`；会员购买页 `https://h5.vip.youku.com/buy`；优酷客户端下载 `https://down2.youku.com/youku/down.php`。

## 2. mtop 接口清单（自有业务）

所有请求对象继承 `MtopPublic.MtopBaseReq`。`NEED_SESSION` 均为 false；`NEED_ECODE` 多数 false，但 `favorite.*` 系列与 `playlog.*` 系列（`TvPublicShowUserPlayLogReq` / `TvPublicPushUserFavoriteReq` / `TvPublicListUserPlaylogReq` / `TvPublicListUserFavoriteReq` / `TvPublicIsFavoriteReq` / `TvPublicCleanPlayLogReq` / `TvPublicCancelUserFavoriteReq`）为 **true**（其中 `TvPublicPushPlaylogReq` 为 **false**，其余 playlog 系列为 true）；H5/Weex 透传代理（`H5MtopUtil.sendMtopRequest` 恒 `setNeedEcode(true)`、`TvhMtopProxy` 取请求自带 `needEcode`）亦强制 ecode。

### push（消息中心，配合 ACCS 推送）
| API | 版本 | 关键参数 | 用途 |
|---|---|---|---|
| `mtop.wmc.use.queryMessageService.queryMessageListByMessageTypeId` | 1.1 | `userNick`(=taid), `messageTypeId`, `pageSize`, `unReadMessageCount` | 拉取推送消息列表 |
| `mtop.wmc.messageservice.readmessagebyid` | 1.1 | `messageIds`, `messageTypeId`, `target` | 标记已读 |
| `mtop.wmc.messageservice.deleteMessage` | 1.1 | `ids`, `messageTypeId`, `target` | 删除消息 |

### acctyk（优酷账号）
| API | 参数 | 用途 |
|---|---|---|
| `mtop.alitv.account.youku.psp.token.login` v1.0 | `stoken` | 换 `accessToken/refreshToken/ytid/ytname/ytpic` |
| `mtop.youku.vip.xtop.member.profile.get` v1.0 | — | 优酷会员资料 |

### immersive（"伴看"/沉浸式观影）
| API | 参数 | 用途 |
|---|---|---|
| `mtop.yunos.tvpublic.danmu.profile` v1.0 | `iid` | 弹幕配置 |
| `mtop.yunos.alitvvideo.ta.video.getProgramAdvert` v1.0 | `id` | 节目广告 |

### ui/trunk、ui/hotmovie、ui/app（升级/搜索/影视/设备/TTS）
| API | 版本 | 关键参数 | 用途 |
|---|---|---|---|
| `mtop.alitv.appupgrade.resource.update` | 1.0 | `uuid`(=taid), `appVersion`, `channelId`, `modelName`, `os` 等 | App 自升级检查；响应含 apk `url` |
| `mtop.yunos.alitvvideo.ta.taiduuid.record` | 1.0 | — | 上报手机 taid 与电视 uuid 绑定 |
| `mtop.yunos.alitvvideo.ta.ability.search` | 1.0 | — | 设备能力/在线功能配置 |
| `mtop.yunos.alitvvideo.ta.app.getAppRecommend` | 2.0 | — | 本地应用推荐 |
| `mtop.yunos.alitvvideo.ta.video.getHotWord` | 1.0 | — | 搜索热词 |
| `mtop.youku.tvpioneer.tvassist.show.search` | 1.0 | `keyword` | 影片搜索 |
| `mtop.youku.tvpioneer.tvassist.show.detail.get` | 1.0 | `id` | 视频详情 |
| `mtop.youku.tvpioneer.tvassist.show.recommendBycategory.list` | 1.0 | `programParas` | 分类推荐 |
| `mtop.yunos.alitvvideo.ta.categorylist` | 1.1 | `channelType`, `page`, `pageSize` | 频道/分类列表 |
| `mtop.yunos.alitvvideo.ta.video.getArtistPersonInfo` | 1.0 | `person_id` | 影人信息 |
| `mtop.yunos.tvassist.newmedia.video.getpersoninfo` | 1.0 | `person_id` | 影人信息（新媒体） |
| `mtop.yunos.alitvvideo.ta.getDeviceInfo` | 1.0 | `device` | 电视设备信息 |
| `mtop.yunos.alitvvideo.ta.video.getPlayConfig` | 1.0 | — | 播放配置 |
| `com.taobao.taotv.alitv.service.AlitvService.getAlitvPlayUrlV2` | 1.0 | `videoId`, `token` | 获取播放地址（http-api 风格） |
| `mtop.yunos.tvpublic.danmu.send` | 1.0 | `iid`, `uid`, `content`, `playat`, `propertis` | 发弹幕 |
| `mtop.yunos.tvpublic.douban.comments` | 1.0 | — | 豆瓣评论 |
| `mtop.yunos.tvpublic.user.youku.playlog.*` (pushuserplaylog/listuserplaylog/clearUserPlaylog/showuserplaylog) | 1.0 | 继承 `TvhUserMtopReq` | 播放记录 上报/列表/清空/查询 |
| `mtop.yunos.tvpublic.user.youku.favorite.*` (pushuserfavorite/listuserfavorite/cancelUserFavorite/isFavorite) | 1.0 | 同上 | 收藏 增/查/删/判断 |
| `mtop.vip.youku.xbproxy.benefit.recommend` | 1.0 | `bizCode`, `channel`, 设备信息 | 会员权益推荐 |
| `mtop.youku.tvspeech.tts.train` | 1.0 | `audioInfos`, `caseId`, `voiceName`, `vendorId="haier"` 等 | TTS 语音包训练提交 |
| `mtop.youku.tvspeech.tts.audioCheck` | 1.0 | `url`, `text`, `localeInfo` | 录音质检 |
| `mtop.youku.tvspeech.tts.query` / `.delete` / `.getTrainProcess` / `.getrecordingstatements` | 1.0 | `id`, `phone`, `uuid`, `utdid` | 语音任务查询/删除/进度/语句列表 |

> TTS 录音文件走 AUS 上传（OSS），上传后把 URL 传给 mtop 接口。
> Weex/H5 页内 API 透传：`ui/weex/module/TvhMtopProxy.java:79-82`、`ui/h5/util/H5MtopUtil.java:92`（`setNeedEcode(true)` 调用点）。

## 4. 鉴权与签名机制

- **mtop 签名**：mtopsdk + SecurityGuard（x-sign/wua）。appKey 取自安全组件；`appId = appKey + "@android"`。设备 ID 注册为 taid。
- **设备身份（taid）**：`taid = UPPER_MD5(utdid)`，utdid 来自阿里 UTDevice（`support/biz/taid/TaidMgr.java:52-60`）。
- **会话**：淘宝登录后 mtop 自动携带 session/cookie；优酷登录为扫码 → SToken → `psp.token.login` 换 accessToken。
- **优酷用户态鉴权字段**（`TvhUserMtopReq`，直接继承 `MtopBaseReq`、**不**继承 `TvhMtopReq`；`ui/hotmovie/mtop/TvhUserMtopReq.java:6-8`）：playlog/favorite 系列固定携带 `system_info="TVASSIST"`、`access_token`（=优酷 accessToken）；**不含** `TvhMtopReq.systemInfo` 设备对象。
- **公共 systemInfo**（`TvhMtopReq` 子类，多数 ui/* 接口；`support/api/MtopPublic.java:68-70`）：附带 `systemInfo` 对象：client 信息、taid、utdid、连接电视后的 uuid/device_model/rcs_version。

## 5. 推送链路

ACCSClient 注册服务：`accs`、`accs-console`、`tvassist` → `CallbackService`；`bindApp(ttid)` + `bindUser(taid)`。收到推送通知后，消息正文经 `mtop.wmc.*` 拉取，本地 Notification 展示。

## 6. 关键证据文件

- mtop 路由/域名：`support/biz/mtop/Mtoper.java:50-57,296-307`、`support/api/MtopPublic.java:13-18`
- 设备身份：`support/biz/taid/TaidMgr.java:52-60`
- 优酷 token：`acctyk/biz/yktoken/YkToken.java:82-115`
- 推送：`push/biz/main/AccsBiz.java:105-128`、`push/biz/main/PushMgr.java:252,265,318`

## 7. 源码复核与未知

1. mtop 响应 JSON 以 fastjson 映射到 `*Resp` 类，未逐一展开——属文档详略范围，**非事实不确定**。

2. ACCS 推送"通知→mtop 拉详情"两段式**已确认**（`push/biz/main/PushMgr.java` `onMsgArrival` → `queryAllMsg`）；ACCS 原始 payload 线格式由 SDK 内部处理，App 仅收到达广播后走 mtop，非 App 层可解析，故未细读——**非事实不确定**。

4. `preid` ——**值已确为硬编码常量** `ca241df55b597c56853b2c7564ca251f`，且 `support/biz/mtop/TvhSysinfoUtil.java:72-77` 登录 / 未登录两分支赋**同值**（原文"分支同值"成立）；其语义用途（pre-id 指向何种预设 / 合作方标识）仍不明——**此项为真正不确定**。
