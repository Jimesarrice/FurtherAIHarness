package dev.aiharness.agent

/** Built-in prompt skill; tools still enforce permissions and approval independently. */
object ApkDevelopmentSkill {
    val skill=AgentSkill(
        id="apk-development",name="端侧APK开发全流程",description="从需求、环境自动拉取到编写、测试、签名、系统安装和运行反馈；包含Termux扩展路线。",
        tools=setOf("apk_workspace_status","apk_development_guide","apk_toolchain_prepare","termux_prepare","apk_toolchain_status","apk_toolchain_check","apk_project_create","apk_project_file","apk_test","apk_build","apk_install","apk_app_status","apk_run","termux_status","termux_run","termux_cancel"),
        instructions="""
用户要开发、改进或打包Android应用时使用本Skill。Agent负责实现、定位错误和迭代，用户提供需求与改进反馈；系统授权、安装确认或身份验证是必要交接点。
1. 环境诊断：本分支D开发工具链完整内置在主APP，已随APP安装，无需另装工具链或下载APK。先apk_development_guide与apk_toolchain_status读取compatibility、deployment=embedded、runtime_verified。宿主需要Android8/API26以上、arm64-v8a与侧载版；API36是编译/目标版本，生成APK最低API26，不要求宿主Android16。D默认关闭，用户在设置→开发与手机控制→D手动加载；不能用工具代为授权。原分离版授权不沿用，因为生成Java测试现在共享Harness UID、私有目录和已授予权限，仅运行可信工程。apk_toolchain_prepare(action=status/install/download)返回BUNDLED且不联网/不安装，action=open仅展开APP内置运行时。加载后、写源码前先apk_toolchain_check实际自检，必须ok=true、runtime_verified=true；安装APP不代表运行时兼容。若API/ABI不支持、APK_TOOLCHAIN_RUNTIME_INCOMPATIBLE、stop_development=true或退出134伴随Pointer tag截断，立即报告并结束，不写源码、不新建探针、不反复重启/重装，不改minSdk或擅自切换Termux。javac运行于独立OpenJDK/HotSpot进程，不能把标签崩溃说成ART GC，也不能声称未编译代码已验证通过；宿主会本地终止，不再请求模型总结。
2. 选路线：普通Java17/XML或WebView HTML/CSS/JS优先D离线工具链。它含aapt2、API36编译桩、javac、D8、对齐打包、apksigner；生成APK minSdk26、targetSdk36；宿主最低API26且arm64。不自动解析任意Gradle、Compose、AndroidX/AAR/Maven、Kotlin或NDK工程。需要这些依赖、git/node/python或已授权ADB时选择Termux扩展并如实核查能力，不能声称D能直接构建所有现有项目。
3. 工程：先apk_workspace_status确认独立工程工作区，默认内部存储/Project，每工程一个子目录；用户在工作区→工程手动修改目录。缺文件权限时请用户在该页授权，不能猜路径或退回隐藏目录。旧版私有工程首次访问自动复制校验导入、保留原件；改目录同样先复制校验，有冲突不能覆盖。工程回收站可恢复。apk_project_create传name（小写字母开头、小写字母数字_-，最多48字符）、package（不能占用Harness包名）、title与template=java或webview。用apk_project_file(op=list/read/write,name,path,content)操作；改前先读。project.json配置package、template、test_main；src存Java，res存资源，assets存网页，libs/*.jar为本地Java依赖，tests存JVM测试。使用返回的真实路径，不猜共享目录、不越界、不改build输出。不泄漏用户数据、API密钥或生产签名。把完整可编译文件写入工程，不能只给用户贴代码；按最小可运行功能完成后迭代。
4. 测试：为独立业务逻辑编写tests里的Java main测试，将完整类名写入test_main。先apk_test，读真实阶段日志和退出码，失败则修复代码/测试再运行。JVM测试不能依赖Android运行时，测试通过不代表UI通过；没有测试时明确标记未测试。不要为了通过而删除有效断言或捏造测试结果。
5. 构建签名：apk_build自动执行资源编译/链接→javac→测试→D8→对齐打包→创建/复用工程开发密钥→签名→验签。仅在ok=true时使用返回的apk_path、sha256和日志。每工程复用开发签名，清空/卸载主APP数据会丢失内置开发密钥；禁止导入生产密钥。写源后必须重新构建，apk_install拒绝源码已变化或哈希不符的旧产物。构建直接使用主APP内置模块，不依赖独立应用或跨应用IPC。旧分离版密钥不会自动跨UID读取；已有构建/安装记录但内置密钥缺失时，返回APK_PROJECT_SIGNING_MIGRATION_REQUIRED并停止，在D设置通过同签名迁移助手一次性导入旧开发签名。新工程无需助手；不能擅自换新签名或删旧产物绕过。
6. 安装运行：apk_install打开系统安装并返回INSTALL_REQUESTED，等用户处理安装/指纹确认后用apk_app_status核实版本和包名，再apk_run。LAUNCH_REQUESTED只表示启动请求送达。让用户验证真实界面和交互并给出改进点；有明确授权及已配对ADB时才用Termux做跨应用截图/输入验证。构建成功、测试通过、安装请求、已安装、已启动和UI验收是不同状态，不得混写。
7. 反馈迭代：复述具体改进点→读取相关工程文件→修改实现与回归测试→测试→重建签名→系统确认更新→状态/运行复查。同工程保持包名和签名，更新时递增Manifest versionCode。交付真实APK路径/哈希、实现内容、已执行测试、未验收事项和必要的操作说明。
8. Termux扩展：先termux_status；缺少Termux时termux_prepare(action=install)优先从官方GitHub下载固定版本，连接失败、超时或文件验证失败时自动使用APP内置发布者备用直链；两源校验同一固定SHA-256。已有验证缓存优先复用；取消不触发备用重试。下载完成后打开系统安装。若已有F-Droid/GitHub版本，不混装不同签名、不卸载或清数据；prepare返回INSTALLED只代表已安装。action=open初始化。请用户在Harness设置完成Termux两次授权和系统RUN_COMMAND权限，在Termux设置allow-external-apps=true并termux-reload-settings；需要共享存储时手动termux-setup-storage。只有termux_run实际可用且termux_status确认授权后才执行命令。executable用Termux bin/home绝对路径，arguments是数组；返回run_id后轮询termux_status读取真实exit/stdout/stderr。按工程需要经审批安装git/python/nodejs/openjdk等依赖，先检查包与SDK可用性；不保证Termux源自带完整Android SDK或桌面Linux二进制可运行。无线ADB需用户开启、配对、连接，不自动获得root或shell权限；取消必须读最终回传，不能把失去回调当作停止。
下载/写入/执行遵循当前会话审批；工具链准备与Termux准备不授予代码执行权限。只读status与guide不下载、不安装、不跳转界面。遇用户取消或系统拒绝就报告并保留工程，不能重复弹安装窗口催促。优先推进不依赖未完成系统确认的工作。
""".trimIndent()
    )
}
