package today.honkai.oronix.usb;

import android.os.Binder;
import android.os.IBinder;
import android.os.Parcel;
import android.os.ParcelFileDescriptor;
import android.os.Parcelable;
import android.os.RemoteException;
import java.io.Closeable;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * Compact hand-written Binder/Parcel IPC v1 wire contract shared byte-for-byte
 * between {@code today.honkai.oronix} and {@code today.honkai.oronix.usbbridge}.
 *
 * Security invariants:
 * - Both {@link ServiceStub} and {@link CallbackStub} verify {@code Binder.getCallingUid()}
 *   BEFORE reading a single Parcel byte.
 * - Zero generic {@code Parcelable} gadgets: device metadata uses strictly primitive fields,
 *   sanitized strings, and bounds-checked {@code byte[]}. Only {@code TX_OPEN_DEVICE} passes a
 *   {@link ParcelFileDescriptor} using {@link ParcelFileDescriptor#CREATOR} and
 *   {@link Parcelable#PARCELABLE_WRITE_RETURN_VALUE} with guaranteed close on any exception.
 */
public final class UsbBridgeProtocol {
    public static final String SERVICE_DESCRIPTOR = "today.honkai.oronix.usb.IUsbBridgeService";
    public static final String CALLBACK_DESCRIPTOR = "today.honkai.oronix.usb.IUsbBridgeCallback";
    public static final int PROTOCOL_VERSION = UsbBridgeLogic.PROTOCOL_VERSION;

    /* IUsbBridgeService transactions. */
    public static final int TX_GET_STATUS = IBinder.FIRST_CALL_TRANSACTION;             /* sync */
    public static final int TX_REGISTER_SESSION = IBinder.FIRST_CALL_TRANSACTION + 1;   /* sync */
    public static final int TX_UNREGISTER_SESSION = IBinder.FIRST_CALL_TRANSACTION + 2; /* oneway */
    public static final int TX_LIST_DEVICES = IBinder.FIRST_CALL_TRANSACTION + 3;       /* sync */
    public static final int TX_REQUEST_PERMISSION = IBinder.FIRST_CALL_TRANSACTION + 4; /* sync */
    public static final int TX_OPEN_DEVICE = IBinder.FIRST_CALL_TRANSACTION + 5;        /* sync */

    /* IUsbBridgeCallback transactions. */
    public static final int TX_CB_STATE_CHANGED = IBinder.FIRST_CALL_TRANSACTION;         /* oneway */
    public static final int TX_CB_DEVICES_CHANGED = IBinder.FIRST_CALL_TRANSACTION + 1;   /* oneway */
    public static final int TX_CB_PERMISSION_RESULT = IBinder.FIRST_CALL_TRANSACTION + 2; /* oneway */

    private UsbBridgeProtocol() {}

    public static final class StatusReply {
        public final int protocolVersion;
        public final int statusFlags;

        public StatusReply(int protocolVersion, int statusFlags) {
            this.protocolVersion = protocolVersion;
            this.statusFlags = statusFlags;
        }
    }

    public static final class RegisterReply {
        public final int protocolVersion;
        public final int sessionToken;
        public final int statusFlags;

        public RegisterReply(int protocolVersion, int sessionToken, int statusFlags) {
            this.protocolVersion = protocolVersion;
            this.sessionToken = sessionToken;
            this.statusFlags = statusFlags;
        }
    }

    public static final class ListDevicesReply {
        public final int statusFlags;
        public final List<UsbBridgeLogic.UsbDeviceInfo> devices;

        public ListDevicesReply(int statusFlags, List<UsbBridgeLogic.UsbDeviceInfo> devices) {
            this.statusFlags = statusFlags;
            if (devices == null || devices.isEmpty()) {
                this.devices = Collections.emptyList();
            } else {
                int cap = Math.min(devices.size(), UsbBridgeLogic.MAX_DEVICES);
                this.devices = Collections.unmodifiableList(new ArrayList<>(devices.subList(0, cap)));
            }
        }
    }

    public static final class OpenDeviceReply implements Closeable {
        public final int openResult;
        public final ParcelFileDescriptor pfd;

        public OpenDeviceReply(int openResult, ParcelFileDescriptor pfd) {
            this.openResult = openResult;
            this.pfd = pfd;
        }

        @Override
        public void close() {
            closeQuietly(pfd);
        }
    }

    /* ======================== SERVICE STUB & PROXY ======================== */

    public abstract static class ServiceStub extends Binder {
        protected ServiceStub() {
            attachInterface(null, SERVICE_DESCRIPTOR);
        }

        protected abstract boolean isCallerAuthorized(int callingUid);

        protected abstract int onGetStatus();

        protected abstract RegisterReply onRegisterSession(
            int callingUid, int clientProtocolVersion, IBinder callbackBinder);

        protected abstract void onUnregisterSession(int callingUid, int sessionToken);

        protected abstract ListDevicesReply onListDevices(int callingUid, int sessionToken);

        protected abstract int onRequestPermission(
            int callingUid, int sessionToken, int busNum, int devNum);

        protected abstract OpenDeviceReply onOpenDevice(
            int callingUid, int sessionToken, int busNum, int devNum, int openFlags);

        @Override
        protected boolean onTransact(int code, Parcel data, Parcel reply, int flags) throws RemoteException {
            if (code >= IBinder.FIRST_CALL_TRANSACTION && code <= IBinder.LAST_CALL_TRANSACTION) {
                int callingUid = Binder.getCallingUid();
                /* Enforce peer authorization BEFORE touching a single Parcel byte. */
                if (!isCallerAuthorized(callingUid)) {
                    throw new SecurityException("Unauthorized UsbBridge service caller");
                }
                switch (code) {
                    case TX_GET_STATUS: {
                        data.enforceInterface(SERVICE_DESCRIPTOR);
                        if (reply == null) return true;
                        int statusFlags = onGetStatus();
                        reply.writeNoException();
                        reply.writeInt(PROTOCOL_VERSION);
                        reply.writeInt(statusFlags);
                        return true;
                    }
                    case TX_REGISTER_SESSION: {
                        data.enforceInterface(SERVICE_DESCRIPTOR);
                        int clientVer = data.readInt();
                        IBinder cbBinder = data.readStrongBinder();
                        if (reply == null) return true;
                        RegisterReply res = onRegisterSession(callingUid, clientVer, cbBinder);
                        reply.writeNoException();
                        reply.writeInt(res != null ? res.protocolVersion : PROTOCOL_VERSION);
                        reply.writeInt(res != null ? res.sessionToken : 0);
                        reply.writeInt(res != null ? res.statusFlags : 0);
                        return true;
                    }
                    case TX_UNREGISTER_SESSION: {
                        data.enforceInterface(SERVICE_DESCRIPTOR);
                        int sessionToken = data.readInt();
                        if (sessionToken > 0) {
                            onUnregisterSession(callingUid, sessionToken);
                        }
                        return true;
                    }
                    case TX_LIST_DEVICES: {
                        data.enforceInterface(SERVICE_DESCRIPTOR);
                        int sessionToken = data.readInt();
                        if (reply == null) return true;
                        ListDevicesReply res = (sessionToken > 0)
                            ? onListDevices(callingUid, sessionToken)
                            : new ListDevicesReply(onGetStatus(), Collections.emptyList());
                        int sf = res != null ? res.statusFlags : onGetStatus();
                        List<UsbBridgeLogic.UsbDeviceInfo> devs =
                            (res != null && res.devices != null) ? res.devices : Collections.emptyList();
                        int count = Math.min(devs.size(), UsbBridgeLogic.MAX_DEVICES);
                        reply.writeNoException();
                        reply.writeInt(sf);
                        reply.writeInt(count);
                        for (int i = 0; i < count; i++) {
                            writeDeviceRecord(reply, devs.get(i));
                        }
                        return true;
                    }
                    case TX_REQUEST_PERMISSION: {
                        data.enforceInterface(SERVICE_DESCRIPTOR);
                        int sessionToken = data.readInt();
                        int busNum = data.readInt();
                        int devNum = data.readInt();
                        if (reply == null) return true;
                        int permResult;
                        if (sessionToken <= 0) {
                            permResult = UsbBridgeLogic.PERM_SECURITY_ERROR;
                        } else if (!UsbBridgeLogic.isValidBusDev(busNum, devNum)) {
                            permResult = UsbBridgeLogic.PERM_NO_DEVICE;
                        } else {
                            permResult = onRequestPermission(callingUid, sessionToken, busNum, devNum);
                        }
                        reply.writeNoException();
                        reply.writeInt(permResult);
                        return true;
                    }
                    case TX_OPEN_DEVICE: {
                        data.enforceInterface(SERVICE_DESCRIPTOR);
                        int sessionToken = data.readInt();
                        int busNum = data.readInt();
                        int devNum = data.readInt();
                        int openFlags = data.readInt();
                        if (reply == null) {
                            /* Never open a kernel USB device FD for a bogus oneway call. */
                            return true;
                        }
                        if (sessionToken <= 0) {
                            reply.writeNoException();
                            reply.writeInt(UsbBridgeLogic.OPEN_ERR_SECURITY);
                            reply.writeInt(0);
                            return true;
                        }
                        if (!UsbBridgeLogic.isValidBusDev(busNum, devNum)) {
                            reply.writeNoException();
                            reply.writeInt(UsbBridgeLogic.OPEN_ERR_INVALID_ARGS);
                            reply.writeInt(0);
                            return true;
                        }
                        OpenDeviceReply res = onOpenDevice(
                            callingUid, sessionToken, busNum, devNum, openFlags);
                        int openResult = res != null ? res.openResult : UsbBridgeLogic.OPEN_ERR_OPEN_FAILED;
                        ParcelFileDescriptor pfd = res != null ? res.pfd : null;
                        if (openResult != UsbBridgeLogic.OPEN_OK) {
                            closeQuietly(pfd);
                            pfd = null;
                        } else if (pfd == null) {
                            openResult = UsbBridgeLogic.OPEN_ERR_OPEN_FAILED;
                        }
                        try {
                            reply.writeNoException();
                            reply.writeInt(openResult);
                            if (pfd != null) {
                                reply.writeInt(1);
                                pfd.writeToParcel(reply, Parcelable.PARCELABLE_WRITE_RETURN_VALUE);
                            } else {
                                reply.writeInt(0);
                            }
                        } finally {
                            /* ParcelFileDescriptor.close() is idempotent: guarantees zero FD leak
                               if writeToParcel threw before closing ownership. */
                            closeQuietly(pfd);
                        }
                        return true;
                    }
                    default:
                        return super.onTransact(code, data, reply, flags);
                }
            }
            return super.onTransact(code, data, reply, flags);
        }
    }

    public static final class ServiceProxy {
        private final IBinder remote;

        public ServiceProxy(IBinder remote) {
            this.remote = remote;
        }

        public IBinder asBinder() {
            return remote;
        }

        public StatusReply getStatus() throws RemoteException {
            Parcel data = Parcel.obtain();
            Parcel reply = Parcel.obtain();
            try {
                data.writeInterfaceToken(SERVICE_DESCRIPTOR);
                remote.transact(TX_GET_STATUS, data, reply, 0);
                reply.readException();
                int proto = reply.readInt();
                int statusFlags = reply.readInt();
                return new StatusReply(proto, statusFlags);
            } finally {
                reply.recycle();
                data.recycle();
            }
        }

        public RegisterReply registerSession(IBinder callbackBinder) throws RemoteException {
            Parcel data = Parcel.obtain();
            Parcel reply = Parcel.obtain();
            try {
                data.writeInterfaceToken(SERVICE_DESCRIPTOR);
                data.writeInt(PROTOCOL_VERSION);
                data.writeStrongBinder(callbackBinder);
                remote.transact(TX_REGISTER_SESSION, data, reply, 0);
                reply.readException();
                int proto = reply.readInt();
                int token = reply.readInt();
                int statusFlags = reply.readInt();
                return new RegisterReply(proto, token, statusFlags);
            } finally {
                reply.recycle();
                data.recycle();
            }
        }

        public void unregisterSession(int sessionToken) throws RemoteException {
            Parcel data = Parcel.obtain();
            try {
                data.writeInterfaceToken(SERVICE_DESCRIPTOR);
                data.writeInt(sessionToken);
                remote.transact(TX_UNREGISTER_SESSION, data, null, IBinder.FLAG_ONEWAY);
            } finally {
                data.recycle();
            }
        }

        public ListDevicesReply listDevices(int sessionToken) throws RemoteException {
            Parcel data = Parcel.obtain();
            Parcel reply = Parcel.obtain();
            try {
                data.writeInterfaceToken(SERVICE_DESCRIPTOR);
                data.writeInt(sessionToken);
                remote.transact(TX_LIST_DEVICES, data, reply, 0);
                reply.readException();
                int statusFlags = reply.readInt();
                int count = reply.readInt();
                if (count < 0 || count > UsbBridgeLogic.MAX_DEVICES) {
                    throw new IllegalArgumentException("Invalid device count: " + count);
                }
                List<UsbBridgeLogic.UsbDeviceInfo> devs = new ArrayList<>(count);
                for (int i = 0; i < count; i++) {
                    UsbBridgeLogic.UsbDeviceInfo dev = readDeviceRecord(reply);
                    if (dev != null) {
                        devs.add(dev);
                    }
                }
                return new ListDevicesReply(statusFlags, devs);
            } finally {
                reply.recycle();
                data.recycle();
            }
        }

        public int requestPermission(int sessionToken, int busNum, int devNum) throws RemoteException {
            Parcel data = Parcel.obtain();
            Parcel reply = Parcel.obtain();
            try {
                data.writeInterfaceToken(SERVICE_DESCRIPTOR);
                data.writeInt(sessionToken);
                data.writeInt(busNum);
                data.writeInt(devNum);
                remote.transact(TX_REQUEST_PERMISSION, data, reply, 0);
                reply.readException();
                return reply.readInt();
            } finally {
                reply.recycle();
                data.recycle();
            }
        }

        public OpenDeviceReply openDevice(
                int sessionToken, int busNum, int devNum, int openFlags) throws RemoteException {
            Parcel data = Parcel.obtain();
            Parcel reply = Parcel.obtain();
            try {
                data.writeInterfaceToken(SERVICE_DESCRIPTOR);
                data.writeInt(sessionToken);
                data.writeInt(busNum);
                data.writeInt(devNum);
                data.writeInt(openFlags);
                remote.transact(TX_OPEN_DEVICE, data, reply, 0);
                reply.readException();
                int openResult = reply.readInt();
                int hasFd = reply.readInt();
                ParcelFileDescriptor pfd = null;
                if (hasFd != 0) {
                    pfd = ParcelFileDescriptor.CREATOR.createFromParcel(reply);
                }
                if (openResult != UsbBridgeLogic.OPEN_OK) {
                    closeQuietly(pfd);
                    return new OpenDeviceReply(openResult, null);
                }
                if (pfd == null) {
                    return new OpenDeviceReply(UsbBridgeLogic.OPEN_ERR_OPEN_FAILED, null);
                }
                return new OpenDeviceReply(UsbBridgeLogic.OPEN_OK, pfd);
            } finally {
                reply.recycle();
                data.recycle();
            }
        }
    }

    /* ======================== CALLBACK STUB & PROXY ======================== */

    public abstract static class CallbackStub extends Binder {
        protected CallbackStub() {
            attachInterface(null, CALLBACK_DESCRIPTOR);
        }

        protected abstract boolean isCallerAuthorized(int callingUid);

        protected abstract void onStateChanged(int sessionToken, int statusFlags);

        protected abstract void onDevicesChanged(int sessionToken, int statusFlags, int reasonCode);

        protected abstract void onPermissionResult(
            int sessionToken, int busNum, int devNum, boolean granted);

        @Override
        protected boolean onTransact(int code, Parcel data, Parcel reply, int flags) throws RemoteException {
            if (code >= IBinder.FIRST_CALL_TRANSACTION && code <= IBinder.LAST_CALL_TRANSACTION) {
                int callingUid = Binder.getCallingUid();
                /* Enforce peer authorization BEFORE touching a single Parcel byte. */
                if (!isCallerAuthorized(callingUid)) {
                    throw new SecurityException("Unauthorized UsbBridge callback caller");
                }
                switch (code) {
                    case TX_CB_STATE_CHANGED: {
                        data.enforceInterface(CALLBACK_DESCRIPTOR);
                        int sessionToken = data.readInt();
                        int statusFlags = data.readInt();
                        if (sessionToken > 0) {
                            onStateChanged(sessionToken, statusFlags);
                        }
                        return true;
                    }
                    case TX_CB_DEVICES_CHANGED: {
                        data.enforceInterface(CALLBACK_DESCRIPTOR);
                        int sessionToken = data.readInt();
                        int statusFlags = data.readInt();
                        int reasonCode = data.readInt();
                        if (sessionToken > 0) {
                            onDevicesChanged(sessionToken, statusFlags, reasonCode);
                        }
                        return true;
                    }
                    case TX_CB_PERMISSION_RESULT: {
                        data.enforceInterface(CALLBACK_DESCRIPTOR);
                        int sessionToken = data.readInt();
                        int busNum = data.readInt();
                        int devNum = data.readInt();
                        int grantedInt = data.readInt();
                        if (sessionToken > 0 && UsbBridgeLogic.isValidBusDev(busNum, devNum)) {
                            onPermissionResult(sessionToken, busNum, devNum, grantedInt != 0);
                        }
                        return true;
                    }
                    default:
                        return super.onTransact(code, data, reply, flags);
                }
            }
            return super.onTransact(code, data, reply, flags);
        }
    }

    public static final class CallbackProxy {
        private final IBinder remote;

        public CallbackProxy(IBinder remote) {
            this.remote = remote;
        }

        public IBinder asBinder() {
            return remote;
        }

        public void sendStateChanged(int sessionToken, int statusFlags) throws RemoteException {
            Parcel data = Parcel.obtain();
            try {
                data.writeInterfaceToken(CALLBACK_DESCRIPTOR);
                data.writeInt(sessionToken);
                data.writeInt(statusFlags);
                remote.transact(TX_CB_STATE_CHANGED, data, null, IBinder.FLAG_ONEWAY);
            } finally {
                data.recycle();
            }
        }

        public void sendDevicesChanged(
                int sessionToken, int statusFlags, int reasonCode) throws RemoteException {
            Parcel data = Parcel.obtain();
            try {
                data.writeInterfaceToken(CALLBACK_DESCRIPTOR);
                data.writeInt(sessionToken);
                data.writeInt(statusFlags);
                data.writeInt(reasonCode);
                remote.transact(TX_CB_DEVICES_CHANGED, data, null, IBinder.FLAG_ONEWAY);
            } finally {
                data.recycle();
            }
        }

        public void sendPermissionResult(
                int sessionToken, int busNum, int devNum, boolean granted) throws RemoteException {
            Parcel data = Parcel.obtain();
            try {
                data.writeInterfaceToken(CALLBACK_DESCRIPTOR);
                data.writeInt(sessionToken);
                data.writeInt(busNum);
                data.writeInt(devNum);
                data.writeInt(granted ? 1 : 0);
                remote.transact(TX_CB_PERMISSION_RESULT, data, null, IBinder.FLAG_ONEWAY);
            } finally {
                data.recycle();
            }
        }
    }

    /* ======================== RECORD SERIALIZATION ======================== */

    private static void writeDeviceRecord(Parcel out, UsbBridgeLogic.UsbDeviceInfo dev) {
        out.writeInt(dev.busNum);
        out.writeInt(dev.devNum);
        out.writeInt(dev.vendorId);
        out.writeInt(dev.productId);
        out.writeInt(dev.deviceClass);
        out.writeInt(dev.deviceSubclass);
        out.writeInt(dev.deviceProtocol);
        out.writeInt(dev.interfaceCount);
        out.writeInt(dev.hasPermission ? 1 : 0);
        out.writeString(dev.manufacturer);
        out.writeString(dev.product);
        out.writeString(dev.serial);
        byte[] raw = dev.rawDescriptorsCopy();
        int rawLen = Math.min(raw.length, UsbBridgeLogic.MAX_RAW_DESC_BYTES);
        out.writeInt(rawLen);
        if (rawLen > 0) {
            if (rawLen == raw.length) {
                out.writeByteArray(raw);
            } else {
                byte[] trimmed = new byte[rawLen];
                System.arraycopy(raw, 0, trimmed, 0, rawLen);
                out.writeByteArray(trimmed);
            }
        }
    }

    private static UsbBridgeLogic.UsbDeviceInfo readDeviceRecord(Parcel in) {
        int busNum = in.readInt();
        int devNum = in.readInt();
        int vendorId = in.readInt();
        int productId = in.readInt();
        int deviceClass = in.readInt();
        int deviceSubclass = in.readInt();
        int deviceProtocol = in.readInt();
        int interfaceCount = in.readInt();
        boolean hasPermission = in.readInt() != 0;
        String manufacturer = in.readString();
        String product = in.readString();
        String serial = in.readString();
        int rawLen = in.readInt();
        if (rawLen < 0 || rawLen > UsbBridgeLogic.MAX_RAW_DESC_BYTES) {
            throw new IllegalArgumentException("Invalid raw descriptor length: " + rawLen);
        }
        byte[] raw = null;
        if (rawLen > 0) {
            raw = new byte[rawLen];
            in.readByteArray(raw);
        }
        if (!UsbBridgeLogic.isValidBusDev(busNum, devNum)) {
            return null;
        }
        return new UsbBridgeLogic.UsbDeviceInfo(
            busNum, devNum, vendorId, productId, deviceClass, deviceSubclass,
            deviceProtocol, interfaceCount, hasPermission, manufacturer, product, serial, raw);
    }

    public static void closeQuietly(ParcelFileDescriptor pfd) {
        if (pfd != null) {
            try {
                pfd.close();
            } catch (Throwable ignored) {}
        }
    }
}
