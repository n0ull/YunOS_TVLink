# Provisioning 接口

> 状态：BLE 配网功能已随旧实现删除，现行产品不包含该功能；本文保留为历史契约记录，证据指针见[盘点](../redesign/inventory.md)。


Android 配网页使用 `DongleBlePairer` 管理扫描和选中的配件。`provisioning` JVM 模块拥有凭据分片、连接尝试、订阅、写入顺序与结果判定。`AndroidProvisioningLink` 把当前 GATT 的回调交到同一 Handler。Desktop 的配网入口保持平台不可用。 [BLE 协议](../re/03-dongle-ble-asr.md)

## 扫描与页面寿命

一次扫描持有一个原生扫描回调和截止，按设备地址保留最多 32 个符合协议的候选。40 秒截止、重新扫描及页面销毁都停止相应的扫描。停止后本轮候选仍可选择，重新扫描清空候选和选择。设备配对开始后停扫，权限重新检查后才打开 GATT。扫描、配网和各种结果的有效性随其拥有者判断。

配网页以 `AppView.dongleVisit` 标识一次访问。Android 宿主通过 `openProvisioningPage` 取得当前访问的拥有者句柄。AppStore 提交离页或请求关闭时撤销资格，宿主销毁时也可立即撤销。重建宿主即使沿用同一访问编号，也取得新句柄。GATT 每次向 Android 提交工作前核对当前句柄。页面随后关闭 `DongleBlePairer`，停止原生扫描和 GATT 并清理凭据片段。Activity 重建需要用户再次开始。电视的 IDC/IB 掉线与配网各自处理。

## 配对与写入

`Provisioning.pair` 只接纳一个在途操作。UTF-8 凭据与安全字段总计最多 4096 字节，接纳前检查 SSID 和安全参数。接纳后页面清空密码，引擎拥有尚未结算的片段，结果和诊断只含状态。

先成功完成服务发现和 CCC 通知订阅后才提交首个凭据片段。写入保持协议顺序与字节分片。匹配当前尝试及当前特征的写确认才推进队列。适配器在同一 Handler 上排队交付原生回调和计时，保障 Link 调用返回后才处理相应事件。Android 在 API 33 及以上向 GATT 提交显式字节数组。较早的 Android 版本通过相同的写确认推进。 [Android BluetoothGatt](https://developer.android.com/reference/android/bluetooth/BluetoothGatt)

首个凭据写提交前，连接断线或连接／发现超时可重连最多三次。GATT 的每次尝试有独立回调。首个凭据写已由 Android 接纳后，断线、写确认失败或超时结束本次操作并显示结果未确认。用户可以在旧操作结束后明确发起新配网。

连接和发现各 10 秒，订阅和每个写确认各 5 秒，最后写确认后等待通知最多 15 秒，总操作上限为 120 秒。这些是客户端预算。只有当前 GATT 的安全特征通知能给出配网结果。可暂存最终片段在途时先到的结果，最后写确认到达后才结算。正常结束、超时和页面关闭撤销旧回调，调用原生 close。close 抛错时，Android 适配器断开对页面的引用并保留原 GATT 槽。下一次连接须先结算这个槽。

## 成功后的应用交接

页面用捕获的拥有者句柄提交 `FindProvisionedDevice(page)`。AppStore 在导航回合核对该句柄，一次提交离开配网页和返回设备页，然后启动 Discovery。队列繁忙时页面保留已确认结果并提供“查找设备”。过期或重复成功只会被忽略。新出现的 LAN 候选仍由用户选择。

## 迁移和反馈

原 Android Pairer 的共享回调、前一分片丢失后从队列余项续写、以及页面分别启动扫描和导航的入口由上述接口替换。Android 配网页迁到按访问身份管理 Pairer。AppStore 装配者在 `start` 接线 `startDiscoveryAfterProvisioning`，仅需导航的消费者使用默认参数。迁移只涉及客户端源码和应用装配。

旧实现的 `:provisioning:test` 曾独立验证连接重试、订阅确认、写入顺序与预算、旧尝试晚回、关闭和未确认结果；现行产品无对应测试（功能已删除）。Android 适配器依赖每次接纳的原生写对应一个回调。相同特征的两个写入没有额外的线上标识。实际配件的广播、GATT 响应、通知和原生释放需使用真实 MagicCast 硬件按设备入口验证。
