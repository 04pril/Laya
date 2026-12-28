#define YTMUWG_TESTING 1
#include "../iosApp/ProxyNative/YTMUWGCore.m"
#include <spawn.h>
#include <sys/wait.h>

extern char **environ;

// The Go engine is not part of this test.
char *YTMUWGInspect(char *text) { return NULL; }
int YTMUWGStart(char *text, char *user, char *pass, int listenerFD, int port) { return port; }
char *YTMUWGStatus(void) { return NULL; }
int YTMUWGRebind(void) { return 0; }
void YTMUWGStop(void) {}
char *YTMUWGLookup(char *host) { return NULL; }
char *YTMUWGRedact(char *text) { return NULL; }
void YTMUWGFree(char *p) { free(p); }
NSArray<NSString *> *YTMUWGTransportReportLines(void) { return @[]; }
// The core calls this inside its constructor, for every connection kind.
void YTMUWGInstallTransportPatches(void) {
    if (getenv("GUARD_CRASH_IN_CONSTRUCTOR")) abort();
}

static const double kGuardSeconds = 0.4;

static void check(BOOL ok, NSString *what) {
    if (ok) return;
    fprintf(stderr, "FAIL: %s\n", what.UTF8String);
    exit(1);
}

static void run(double seconds) { CFRunLoopRunInMode(kCFRunLoopDefaultMode, seconds, false); }

// One process of the app: the real constructor has already run; `steps` are the UIKit notifications that follow, in
// the order an iOS 27 simulator posts them for a scene-based app.
static int child(NSArray<NSString *> *steps) {
    NSUserDefaults *defaults = NSUserDefaults.standardUserDefaults;
    void (^post)(NSString *) = ^(NSString *name) {
        [NSNotificationCenter.defaultCenter postNotificationName:[NSString stringWithFormat:@"UIApplication%@Notification", name] object:nil];
    };
    for (NSString *step in steps) {
        if ([step isEqual:@"foreground-launch"]) {
            post(@"DidFinishLaunching"); post(@"WillEnterForeground"); run(0.05); post(@"DidBecomeActive");
        } else if ([step isEqual:@"background-launch"]) {
            post(@"DidFinishLaunching"); run(0.05);
        } else if ([step isEqual:@"finish-launching"]) {
            post(@"DidFinishLaunching");
        } else if ([step isEqual:@"foreground"]) {
            post(@"WillEnterForeground"); post(@"DidBecomeActive");
        } else if ([step isEqual:@"background"]) {
            post(@"DidEnterBackground");
        } else if ([step isEqual:@"terminate"]) {
            post(@"WillTerminate");
        } else if ([step isEqual:@"half"]) {
            run(kGuardSeconds / 2);
        } else if ([step isEqual:@"long"]) {
            run(kGuardSeconds * 2);
        } else if ([step isEqual:@"clear"]) {
            [defaults removeObjectForKey:@"LayaProxyLaunchGuard"];
        } else if ([step isEqual:@"crash"]) {
            abort();
        } else if ([step isEqual:@"killed"]) {
            kill(getpid(), SIGKILL);
        } else if ([step hasPrefix:@"expect="]) {
            NSString *state = [NSString stringWithFormat:@"expect=%ld,%@,%@", (long)[defaults integerForKey:@"LayaProxyLaunchGuard"],
                gActive ? @"on" : @"off", [defaults boolForKey:@"LayaProxyDisabledAfterCrashes"] ? @"notice" : @"quiet"];
            check([state isEqual:step], [NSString stringWithFormat:@"%@ but found %@", step, state]);
        } else {
            check(NO, [@"unknown step " stringByAppendingString:step]);
        }
    }
    return 0;
}

static NSString *executable;
static NSDictionary *connection;

static int launch(NSString *steps, NSDictionary *extra) {
    NSMutableDictionary *env = [NSProcessInfo.processInfo.environment mutableCopy];
    [env addEntriesFromDictionary:connection];
    [env addEntriesFromDictionary:extra ?: @{}];
    env[@"YTMUWG_TEST_GUARD_SECONDS"] = @(kGuardSeconds).stringValue;
    char **envp = calloc(env.count + 1, sizeof(char *));
    __block size_t i = 0;
    [env enumerateKeysAndObjectsUsingBlock:^(NSString *key, NSString *value, BOOL *stop) {
        envp[i++] = strdup([NSString stringWithFormat:@"%@=%@", key, value].UTF8String);
    }];
    char *argv[] = {(char *)executable.UTF8String, (char *)steps.UTF8String, NULL};
    pid_t pid = 0;
    int status = 0;
    check(posix_spawn(&pid, executable.UTF8String, NULL, NULL, argv, envp) == 0, @"start a launch");
    check(waitpid(pid, &status, 0) == pid, @"wait for a launch");
    for (size_t n = 0; envp[n]; n++) free(envp[n]);
    free(envp);
    return status;
}

static void ends(NSString *steps) {
    check(launch(steps, nil) == 0, [NSString stringWithFormat:@"%@: %@", connection[@"YTMUWG_TEST_KIND"], steps]);
}
static void dies(NSString *steps, int signal) {
    int status = launch(steps, nil);
    check(WIFSIGNALED(status) && WTERMSIG(status) == signal, [@"must die: " stringByAppendingString:steps]);
}
// The stored failures, read by a process whose own count is taken back again.
static void failures(int count, NSString *after) {
    int status = launch([NSString stringWithFormat:@"background-launch expect=%d,on,quiet", count], nil);
    check(status == 0, [NSString stringWithFormat:@"%@: %d earlier failures after %@", connection[@"YTMUWG_TEST_KIND"], count, after]);
}

static void testRules(void) {
    LaunchGuardState s = {.unfinished = 1};
    s = LaunchGuardNext(LaunchGuardNext(s, LaunchGuardRunning), LaunchGuardRunning);
    check(s.unfinished == 2 && s.counted, @"A process counts once");
    s = LaunchGuardNext(LaunchGuardNext(s, LaunchGuardLeft), LaunchGuardLeft);
    check(s.unfinished == 1 && !s.counted, @"Leaving takes back only the process's own count");
    s = LaunchGuardNext(s, LaunchGuardRunning);
    check(s.unfinished == 2 && s.counted, @"Coming to the foreground counts");
    s.unfinished = 0;
    check(LaunchGuardNext(s, LaunchGuardLeft).unfinished == 0, @"A cleared count stays cleared");
    s = LaunchGuardNext(s, LaunchGuardSurvived);
    s = LaunchGuardNext(LaunchGuardNext(s, LaunchGuardLeft), LaunchGuardRunning);
    check(s.unfinished == 0 && !s.counted, @"A process that survived is not counted again");
}

static void testLaunches(void) {
    // Normal use never adds up.
    for (int i = 0; i < 3; i++) ends(@"expect=1,on,quiet foreground-launch background expect=0,on,quiet");
    for (int i = 0; i < 3; i++) ends(@"foreground-launch terminate expect=0,on,quiet");
    for (int i = 0; i < 3; i++) dies(@"background-launch expect=0,on,quiet killed", SIGKILL);

    // Counted at once, while launching and in the foreground; an earlier failure stays through normal use.
    dies(@"crash", SIGABRT);
    failures(1, @"a crash right after the constructor");
    ends(@"expect=2,on,quiet foreground-launch half background expect=1,on,quiet");
    ends(@"background-launch long expect=1,on,quiet foreground expect=2,on,quiet background expect=1,on,quiet");
    // Short visits do not add up to one long one.
    ends(@"foreground-launch half background foreground half background foreground half background expect=1,on,quiet");
    ends(@"foreground-launch long expect=0,on,quiet background foreground expect=0,on,quiet");

    dies(@"finish-launching crash", SIGABRT);
    failures(1, @"a crash while launching");
    ends(@"clear");
    dies(@"foreground-launch half crash", SIGABRT);
    failures(1, @"a crash in the foreground");
    ends(@"clear");
    dies(@"background-launch foreground crash", SIGABRT);
    failures(1, @"a crash after a background launch was opened");
    ends(@"clear");
    dies(@"foreground-launch background foreground crash", SIGABRT);
    failures(1, @"a crash on coming back");
    ends(@"clear");
    dies(@"foreground-launch long crash", SIGABRT);
    failures(0, @"a crash after the guard time");

    // A prewarmed process that iOS throws away is not a failure; one that goes on is counted.
    check(launch(@"expect=0,on,quiet finish-launching expect=1,on,quiet", @{@"ActivePrewarm": @"1"}) == 0, @"Prewarmed");
    ends(@"clear");

    // Quitting on purpose clears everything, also when UIKit reports the background afterwards.
    dies(@"crash", SIGABRT);
    ends(@"foreground-launch clear background expect=0,on,quiet");
    dies(@"crash", SIGABRT);
    ends(@"foreground-launch clear");
    failures(0, @"quitting on purpose");

    // The crash loop: the third launch starts direct, with the note.
    for (int i = 0; i < 2; i++) {
        int status = launch(@"", @{@"GUARD_CRASH_IN_CONSTRUCTOR": @"1"});
        check(WIFSIGNALED(status) && WTERMSIG(status) == SIGABRT, @"Crash in the constructor");
    }
    ends(@"expect=0,off,notice");
}

static void forget(void) {
    [NSUserDefaults.standardUserDefaults removePersistentDomainForName:NSProcessInfo.processInfo.processName];
    [NSUserDefaults.standardUserDefaults synchronize];
}

int main(int argc, char **argv) { @autoreleasepool {
    if (argc > 1) return child([@(argv[1]) componentsSeparatedByString:@" "]);
    testRules();
    executable = NSProcessInfo.processInfo.arguments[0];
    atexit(forget);
    for (NSString *kind in @[YTMUWGKindWireGuard, YTMUWGKindHTTP, YTMUWGKindHTTPS, YTMUWGKindSOCKS5]) {
        forget();
        connection = @{@"YTMUWG_TEST_ENABLED": @"1", @"YTMUWG_TEST_KIND": kind, @"YTMUWG_TEST_HOST": @"127.0.0.1",
                       @"YTMUWG_TEST_PORT": @"9", @"YTMUWG_TEST_PROFILE": @"/nonexistent"};
        testLaunches();
    }
    puts("PASS: proxy crash guard counts crashed launches only, for WireGuard and external proxies (simulated UIKit events)");
} return 0; }
