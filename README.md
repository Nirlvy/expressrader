# 速递雷达 · pickup-only

`pickup-only` 是速递雷达的纯离线取件码分支。应用在本机提取、保存和管理取件码，APK 不申请 `android.permission.INTERNET`。完整原型归档在 `main` 分支。

- **取件**支持手动录码、粘贴和分享取件短信、多条勾选导入。首页默认显示全部取件记录，待取件置顶。详情可复制、标记已取、撤销和删除，也可通过系统地图搜索脱敏后的驿站。
- **采集**支持实时短信、近期短信扫描、通知栏、前台剪贴板，以及拼多多、抖音和淘宝可见取件页面的无障碍提取。可自定义短信识别规则。各采集入口可单独开启。
- **小组件和通知**提供三种桌面取件组件和锁屏脱敏的待取件通知。通知和小组件可打开取件详情，核销使用记录版本校验。小米焦点展示由系统准入决定。
- **覆盖升级**沿用 Room v3 数据库和原采集设置。已有取件码、已取状态和删除抑制信息可继续使用，旧纯运单号记录保留为内部关联证据。

### 本地构建

使用 JDK 17 或以上版本及 Android SDK 36。在 Windows 上运行以下命令。

~~~powershell
.\gradlew.bat testDebugUnitTest lintDebug assembleDebug assembleDebugAndroidTest
~~~

主 APK 位于 `app/build/outputs/apk/debug/app-debug.apk`。覆盖安装需使用与已安装版本相同的签名证书。
