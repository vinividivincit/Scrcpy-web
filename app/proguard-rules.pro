# Keep Shizuku UserService and its constructors
-keep class io.github.scrcpyweb.shizuku.ScrcpyShellService {
    public <init>();
    public <init>(android.content.Context);
}
-keep class * extends io.github.scrcpyweb.shizuku.IScrcpyShellService$Stub { *; }
