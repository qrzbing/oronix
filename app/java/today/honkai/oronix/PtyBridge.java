package today.honkai.oronix;

final class PtyBridge {
    static {
        System.loadLibrary("ptybridge");
    }

    static native void setPulsePort(int port);
    static native int[] spawn(String lkernelPath, String rootfsPath, String shellPath,
                              String cmd, String[] binds, boolean fakeRoot, String username,
                              int cols, int rows);
    static native int[] spawnPipe(String lkernelPath, String rootfsPath, String shellPath,
                                  String cmd, String[] binds, boolean fakeRoot, String username);
    static native void setWinsize(int masterFd, int cols, int rows);
    static native int readFd(int masterFd, byte[] buf);
    static native int writeFd(int masterFd, byte[] buf, int len);
    static native void closeFd(int fd);
    static native void killGroup(int pid, boolean reap);
    static native int killInstanceProcesses(String rootfsPath, String runtimeDir);
    static native int waitPid(int pid);
}
