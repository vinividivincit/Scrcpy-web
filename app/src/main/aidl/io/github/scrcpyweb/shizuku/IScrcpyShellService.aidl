package io.github.scrcpyweb.shizuku;

interface IScrcpyShellService {
    void destroy() = 16777114;

    int getUid() = 1;
    boolean installServerJar(in byte[] jarBytes) = 2;
    String startScrcpyBridge(
        int maxSize,
        int videoBitRate,
        int maxFps,
        boolean audioEnabled,
        boolean stayAwake,
        boolean powerOffOnClose,
        String extraArgs
    ) = 3;
    void stopScrcpyBridge() = 4;
    boolean isRunning() = 5;
    String getLastLogs() = 6;
}
