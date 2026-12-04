# Yuan 版本记录

## 1.1.1 · versionCode 3 · 2026-12-04

- 后台位置卡片显示高德解析的地址。地图「定位」查看最近上报点，「轨迹时段」筛选历史路线。
- 设备列表优先显示备注，隐藏历史占位设备 `default_device`。右上角「管理」集中提供设备设置、本机设置与密钥、修改密码和退出登录。
- 点按设备上的屏幕共享通知即可打开 Android 授权弹窗。授权后立即尝试上传首张截图，后续约每 20 秒上传一张。后台显示截图时间。
- Pages 在签名 APK 构建成功后发布。设备设置与静默更新各有独立入口，应用清单可勾选过滤系统应用。
- Pages 记录实际构建产物的版本。公开 Release 就绪后静默更新表单自动填入匹配的 APK 直链，管理员确认后下发到所选设备。

### 构建与发布

1. 本地核对 `app/build.gradle.kts` 的 `versionCode` 和 `versionName`、`app/src/main/AndroidManifest.xml`、签名和 `app/build/outputs/apk/release/output-metadata.json`。仓库使用 Gradle Wrapper 和 JDK 17。
2. 推送 `main` 或手动运行「Build Yuan APK」会产出 `Yuan-release-apk` Artifact，包含签名 APK 和 `SHA256SUMS.txt`。工作流沿用 `KEYSTORE_BASE64`、`KEYSTORE_PASSWORD`、`KEY_ALIAS` 和 `KEY_PASSWORD`，正式升级沿用设备上已安装版本的签名。
3. 推送与版本名称一致的标签（本次为 `v1.1.1`），或在手动运行时勾选 `publish_release`，会把签名 APK、校验文件和发布说明上传到 GitHub Release。公开 Release 提供供设备下载的 APK 直链。
4. 默认分支的构建完成后调用 `deploy-pages.yml`。有 Release 任务时先完成 Release，再读取同版本的 APK 直链并生成 Pages 的 `build-version.json`。
5. 先部署 `App-MDM-api`，使云端支持新的截图刷新间隔，再推送 App 和 Pages 更新。
6. 部署云函数时包含本机的 `amap.local.json`。后台登录后会读取其中配对的高德 Web JS Key 和 JS 安全密钥。也可在「管理 → 本机设置与密钥」中覆盖本浏览器使用的配置。

## 1.1.0 · versionCode 2 · 2026-12-04

- 锁屏设备所有者文案默认显示「当前设备受监管」。后台填写的自定义文案直接写入设备所有者字段，留空恢复默认值。Android 和厂商系统可另外显示系统监管声明，普通 Device Owner App 无法替换该声明。
- 「立即刷新」按下发指令编号确认上报。设备定位或上传失败时重试，锁屏期间使用允许空闲时触发的唤醒闹钟和短时 CPU 唤醒锁。Doze、厂商省电策略和网络状态仍会影响刷新时延。
- 后台「设备详情」展示心跳电量、充电状态、已安装应用、版本及当天前台使用时长。时长按设备本地日期统计，在设备端开启「使用情况访问权限」后显示。
- 后台可向指定设备发起屏幕共享请求。打开设备端控制台并在 Android 系统弹窗中授权后，后台通过 HTTPS 显示约每两秒更新一次的画面。会话最长 10 分钟，锁屏、设备端停止或后台结束会话时停止共享。
- 后台「临时围栏」支持为单台设备在高德地图选择圆心、输入半径并设定有效期。设备收到配置后会尝试至少每 30 秒采集一次地点。已登录的后台页面会轮询所有设备并弹出进入提醒。首次定位确认在圈内也会提醒，离开后再次进入会再次提醒。

### 部署与升级

1. 部署 `uniCloud-alipay/cloudfunctions/App-MDM-api` 整个目录，包括新增的 `geofence.js`。功能复用现有配置和定位集合。若后台仍在使用初始管理密码，先通过控制台修改密码。
2. 把 App 和 `index.html` 的改动推送到 GitHub，触发现有打包与页面部署流程。
3. 若通过后台静默升级，填写版本号 **2**、版本名称 **1.1.0**，并填写由原签名构建的 APK 下载地址。已接入设备在更新并完成心跳后可使用新增功能。

后续每次发布 App 时递增 `app/build.gradle.kts` 中的 `versionCode`，同步更新 `versionName`，并在本文件顶部新增版本条目。静默更新使用 `versionCode` 判断设备是否需要升级。

## 1.0.0 · versionCode 1

- 支持设备心跳、定时定位上报、后台手动定位、高德地图查看当前位置和历史轨迹。
- 支持 Device Owner 定位权限配置、桌面入口显隐、卸载控制、锁屏设备所有者信息和静默更新。
- 后台支持按设备设置心跳和上报间隔、轨迹保留时间及更新配置。
