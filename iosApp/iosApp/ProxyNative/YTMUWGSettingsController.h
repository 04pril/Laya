#import <UIKit/UIKit.h>

// Settings, profile import and diagnostics for the app-local WireGuard tunnel.
// Opened from YTMusicUltimate settings when the tweak is built with WIREGUARD=1.
@interface YTMUWGSettingsController : UITableViewController <UIDocumentPickerDelegate, NSURLSessionDelegate>
/// scheme, host, port, username, password ("" when the link has none), or nil when the address is invalid.
@property (nonatomic, copy, nullable) NSArray<NSString *> * _Nullable (^parseServerAddress)(NSString * _Nonnull address);
/// Saves an external proxy server; an empty password keeps the stored one for the same login. Nil when saved, else why not.
+ (nullable NSString *)saveProxyKind:(nonnull NSString *)kind host:(nonnull NSString *)host port:(nonnull NSString *)port
                            username:(nonnull NSString *)username password:(nullable NSString *)password;
@property (nonatomic, copy, nullable) NSNumber *requestedCatalogOnly;
@property (nonatomic) BOOL openDiagnostics;
@property (nonatomic, copy, nullable) void (^didEnableListsOnly)(void);
@end
