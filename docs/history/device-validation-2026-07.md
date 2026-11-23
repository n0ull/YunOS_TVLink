# 2026年7月设备验证记录

历史观察，适用范围以表中的设备和场景为准。 [RE 索引](../re/README.md) · [连接与固件兼容性](../architecture/connection.md#当前连接切片与迁移范围)
旧记录使用TV-A/TV-B代号，没有完整型号/固件清单；M638_ALI是属性查询及RPM诊断中记录的型号。下表不把未注明的测试擅自归到某一代号。

| 日期/设备 | 实际观察 | 边界与后续纠正 |
|---|---|---|
| 07-15，YunOS TV `192.168.1.104`，型号未记 | IB握手、导航/鼠标/手柄成功；Cast查询、图片/视频及播放控制返回200；IDC登录取得connKey及投屏端口13521 | 原报告未充分区分200应答与所有播放效果；不证明其他模式/固件 |
| 07-15，同设备/Windows环境 | 未观察到mDNS应答；TCP3988网段探测能发现设备 | 当时怀疑防火墙或固件精简，未证实根因；不能断言设备永不发mDNS |
| 07-15，同设备 | 截图命令后电视断连 | 当时推测需加密；07-20正确明文帧成功，推翻“加密墙”解释 |
| 07-20，探针；07-21，Desktop复测 | 正确connKey与帧格式的明文截图成功，记录JPEG为229,090字节 | 不证明强制ver=1固件可用 |
| 07-20，TV-A | IDC OpCmd_Key回退VOL_UP出现音量OSD | 07-15未命中不再作为IDC按键不可用的结论 |
| 07-21，Desktop | 连接、按键、触控板、手柄、截图和视频投屏；playback-info轮询更新状态/总时长/进度 | 方向盘实际方向、音乐封面、rate仍待专门验证 |
| 07-21，Android | 各遥控模式进入与操作不闪退，后台发送修复完成当时运行验证 | 不等于体感姿态有效、方向盘方向正确或长时间稳定性已通过 |
| 07-22，M638_ALI / TV-A记录 | 登录广播仅ASR、RemoteControlServer与immersive模块；无appstore；5个候选appstore包均不存在；唤醒无模块广播 | RPM在此机缺少服务能力，不能用此机验证列表/安装/卸载；不宣称其他设备不可用 |
| 07-22，同机 | PackageInfo查询`com.youku.taitan.tv`存在，版本11.8.3.24；Cmd明文8/8应答；`app.tvlink`与`com.yunos.tvhelper`自报登录名得到相同广播 | 证伪该测试条件下login.name导致RPM缺失的假设，不证明所有固件鉴权一致 |
| 07-25，同TV的IME诊断 | 原App ver=1会话进入同搜索框也未弹输入；明文探针TextChange未上屏 | 指向该固件缺少IME能力；TVLink修正解码布局不等于设备功能已验证 |
| 07-25，TV-B | ASR完整record_start→asr_streaming(finish)→record_stop，间隔150ms；电视回显“打开优酷”且优酷进入前台 | 只发finish曾能执行却留下聆听卡片；导航类指令的NLU限制仍存在。原App sendText无UI调用点不妨碍此次探针实测 |
| 07-25，手机识别服务 | GoogleRecognitionService无网/语言包/AppOps问题，error9+12，语音详情查询为空 | 设备侧STT路线放弃；双端现用文字对话框转发，不表示电视ASR云链路可普遍离线 |
| 07-25，设备未另记 | image类型setmedia通过本地HTTP供片投图成功 | 不覆盖音频/专辑封面 |
| 07-25，M638_ALI | LaunchSth的extra_str触发intent data URI选择框；ACTION_DIAGNOSTIC无activity；service加非法action曾断连 | 无任意包名拉起语义；打开应用需RPM；详见05 Cmd记录 |
| 07-25，M638_ALI | SysProp读取ro.product.model返回M638_ALI，响应无dummy段 | UI仅暴露读取 |
| 07-25，Android | 播放/暂停/退出改后台I/O后完成当时运行验证；重复Cast连接问题已修复 | 代码修复过程由Git记录；此结果不代替其他固件/功能验证 |

## TV-A的环境线索

记录的开放端口为13510/13511/3988/13521，13520关闭；Cast端口从ddh取得。IB版本3.29、IDC版本2121108324，Cast server_vers为3.2.0。
该Cast固件不推POST /event，需轮询GET /playback-info；Windows另有mDNS创建失败WinError10065的记录，保留子网扫描路径有实际依据。
RPM广播的模块名原文为`com.yunos.tv.asr:etao`、`RemoteControlServer`和`{"category":"immersive","name":"com.yunos.tv.yingshi.boutique"}`；JSON形式m_name有实测来源。

## 不能作为真机通过的证据

07-15本地TCP stub验证了若干按键/鼠标/摇杆帧，只说明本地实现与该stub一致。2026-08-27代码复核确认方向盘、体感、音乐封面、rate路径存在并对照协议，未补做这些功能的真机验收。
旧报告中的IB魔数十六进制转写及部分键码后来已纠正；历史页不再复制过期协议表，也不将本地工具注释当作协议权威。
