# Fuck AD 3.0.8（10800）

本次 Android、Web 和服务端在同一版本交付。交付压缩包中的 Android 产物为未签名 Release，签名前无法安装。服务器、数据库与定时任务均需由部署环境启用。

**发布状态为待验收。** 完整压测运行在手机上的 Ubuntu PRoot，第三轮账本列表 P95 超过 500 毫秒。账本查询已优化并验证结果一致，交付 JAR 尚需在散热稳定的隔离主机复测。正式签名、生产密钥、渠道账单与真机验收情况见[验收报告](backend/VERIFICATION-3.0.8.md)。

## 用户可见变化

- 首页、应用、规则、我的四栏入口，含首次使用引导、运行状态、权限诊断、主题和稳定版或测试版更新渠道。最近任务隐藏默认关闭，保留用户已有选择。首页交回系统处理返回桌面的手势。
- 首页展示自动跳过和模块的本机统计。只有确认目标消失的事件计入成功次数。模块计数在本机核对调用方和框架作用域。服务未连接时不补记，尚无有效计数时单独提示。隐私页可关闭统计或日志，选择日志保留期，清除已有数据。匿名版本上报默认关闭。
- 从首页、快捷设置磁贴和运行通知暂停或恢复。应用详情可设置临时停用、敏感应用保护、冷却时间、规则来源及例外。日志支持筛选、查看详情、停用规则和提交误触反馈。
- 规则页增加试运行、冲突提示、更新差异、最近五份历史和回退。每个订阅默认手动更新，可选择每天自动更新和仅 Wi-Fi。回退后该来源恢复手动更新。
- 账号页提供登录记录、试用和赞助状态、设备解绑、适配申请、投票、消息和邮件偏好。应用打开时检查新消息。网页版增加用户与管理员页面，管理变更需确认并填写原因，支持审计查询、规则发布与回退、版本管理、备份状态和自愿上报的版本样本。
- 网页管理员可连续新增、修改、删除人工赞助，历史支付记录只读。保存后刷新账号权益，跨标签页切换账号或退出时关闭原账号的操作页面。
- 本机可导出明文 JSON、预览导入、恢复上一次导入前的配置。配置包含本地规则、停用项、应用名单、逐应用策略、SDK 开关及可公开的订阅。带凭据或查询参数的地址和未识别的私有路径不导出。授权、令牌、日志、私有订阅、下载缓存及 Root、Shizuku 等设备权限不随配置迁移。升级时自动跳过进程会单独保存旧版跳过设置。SDK 开关由主进程读取和恢复，预览后设置变化时须重新预览。
- 有效赞助用户可主动开启云同步。使用与登录密码独立的口令，Argon2id 派生密钥并用 AES-256-GCM 加密配置，设备密钥由 Android Keystore 保护。服务端保存密文和版本。口令遗失无法恢复密文。两端均变更时需明确选择保留哪一端。可单独关闭同步或删除云端快照。

## 本版网页和服务端扩展

- 登录、注册、找回密码和工作台按需加载。用户可查试用剩余时间、赞助档位、设备最近认证与解绑事件，按状态筛选应用，跟进申请、补充复审说明，按消息类别批量已读。切换账号清理历史和未完成读取。
- 后台沿用八个入口，新增趋势与实例监控、账户组合筛选和详情、渠道账本核对及脱敏 CSV、批量审核、规则和客户端发布预检、版本样本占比、恢复演练与迁移历史、审计筛选。
- 新能力通过可选的 v5 features 启用。旧 Android 的 v3、v4 登录及版本检测与旧网页接口继续保留。数据库 V3 由 Flyway 在启动时增量应用，历史缺失时间不回填。
- 服务端与网页在同一次发布中顺序切换。先跑迁移和旧端回归，再按 [网页手册](backend/frontkend-react/README.md) 安装静态资源并切换入口。对账与试用信息只由服务端决定。未核对真实渠道账单时，网页不会把站内入账额视为实际结算额。

## 交付文件

| 文件或目录 | 用途 |
| --- | --- |
| `android/Fuck-AD-3.0.8-10800-unsigned.apk` | 未签名、已混淆和资源压缩的 APK |
| `android/mapping.txt` | 本构建对应的 R8 映射，仅供发布负责人保存 |
| `backend/FKAD-3.0.8.jar` | Spring Boot 服务端 |
| `web/dist/` | 单独部署的网页静态资源 |
| `web/nginx.conf.example` | 同域反代示例，保留旧路由并增加 /v5 |
| `web/publish-static` | 原子切换静态入口，保留旧版哈希文件，支持切回 |
| `backend/ops/` | 加密备份、恢复演练、签名校验工具与配置示例 |
| `verification/` | [本地验收报告](backend/VERIFICATION-3.0.8.md)、测试计数、压力测试与恢复差异表 |
| `source/` | 本次主仓库和服务端子模块的增量 Git 包及基线说明 |
| `SHA256SUMS` | 包内文件摘要，可在解压目录运行 `sha256sum -c SHA256SUMS` |

## 升级前准备

1. 沿用已部署的 JWT 密钥对和外部配置。不要用新生成的 JWT 密钥替换现有密钥。Web 与旧客户端认证依赖密钥一致性。使用 JDK 26、MySQL 8 和 Redis。邮件、支付、管理员与跨域来源通过部署环境配置，参见 [接口与配置](backend/API-v5.md)。
2. 根据 [备份手册](backend/ops/README.md) 生成 GPG 加密备份，在隔离空库做恢复演练。确认备份报告由受信账户生成，服务账户只需读取权限。定时器默认每天运行，保留七日及四周备份。
3. 根据 [数据库升级与对账](backend/db/migrations/README.md) 在副本演练。新库和符合条件的旧库由 Flyway 启动迁移。旧浮点金额需停写、完成 24 小时内的备份恢复验证并配置 `FKAD_BACKUP_REPORT`，仅在真正停写时设置 `FKAD_MIGRATION_WRITES_STOPPED=true`。出现未知表结构、残留迁移状态或金额和额度差异时会中止。请先核对数据，不可直接删历史表或强行修复版本记录。
4. 首次升级由一个实例接管。迁移后核对旧版登录、绑定设备、赞助额度、试用、申请与支付回调，确认正常后再恢复写入并移除停写标记。Web 独立部署，保留旧接口和下载地址。正式发布登记前旧客户端继续使用原版本检测配置。已登记的正式更新只指向通过验签的稳定渠道。
5. 若迁移失败，保持停写并保留失败现场，按升级手册恢复到隔离库重新核对。若已经恢复业务写入，需先保全新增订单与流水。

更新现有部署前，按 [运维手册](backend/ops/README.md) 运行 `check-upgrade` 核对旧 JWT 公钥与当前密钥对。旧浮点金额库使用 `--legacy-money` 一并核对备份报告。该工具不执行停写或数据库迁移。

## 从交付包安装网页

以下命令从压缩包的解压根目录执行。按实际情况替换旧版 dist 路径。首次接管已有站点时安装旧版一次，已使用该发布工具的站点沿用已安装版本名。发布名称不可复用。

```sh
sha256sum -c SHA256SUMS
python3 web/publish-static publish /srv/releases/previous/dist /var/www/fkad previous
python3 web/publish-static publish web/dist /var/www/fkad 3.0.8-10800
```

Nginx 根目录指向 `/var/www/fkad/current`。初次配置使用 `web/nginx.conf.example`，按主机调整证书、域名和上游，运行 `nginx -t` 后平滑重载。需要切回网页时执行 `python3 web/publish-static activate /var/www/fkad previous`。仅切换入口不会回退服务端或数据库。

## 官方规则与 Android 发布

- 官方订阅使用独立的 EC P-256 签名密钥。服务端通过 `FKAD_RULE_PRIVATE_KEY_FILE` 读取 PKCS#8 PEM 私钥，服务端和 Android 构建使用同一个 `FKAD_RULE_PUBLIC_KEY`，格式为 Base64 编码的 X.509 DER 公钥。私钥不能进入 APK、源码或交付目录。
- 本次交付时未提供生产规则公钥，APK 中的官方订阅保持关闭。启用时需向构建环境提供公钥并用下方命令重新构建同一版本，保留新构建对应的映射文件。公钥未配置不影响普通订阅或本地规则。
- 配置了规则公钥时，Android 构建会检查编码和曲线。可在发布服务运行 `backend/ops/check-rule-key`，在客户端构建机使用 `--public-only --apk` 检查 APK 内的公钥。
- 对外发布前由签名负责人使用与现网安装包一致的正式证书签署 APK。通过 [验签脚本](backend/ops/README.md) 检查包名、证书、版本、16 KiB 对齐和摘要。服务端的 `FKAD_OFFICIAL_CERT_SHA256` 和 `FKAD_SIGNED_APK_REPORT` 必须与签名后文件一致。下载页和版本登记使用签名后的文件及摘要。
- 本次交付没有签名私钥、签名 APK 或伪造的发布报告。检查脚本只验签，不会签包。

## 真机验收与旧版共存

使用独立调试包名可以保留设备上的正式版和数据。请仅在获准安装测试包的设备上运行，先确认 `com.hujiayucc.hook.verification` 及其 `.test` 包名未被占用。不要使用正式包名执行覆盖安装。

```sh
./gradlew -PisolatedDeviceTest=true :app:assembleDebug :app:assembleDebugAndroidTest
./gradlew -PisolatedDeviceTest=true :app:connectedDebugAndroidTest
```

独立应用显示为 Fuck AD QA，禁用指向正式版的桌面快捷方式。测试使用调试证书，在非隔离包名下会跳过密钥写入测试。Keystore 用例连接内存测试账号，不访问线上服务。返回测试覆盖窗口样式、手势回退和搜索栏拦截。还需在开启手势导航的设备手动检查从主页滑回桌面及取消手势的系统动画。模块计数需在真实框架作用域内确认，检查关闭统计时不再累计。不要将调试包或测试规则公钥作为发布产物。

## 从源码验证和构建

Android 使用 JDK 17、Android SDK 37、Build Tools 36，初始化 author 和 gkd 子模块。下列命令在项目根目录执行。主机测试包含 Android 14、15 的返回手势回归以及 Android 15 上的数据库、配置恢复和模块计数权限检查。模块计数测试用模拟服务验证两个进程间的接口，真机仍需在框架连接后核对实际计数。

```sh
./gradlew -PhostTests :app:testDebugUnitTest :author:testDebugUnitTest :app:lintDebug :author:lintDebug :app:assembleDebugAndroidTest
./gradlew :app:assembleUnsignedRelease
```

服务端切换到 JDK 26 后在 backend 目录运行 `./gradlew test bootJar`。真实 MySQL 测试所需的隔离空库及配置见数据库手册。前端使用 Node.js 22，在 `backend/frontkend-react` 中执行以下命令。浏览器回归使用已构建的 `dist/` 及模拟接口，无需配置管理员或付款账号。已安装对应版本 Chromium 时可跳过浏览器安装。

```sh
npm ci
npm run lint && npm test && npm run build
npx playwright install chromium
npm run test:browser
```
