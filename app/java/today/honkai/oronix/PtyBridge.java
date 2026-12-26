package today.honkai.oronix;

public final class PtyBridge {
    static {
        System.loadLibrary("ptybridge");
    }

    static native void setPulsePort(int port);
    public static native int[] spawn(String januxPath, String rootfsPath, String shellPath,
                              String cmd, String[] binds, boolean fakeRoot, String username,
                              int cols, int rows);
    public static native int[] spawnPipe(String januxPath, String rootfsPath, String shellPath,
                                  String cmd, String[] binds, boolean fakeRoot, String username);
    public static native void setWinsize(int masterFd, int cols, int rows);
    public static native int readFd(int masterFd, byte[] buf);
    public static native int writeFd(int masterFd, byte[] buf, int len);
    public static native void closeFd(int fd);
    public static native int recvUnixMsg(int sockFd, byte[] buf, int off, int len,
                                         int[] outFds, int[] outNfds);
    public static native int listenUnixSeqpacket(String socketPath);
    public static native int[] createWakePipe();
    public static native int acceptUnixClient(int listenFd, int cancelReadFd);
    public static native int recvUnixPacket(int clientFd, byte[] buf, int off, int len, int timeoutMs);
    public static native int sendUnixPacketWithFd(int clientFd, byte[] buf, int off, int len,
                                                  int fdToSend, int timeoutMs);
    public static native int sendUnixPacketNoWait(int clientFd, byte[] buf, int off, int len);
    public static native void killGroup(int pid, boolean reap);
    public static native int killInstanceProcesses(String rootfsPath, String runtimeDir);
    public static native int waitPid(int pid);
    public static native int countLiveChildProcesses();
    public static native String getSystemProperty(String key);
    public static native long waitPidDetailed(int pid);

    public static int exitCodeOf(long detailed) {
        return (int) detailed;
    }

    public static boolean wasSignaled(long detailed) {
        return exitCodeOf(detailed) >= 0 && (detailed & (1L << 32)) != 0L;
    }
}
