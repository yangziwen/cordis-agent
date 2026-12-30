/*
 * Cordis-Java macOS 极简原生桌面壳（Objective-C + 系统内置 WKWebView，零第三方依赖）。
 *
 * 两种运行模式：
 * 1. 命令行传入 URL（由 `bin/cordis app` 调用）：打开窗口加载该地址，
 *    点击左上角红 × 或按 Cmd+Q 关闭窗口即退出进程，由外层脚本优雅停止 AgentServer；
 * 2. 访达直接双击 `Cordis.app`（无 URL 参数）：自动定位同级 `runtime/bin/java`
 *    与 `lib/cordis-java.jar` 拉起 AgentServer，等待就绪后加载，关窗时回收子进程。
 */
#import <Cocoa/Cocoa.h>
#import <WebKit/WebKit.h>
#import <arpa/inet.h>
#import <netinet/in.h>
#import <sys/socket.h>
#import <unistd.h>

static BOOL isTcpPortFree(NSString *host, int port) {
    if (port <= 0 || port > 65535) {
        return NO;
    }
    NSString *effective = (host.length == 0 || [host isEqualToString:@"localhost"])
        ? @"127.0.0.1" : host;
    NSString *clean = [effective stringByTrimmingCharactersInSet:
        [NSCharacterSet characterSetWithCharactersInString:@"[]"]];

    if ([clean containsString:@":"]) {
        int fd = socket(AF_INET6, SOCK_STREAM, 0);
        if (fd < 0) return NO;
        struct sockaddr_in6 addr;
        memset(&addr, 0, sizeof(addr));
        addr.sin6_family = AF_INET6;
        addr.sin6_port = htons((uint16_t)port);
        if (inet_pton(AF_INET6, clean.UTF8String, &addr.sin6_addr) != 1) {
            close(fd);
            return NO;
        }
        BOOL ok = (bind(fd, (struct sockaddr *)&addr, sizeof(addr)) == 0);
        close(fd);
        return ok;
    }

    int fd = socket(AF_INET, SOCK_STREAM, 0);
    if (fd < 0) return NO;
    struct sockaddr_in addr;
    memset(&addr, 0, sizeof(addr));
    addr.sin_family = AF_INET;
    addr.sin_port = htons((uint16_t)port);
    if (inet_pton(AF_INET, clean.UTF8String, &addr.sin_addr) != 1) {
        close(fd);
        return NO;
    }
    BOOL ok = (bind(fd, (struct sockaddr *)&addr, sizeof(addr)) == 0);
    close(fd);
    return ok;
}

static int findAvailablePort(NSString *host, int minPort, int maxPort) {
    for (int p = minPort; p <= maxPort; p++) {
        if (isTcpPortFree(host, p)) {
            return p;
        }
    }
    return -1;
}

static NSString *readCordisConfigValue(NSURL *configUrl, NSString *targetKey) {
    NSString *content = [NSString stringWithContentsOfURL:configUrl
                                                 encoding:NSUTF8StringEncoding
                                                    error:nil];
    if (content == nil) return nil;
    NSString *found = nil;
    NSArray<NSString *> *lines = [content componentsSeparatedByCharactersInSet:
        [NSCharacterSet newlineCharacterSet]];
    for (NSString *raw in lines) {
        NSString *line = [raw stringByTrimmingCharactersInSet:
            [NSCharacterSet whitespaceAndNewlineCharacterSet]];
        if (line.length == 0 || [line hasPrefix:@"#"]) continue;
        NSRange eq = [line rangeOfString:@"="];
        if (eq.location == NSNotFound || eq.location == 0) continue;
        NSString *key = [[line substringToIndex:eq.location]
            stringByTrimmingCharactersInSet:[NSCharacterSet whitespaceCharacterSet]];
        NSString *val = [[line substringFromIndex:eq.location + 1]
            stringByTrimmingCharactersInSet:[NSCharacterSet whitespaceCharacterSet]];
        if ([key isEqualToString:targetKey]) {
            found = val;
        }
    }
    return found;
}

static BOOL hasCordisConfigKey(NSURL *configUrl, NSString *targetKey) {
    return readCordisConfigValue(configUrl, targetKey) != nil;
}

/**
 * 从访达双击启动的 GUI 应用只会拿到极简 PATH（/usr/bin:/bin:/usr/sbin:/sbin），
 * 补齐常见的 Homebrew / pyenv / conda / 本地 bin 目录，避免 run_script 找不到 python3/python。
 *
 * <p>环境变量直接继承当前进程环境（含通过 {@code launchctl setenv CORDIS_JAVA_API_KEY ...}
 * 注入到当前登录会话的内存态变量），刻意不读取 {@code ~/.zshrc} 等落盘配置。
 */
static NSDictionary<NSString *, NSString *> *buildServerEnvironment(void) {
    NSMutableDictionary<NSString *, NSString *> *env =
        [[[NSProcessInfo processInfo] environment] mutableCopy];
    NSString *home = NSHomeDirectory();
    NSArray<NSString *> *extras = @[
        @"/opt/homebrew/bin",
        @"/opt/homebrew/sbin",
        @"/usr/local/bin",
        @"/usr/local/sbin",
        [home stringByAppendingPathComponent:@".pyenv/shims"],
        [home stringByAppendingPathComponent:@".local/bin"],
        [home stringByAppendingPathComponent:@"miniforge3/bin"],
        [home stringByAppendingPathComponent:@"miniconda3/bin"],
        [home stringByAppendingPathComponent:@"anaconda3/bin"]
    ];
    NSString *currentPath = env[@"PATH"] ?: @"/usr/bin:/bin:/usr/sbin:/sbin";
    NSArray<NSString *> *existing = [currentPath componentsSeparatedByString:@":"];
    NSMutableArray<NSString *> *merged = [NSMutableArray array];
    NSFileManager *fm = [NSFileManager defaultManager];
    for (NSString *dir in extras) {
        BOOL isDir = NO;
        if ([fm fileExistsAtPath:dir isDirectory:&isDir] && isDir && ![existing containsObject:dir]) {
            [merged addObject:dir];
        }
    }
    [merged addObjectsFromArray:existing];
    env[@"PATH"] = [merged componentsJoinedByString:@":"];
    if ([env[@"LANG"] length] == 0) {
        env[@"LANG"] = @"en_US.UTF-8";
    }
    return env;
}

@interface CordisAppDelegate : NSObject <NSApplicationDelegate, WKUIDelegate, WKNavigationDelegate>
@property (nonatomic, strong) NSWindow *window;
@property (nonatomic, strong) WKWebView *webView;
@property (nonatomic, strong) NSTask *ownedServer;
@property (nonatomic, strong) NSURL *initialUrl;
@property (nonatomic, assign) NSSize initialSize;
@end

@implementation CordisAppDelegate

- (instancetype)init {
    self = [super init];
    if (self) {
        _initialSize = NSMakeSize(1280, 820);
    }
    return self;
}

- (void)applicationDidFinishLaunching:(NSNotification *)notification {
    [self parseArguments];
    NSString *iconPng = [[NSBundle mainBundle] pathForResource:@"cordis" ofType:@"png"];
    if (iconPng != nil) {
        NSImage *img = [[NSImage alloc] initWithContentsOfFile:iconPng];
        if (img != nil) {
            [NSApp setApplicationIconImage:img];
        }
    }
    [self setupMainMenu];
    [self setupWindow];

    if (self.initialUrl != nil) {
        [self loadUrl:self.initialUrl];
    } else {
        [self launchBundledServer];
    }

    [NSApp activateIgnoringOtherApps:YES];
}

- (BOOL)applicationShouldTerminateAfterLastWindowClosed:(NSApplication *)sender {
    return YES;
}

- (void)applicationWillTerminate:(NSNotification *)notification {
    [self stopOwnedServer];
}

// ---------- 参数解析 ----------

- (void)parseArguments {
    NSArray<NSString *> *args = [[NSProcessInfo processInfo] arguments];
    for (NSUInteger i = 1; i < args.count; i++) {
        NSString *arg = args[i];
        if ([arg hasPrefix:@"http://"] || [arg hasPrefix:@"https://"]) {
            self.initialUrl = [NSURL URLWithString:arg];
        } else if ([arg containsString:@","]) {
            NSArray<NSString *> *parts = [arg componentsSeparatedByString:@","];
            if (parts.count == 2) {
                double w = [[parts[0] stringByTrimmingCharactersInSet:[NSCharacterSet whitespaceCharacterSet]] doubleValue];
                double h = [[parts[1] stringByTrimmingCharactersInSet:[NSCharacterSet whitespaceCharacterSet]] doubleValue];
                if (w >= 480 && h >= 360) {
                    self.initialSize = NSMakeSize(w, h);
                }
            }
        }
    }
}

// ---------- 窗口与 WebView ----------

- (void)setupWindow {
    WKWebViewConfiguration *config = [[WKWebViewConfiguration alloc] init];
    config.websiteDataStore = [WKWebsiteDataStore defaultDataStore];
    [config.preferences setValue:@YES forKey:@"developerExtrasEnabled"];

    NSRect rect = NSMakeRect(0, 0, self.initialSize.width, self.initialSize.height);
    self.webView = [[WKWebView alloc] initWithFrame:rect configuration:config];
    self.webView.UIDelegate = self;
    self.webView.navigationDelegate = self;
    self.webView.autoresizingMask = NSViewWidthSizable | NSViewHeightSizable;

    NSWindowStyleMask style = NSWindowStyleMaskTitled
        | NSWindowStyleMaskClosable
        | NSWindowStyleMaskMiniaturizable
        | NSWindowStyleMaskResizable;
    self.window = [[NSWindow alloc] initWithContentRect:rect
                                              styleMask:style
                                                backing:NSBackingStoreBuffered
                                                  defer:NO];
    self.window.title = @"Cordis Agent";
    self.window.minSize = NSMakeSize(800, 560);
    self.window.contentView = self.webView;
    [self.window center];
    [self.window setFrameAutosaveName:@"CordisAgentMainWindow"];
    [self.window makeKeyAndOrderFront:nil];
}

- (void)loadUrl:(NSURL *)url {
    [self.webView loadRequest:[NSURLRequest requestWithURL:url]];
}

// ---------- 菜单栏（确保 Cmd+C/V/X/A/Z/R/Q 与缩放原生可用） ----------

- (void)setupMainMenu {
    NSMenu *mainMenu = [[NSMenu alloc] init];

    NSMenuItem *appItem = [[NSMenuItem alloc] init];
    NSMenu *appMenu = [[NSMenu alloc] initWithTitle:@"Cordis"];
    [appMenu addItemWithTitle:@"隐藏 Cordis" action:@selector(hide:) keyEquivalent:@"h"];
    NSMenuItem *hideOthers = [appMenu addItemWithTitle:@"隐藏其他" action:@selector(hideOtherApplications:) keyEquivalent:@"h"];
    hideOthers.keyEquivalentModifierMask = NSEventModifierFlagCommand | NSEventModifierFlagOption;
    [appMenu addItemWithTitle:@"全部显示" action:@selector(unhideAllApplications:) keyEquivalent:@""];
    [appMenu addItem:[NSMenuItem separatorItem]];
    [appMenu addItemWithTitle:@"退出 Cordis" action:@selector(terminate:) keyEquivalent:@"q"];
    appItem.submenu = appMenu;
    [mainMenu addItem:appItem];

    NSMenuItem *editItem = [[NSMenuItem alloc] init];
    NSMenu *editMenu = [[NSMenu alloc] initWithTitle:@"编辑"];
    [editMenu addItemWithTitle:@"撤销" action:NSSelectorFromString(@"undo:") keyEquivalent:@"z"];
    [editMenu addItemWithTitle:@"重做" action:NSSelectorFromString(@"redo:") keyEquivalent:@"Z"];
    [editMenu addItem:[NSMenuItem separatorItem]];
    [editMenu addItemWithTitle:@"剪切" action:@selector(cut:) keyEquivalent:@"x"];
    [editMenu addItemWithTitle:@"拷贝" action:@selector(copy:) keyEquivalent:@"c"];
    [editMenu addItemWithTitle:@"粘贴" action:@selector(paste:) keyEquivalent:@"v"];
    [editMenu addItemWithTitle:@"全选" action:@selector(selectAll:) keyEquivalent:@"a"];
    editItem.submenu = editMenu;
    [mainMenu addItem:editItem];

    NSMenuItem *viewItem = [[NSMenuItem alloc] init];
    NSMenu *viewMenu = [[NSMenu alloc] initWithTitle:@"视图"];
    [viewMenu addItemWithTitle:@"刷新页面" action:@selector(reloadPage:) keyEquivalent:@"r"];
    [viewMenu addItem:[NSMenuItem separatorItem]];
    [viewMenu addItemWithTitle:@"放大" action:@selector(zoomIn:) keyEquivalent:@"+"];
    [viewMenu addItemWithTitle:@"缩小" action:@selector(zoomOut:) keyEquivalent:@"-"];
    [viewMenu addItemWithTitle:@"实际大小" action:@selector(zoomReset:) keyEquivalent:@"0"];
    viewItem.submenu = viewMenu;
    [mainMenu addItem:viewItem];

    NSMenuItem *winItem = [[NSMenuItem alloc] init];
    NSMenu *winMenu = [[NSMenu alloc] initWithTitle:@"窗口"];
    [winMenu addItemWithTitle:@"最小化" action:@selector(performMiniaturize:) keyEquivalent:@"m"];
    [winMenu addItemWithTitle:@"关闭窗口" action:@selector(performClose:) keyEquivalent:@"w"];
    winItem.submenu = winMenu;
    [mainMenu addItem:winItem];

    NSApp.mainMenu = mainMenu;
    NSApp.windowsMenu = winMenu;
}

- (void)reloadPage:(id)sender {
    [self.webView reload];
}

- (void)zoomIn:(id)sender {
    CGFloat next = self.webView.pageZoom + 0.1;
    self.webView.pageZoom = next > 2.0 ? 2.0 : next;
}

- (void)zoomOut:(id)sender {
    CGFloat next = self.webView.pageZoom - 0.1;
    self.webView.pageZoom = next < 0.6 ? 0.6 : next;
}

- (void)zoomReset:(id)sender {
    self.webView.pageZoom = 1.0;
}

// ---------- 外链代理 ----------

- (WKWebView *)webView:(WKWebView *)webView
    createWebViewWithConfiguration:(WKWebViewConfiguration *)configuration
               forNavigationAction:(WKNavigationAction *)navigationAction
                    windowFeatures:(WKWindowFeatures *)windowFeatures {
    NSURL *url = navigationAction.request.URL;
    if (url != nil) {
        [[NSWorkspace sharedWorkspace] openURL:url];
    }
    return nil;
}

- (void)webView:(WKWebView *)webView
    decidePolicyForNavigationAction:(WKNavigationAction *)navigationAction
                    decisionHandler:(void (^)(WKNavigationActionPolicy))decisionHandler {
    if (navigationAction.navigationType == WKNavigationTypeLinkActivated) {
        NSURL *url = navigationAction.request.URL;
        NSString *currentHost = webView.URL.host;
        if (url != nil && currentHost != nil && ![url.host isEqualToString:currentHost]) {
            [[NSWorkspace sharedWorkspace] openURL:url];
            decisionHandler(WKNavigationActionPolicyCancel);
            return;
        }
    }
    decisionHandler(WKNavigationActionPolicyAllow);
}

- (void)webView:(WKWebView *)webView didFinishNavigation:(WKNavigation *)navigation {
    if (webView.title.length > 0) {
        self.window.title = webView.title;
    }
}

// ---------- 访达直接双击 Cordis.app 时自举拉起同级 AgentServer ----------

- (void)launchBundledServer {
    NSURL *distHome = [[[NSBundle mainBundle] bundleURL] URLByDeletingLastPathComponent];
    NSURL *javaBin = [distHome URLByAppendingPathComponent:@"runtime/bin/java"];
    NSURL *jarFile = [distHome URLByAppendingPathComponent:@"lib/cordis-java.jar"];

    NSFileManager *fm = [NSFileManager defaultManager];
    if (![fm isExecutableFileAtPath:javaBin.path] || ![fm fileExistsAtPath:jarFile.path]) {
        [self showErrorAndQuitWithTitle:@"找不到 Cordis 运行环境"
                                 detail:@"请保持 Cordis.app 位于绿色包根目录（与 runtime/、lib/ 同级），或通过终端执行 ./bin/cordis app 启动。"];
        return;
    }

    NSString *loading = @"<html><body style='font-family:-apple-system,sans-serif;"
                         "display:flex;align-items:center;justify-content:center;"
                         "height:100vh;margin:0;color:#64748b;'>正在启动 Cordis Agent 服务…</body></html>";
    [self.webView loadHTMLString:loading baseURL:nil];

    NSTask *task = [[NSTask alloc] init];
    task.executableURL = javaBin;
    task.currentDirectoryURL = distHome;
    task.environment = buildServerEnvironment();

    NSMutableArray<NSString *> *javaArgs = [NSMutableArray array];
    if ([self isJava24OrNewer:javaBin]) {
        [javaArgs addObject:@"--enable-native-access=ALL-UNNAMED"];
    }
    [javaArgs addObject:[NSString stringWithFormat:@"-Dcordis.home=%@", distHome.path]];
    [javaArgs addObjectsFromArray:@[@"-jar", jarFile.path, @"server"]];

    NSURL *cfgUrl = [distHome URLByAppendingPathComponent:@"cordis.config"];
    // 访达直接双击启动无法传命令行参数：默认开启完整桌面能力
    // （写工作区、HTTP、CDP 浏览器、全量域名、python3/python 执行 + 网页人审）；
    // 若同级 cordis.config 已显式配置某一项，则尊重配置文件，不强制覆盖。
    if (!hasCordisConfigKey(cfgUrl, @"allow-write")) {
        [javaArgs addObject:@"--allow-write"];
    }
    if (!hasCordisConfigKey(cfgUrl, @"enable-http")) {
        [javaArgs addObject:@"--enable-http"];
    }
    if (!hasCordisConfigKey(cfgUrl, @"enable-cdp")) {
        [javaArgs addObject:@"--enable-cdp"];
    }
    if (!hasCordisConfigKey(cfgUrl, @"allow-host")) {
        [javaArgs addObjectsFromArray:@[@"--allow-host", @"*"]];
    }
    if (!hasCordisConfigKey(cfgUrl, @"allow-exec")) {
        [javaArgs addObjectsFromArray:@[@"--allow-exec", @"python3", @"--allow-exec", @"python"]];
        if (!hasCordisConfigKey(cfgUrl, @"exec-approve")) {
            [javaArgs addObject:@"--exec-approve"];
        }
    }

    NSString *bindHost = readCordisConfigValue(cfgUrl, @"bind");
    if (bindHost.length == 0) {
        bindHost = @"127.0.0.1";
    }
    NSString *cfgPortStr = readCordisConfigValue(cfgUrl, @"port");
    BOOL useConfiguredPort = NO;
    if (cfgPortStr.length > 0) {
        NSInteger cfgPort = [cfgPortStr integerValue];
        if ([cfgPortStr isEqualToString:@"0"]
            || (cfgPort > 0 && isTcpPortFree(bindHost, (int)cfgPort))) {
            useConfiguredPort = YES;
        }
    }
    if (!useConfiguredPort) {
        int chosen = findAvailablePort(bindHost, 8000, 9000);
        if (chosen > 0) {
            [javaArgs addObjectsFromArray:@[@"--port", [NSString stringWithFormat:@"%d", chosen]]];
        }
    }
    task.arguments = javaArgs;

    NSPipe *pipe = [NSPipe pipe];
    task.standardOutput = pipe;
    task.standardError = pipe;
    self.ownedServer = task;

    NSMutableString *collected = [NSMutableString string];
    NSLock *lock = [[NSLock alloc] init];
    __block BOOL opened = NO;
    __weak typeof(self) weakSelf = self;

    pipe.fileHandleForReading.readabilityHandler = ^(NSFileHandle *handle) {
        NSData *data = [handle availableData];
        if (data.length == 0) {
            handle.readabilityHandler = nil;
            return;
        }
        NSString *chunk = [[NSString alloc] initWithData:data encoding:NSUTF8StringEncoding];
        if (chunk == nil) return;

        [lock lock];
        [collected appendString:chunk];
        BOOL alreadyOpened = opened;
        NSString *snapshot = [collected copy];
        [lock unlock];

        if (!alreadyOpened) {
            NSURL *url = [CordisAppDelegate extractConsoleUrlFromText:snapshot];
            if (url != nil) {
                [lock lock];
                opened = YES;
                [lock unlock];
                dispatch_async(dispatch_get_main_queue(), ^{
                    [weakSelf loadUrl:url];
                });
            }
        }
    };

    task.terminationHandler = ^(NSTask *finished) {
        pipe.fileHandleForReading.readabilityHandler = nil;
        [lock lock];
        BOOL wasOpened = opened;
        NSString *logText = [collected copy];
        [lock unlock];
        if (!wasOpened) {
            dispatch_async(dispatch_get_main_queue(), ^{
                NSString *trimmed = [logText stringByTrimmingCharactersInSet:[NSCharacterSet whitespaceAndNewlineCharacterSet]];
                NSString *hint = trimmed.length > 0
                    ? trimmed
                    : [NSString stringWithFormat:@"AgentServer 启动失败（退出码 %d）。请检查环境变量 CORDIS_JAVA_API_KEY 或 cordis.config。", finished.terminationStatus];
                [weakSelf showErrorAndQuitWithTitle:@"Cordis Agent 启动失败" detail:hint];
            });
        }
    };

    NSError *err = nil;
    if (![task launchAndReturnError:&err]) {
        [self showErrorAndQuitWithTitle:@"无法启动内置 Java"
                                 detail:err.localizedDescription ?: @"未知错误"];
    }
}

- (void)stopOwnedServer {
    NSTask *task = self.ownedServer;
    if (task == nil || !task.isRunning) {
        return;
    }
    [task terminate];
    NSDate *deadline = [NSDate dateWithTimeIntervalSinceNow:3.0];
    while (task.isRunning && [deadline timeIntervalSinceNow] > 0) {
        [NSThread sleepForTimeInterval:0.05];
    }
    if (task.isRunning) {
        kill(task.processIdentifier, SIGKILL);
    }
    self.ownedServer = nil;
}

- (BOOL)isJava24OrNewer:(NSURL *)javaBin {
    NSTask *probe = [[NSTask alloc] init];
    probe.executableURL = javaBin;
    probe.arguments = @[@"-version"];
    NSPipe *pipe = [NSPipe pipe];
    probe.standardOutput = pipe;
    probe.standardError = pipe;
    NSError *err = nil;
    if (![probe launchAndReturnError:&err]) {
        return NO;
    }
    [probe waitUntilExit];
    NSData *data = [pipe.fileHandleForReading readDataToEndOfFile];
    NSString *text = [[NSString alloc] initWithData:data encoding:NSUTF8StringEncoding];
    if (text == nil) return NO;
    NSRegularExpression *re = [NSRegularExpression regularExpressionWithPattern:@"\"([0-9]+)" options:0 error:nil];
    NSTextCheckingResult *m = [re firstMatchInString:text options:0 range:NSMakeRange(0, text.length)];
    if (m != nil && m.numberOfRanges > 1) {
        NSInteger major = [[text substringWithRange:[m rangeAtIndex:1]] integerValue];
        return major >= 24;
    }
    return NO;
}

+ (NSURL *)extractConsoleUrlFromText:(NSString *)text {
    NSArray<NSString *> *lines = [text componentsSeparatedByString:@"\n"];
    NSRegularExpression *re = [NSRegularExpression regularExpressionWithPattern:@"http://[^\\s]+" options:0 error:nil];
    for (NSString *line in lines) {
        if ([line containsString:@"网页控制台"]) {
            NSTextCheckingResult *m = [re firstMatchInString:line options:0 range:NSMakeRange(0, line.length)];
            if (m != nil) {
                return [NSURL URLWithString:[line substringWithRange:m.range]];
            }
        }
    }
    return nil;
}

- (void)showErrorAndQuitWithTitle:(NSString *)title detail:(NSString *)detail {
    NSAlert *alert = [[NSAlert alloc] init];
    alert.alertStyle = NSAlertStyleWarning;
    alert.messageText = title;
    alert.informativeText = detail;
    [alert addButtonWithTitle:@"退出"];
    [alert runModal];
    [NSApp terminate:nil];
}

@end

static int makeRoundedMacIcon(NSString *srcPath, NSString *dstPath) {
    NSImage *src = [[NSImage alloc] initWithContentsOfFile:srcPath];
    if (src == nil) {
        fprintf(stderr, "cannot read source icon: %s\n", srcPath.UTF8String);
        return 1;
    }
    const NSInteger canvasSize = 1024;
    NSBitmapImageRep *rep = [[NSBitmapImageRep alloc]
        initWithBitmapDataPlanes:NULL
                      pixelsWide:canvasSize
                      pixelsHigh:canvasSize
                   bitsPerSample:8
                 samplesPerPixel:4
                        hasAlpha:YES
                        isPlanar:NO
                  colorSpaceName:NSCalibratedRGBColorSpace
                     bytesPerRow:0
                    bitsPerPixel:0];
    if (rep == nil) {
        return 1;
    }
    rep.size = NSMakeSize(canvasSize, canvasSize);

    NSGraphicsContext *ctx = [NSGraphicsContext graphicsContextWithBitmapImageRep:rep];
    [NSGraphicsContext saveGraphicsState];
    [NSGraphicsContext setCurrentContext:ctx];
    ctx.imageInterpolation = NSImageInterpolationHigh;

    // 遵循 macOS App Icon 规范：1024x1024 画布内留 100px 透明边距，主体 824x824 圆角矩形（r=185）+ 柔和投影
    NSRect iconRect = NSMakeRect(100, 100, 824, 824);
    NSBezierPath *clipPath = [NSBezierPath bezierPathWithRoundedRect:iconRect xRadius:185 yRadius:185];

    // 先画底层投影
    [NSGraphicsContext saveGraphicsState];
    NSShadow *shadow = [[NSShadow alloc] init];
    shadow.shadowOffset = NSMakeSize(0, -12);
    shadow.shadowBlurRadius = 22;
    shadow.shadowColor = [[NSColor blackColor] colorWithAlphaComponent:0.28];
    [shadow set];
    [[NSColor colorWithCalibratedRed:0.06 green:0.15 blue:0.34 alpha:1.0] setFill];
    [clipPath fill];
    [NSGraphicsContext restoreGraphicsState];

    // 再按圆角路径裁切绘制源图
    [NSGraphicsContext saveGraphicsState];
    [clipPath addClip];
    [src drawInRect:iconRect
           fromRect:NSZeroRect
          operation:NSCompositingOperationSourceOver
           fraction:1.0];
    [NSGraphicsContext restoreGraphicsState];

    // 细微高光描边，暗色/亮色 Dock 背景下边缘都清晰利落
    [[[NSColor whiteColor] colorWithAlphaComponent:0.16] setStroke];
    clipPath.lineWidth = 3.0;
    [clipPath stroke];

    [NSGraphicsContext restoreGraphicsState];

    NSData *png = [rep representationUsingType:NSBitmapImageFileTypePNG properties:@{}];
    if (png == nil || ![png writeToFile:dstPath atomically:YES]) {
        fprintf(stderr, "cannot write rounded icon: %s\n", dstPath.UTF8String);
        return 1;
    }
    return 0;
}

int main(int argc, const char *argv[]) {
    @autoreleasepool {
        if (argc == 4 && strcmp(argv[1], "--make-icon") == 0) {
            return makeRoundedMacIcon(
                [NSString stringWithUTF8String:argv[2]],
                [NSString stringWithUTF8String:argv[3]]
            );
        }
        NSApplication *app = [NSApplication sharedApplication];
        [app setActivationPolicy:NSApplicationActivationPolicyRegular];
        CordisAppDelegate *delegate = [[CordisAppDelegate alloc] init];
        app.delegate = delegate;
        [app run];
    }
    return 0;
}
