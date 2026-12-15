package dev.archdroid;

final class PtyBridge {
    static {
        System.loadLibrary("ptybridge");
    }

    static native int[] spawn(String lkernelPath, String rootfsPath, String shellPath, String[] binds, int cols, int rows);
    static native void setWinsize(int masterFd, int cols, int rows);
    static native int readFd(int masterFd, byte[] buf);
    static native int writeFd(int masterFd, byte[] buf, int len);
    static native void closeFd(int fd);
    static native void killGroup(int pid);
}
