package com.literdp.rdp;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileNotFoundException;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * MS-RDPEFS / RDPDR drive redirection: exposes local folders (e.g. the USB
 * stick plugged into the TV box) as redirected drives inside the remote
 * Windows RDP session. Pure Java, JVM-testable.
 *
 * The remote Windows side talks the RDPDR device protocol (IRPs) to us;
 * we implement the file-system IRPs directly on java.io.File/RandomAccessFile.
 */
public final class RdpDr {
    public interface Sender {
        void send(byte[] data);
    }

    // ---- RDPDR header / packet ids ----
    private static final int CTYP_CORE = 0x4472; // "rD"
    private static final int PAKID_SERVER_ANNOUNCE = 0x496E;
    private static final int PAKID_CLIENTID_CONFIRM = 0x4343;
    private static final int PAKID_CLIENT_NAME = 0x434E;
    private static final int PAKID_DEVICELIST_ANNOUNCE = 0x4441;
    private static final int PAKID_DEVICELIST_REMOVE = 0x444D;
    private static final int PAKID_DEVICE_REPLY = 0x6472;
    private static final int PAKID_DEVICE_IOREQUEST = 0x4952;
    private static final int PAKID_DEVICE_IOCOMPLETION = 0x4943;
    private static final int PAKID_SERVER_CAPABILITY = 0x5350;
    private static final int PAKID_CLIENT_CAPABILITY = 0x4350;
    private static final int PAKID_USER_LOGGEDON = 0x554C;

    private static final int DTYP_FILESYSTEM = 0x00000008;

    // ---- IRP major / minor ----
    private static final int IRP_MJ_CREATE = 0x00;
    private static final int IRP_MJ_CLOSE = 0x02;
    private static final int IRP_MJ_READ = 0x03;
    private static final int IRP_MJ_WRITE = 0x04;
    private static final int IRP_MJ_QUERY_INFORMATION = 0x05;
    private static final int IRP_MJ_SET_INFORMATION = 0x06;
    private static final int IRP_MJ_FLUSH_BUFFERS = 0x09;
    private static final int IRP_MJ_QUERY_VOLUME_INFORMATION = 0x0A;
    private static final int IRP_MJ_DIRECTORY_CONTROL = 0x0C;
    private static final int IRP_MJ_DEVICE_CONTROL = 0x0E;
    private static final int IRP_MJ_LOCK_CONTROL = 0x11;
    private static final int IRP_MN_QUERY_DIRECTORY = 0x01;

    // ---- NTSTATUS ----
    private static final int STATUS_SUCCESS = 0x00000000;
    private static final int STATUS_NO_MORE_FILES = 0x80000006;
    private static final int STATUS_UNSUCCESSFUL = 0xC0000001;
    private static final int STATUS_INVALID_HANDLE = 0xC0000008;
    private static final int STATUS_INVALID_PARAMETER = 0xC000000D;
    private static final int STATUS_NO_SUCH_DEVICE = 0xC000000E;
    private static final int STATUS_ACCESS_DENIED = 0xC0000022;
    private static final int STATUS_OBJECT_NAME_NOT_FOUND = 0xC0000034;
    private static final int STATUS_OBJECT_NAME_COLLISION = 0xC0000035;
    private static final int STATUS_OBJECT_PATH_NOT_FOUND = 0xC000003A;
    private static final int STATUS_OBJECT_PATH_SYNTAX_BAD = 0xC000003B;
    private static final int STATUS_DISK_FULL = 0xC000007F;
    private static final int STATUS_FILE_IS_A_DIRECTORY = 0xC00000BA;
    private static final int STATUS_NOT_SUPPORTED = 0xC00000BB;
    private static final int STATUS_DIRECTORY_NOT_EMPTY = 0xC0000101;
    private static final int STATUS_NOT_A_DIRECTORY = 0xC0000103;
    private static final int STATUS_TOO_MANY_OPENED_FILES = 0xC000011F;

    // ---- create disposition ----
    private static final int FILE_SUPERSEDE = 0;
    private static final int FILE_OPEN = 1;
    private static final int FILE_CREATE = 2;
    private static final int FILE_OPEN_IF = 3;
    private static final int FILE_OVERWRITE = 4;
    private static final int FILE_OVERWRITE_IF = 5;

    // ---- create options ----
    private static final int FILE_DIRECTORY_FILE = 0x00000001;
    private static final int FILE_NON_DIRECTORY_FILE = 0x00000040;
    private static final int FILE_DELETE_ON_CLOSE = 0x00001000;

    // ---- desired access ----
    private static final int GENERIC_ALL = 0x10000000;
    private static final int GENERIC_WRITE = 0x40000000;
    private static final int FILE_WRITE_DATA = 0x00000002;
    private static final int FILE_APPEND_DATA = 0x00000004;

    // ---- file attributes ----
    private static final int FILE_ATTRIBUTE_READONLY = 0x00000001;
    private static final int FILE_ATTRIBUTE_HIDDEN = 0x00000002;
    private static final int FILE_ATTRIBUTE_DIRECTORY = 0x00000010;
    private static final int FILE_ATTRIBUTE_ARCHIVE = 0x00000020;

    // ---- FS information classes ----
    private static final int FileDirectoryInformation = 1;
    private static final int FileFullDirectoryInformation = 2;
    private static final int FileBothDirectoryInformation = 3;
    private static final int FileBasicInformation = 4;
    private static final int FileStandardInformation = 5;
    private static final int FileRenameInformation = 10;
    private static final int FileNamesInformation = 12;
    private static final int FileDispositionInformation = 13;
    private static final int FileAllocationInformation = 19;
    private static final int FileEndOfFileInformation = 20;
    private static final int FileAttributeTagInformation = 35;

    private static final int FileFsVolumeInformation = 1;
    private static final int FileFsSizeInformation = 3;
    private static final int FileFsDeviceInformation = 4;
    private static final int FileFsAttributeInformation = 5;
    private static final int FileFsFullSizeInformation = 7;

    private static final int MAX_OPEN_FILES = 512;
    private static final int READ_CHUNK_MAX = 16384;

    private static final class Device {
        int id;
        String name;
        String rootPath;
        File root;
        boolean checkMount;
        volatile boolean removed;
    }

    private static final class Entry {
        File file;
        String name;
    }

    private static final class Handle {
        int id;
        int deviceId;
        File file;
        boolean isDir;
        RandomAccessFile raf;
        boolean writable;
        boolean deletePending;
        boolean deleteOnClose;
        List<Entry> entries;
        int entryIndex;
    }

    private final Sender sender;
    private final Device[] devices;
    private final Map<Integer, Handle> handles = new HashMap<Integer, Handle>();
    private int nextFileId = 1;

    private int dbgOther;
    private int dbgIrpErrors;
    private volatile boolean closed;
    private Thread monitorThread;
    private boolean haveServerCaps;
    private boolean haveClientId;
    private boolean devicesAnnounced;
    private String clientName = "androidRDP";

    public RdpDr(String[] names, String[] paths, Sender sender) {
        this.sender = sender;
        int n = paths == null ? 0 : paths.length;
        List<Device> list = new ArrayList<Device>();
        for (int i = 0; i < n; i++) {
            if (paths[i] == null || paths[i].trim().isEmpty()) continue;
            File f = new File(paths[i]);
            if (!f.isDirectory()) continue;
            Device d = new Device();
            d.id = list.size() + 1;
            String nm = (names != null && i < names.length && names[i] != null) ? names[i] : "USB";
            d.name = sanitizeDosName(nm);
            try {
                d.root = f.getCanonicalFile();
            } catch (IOException e) {
                d.root = f.getAbsoluteFile();
            }
            d.rootPath = d.root.getPath();
            d.checkMount = isPathMounted(d.rootPath);
            list.add(d);
        }
        devices = list.toArray(new Device[0]);
    }

    private static String sanitizeDosName(String s) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < s.length() && sb.length() < 15; i++) {
            char c = s.charAt(i);
            if (c > 0x20 && c < 0x7F && c != ':' && c != '<' && c != '>' && c != '"'
                    && c != '/' && c != '\\' && c != '|') {
                sb.append(c);
            }
        }
        return sb.length() == 0 ? "androidRDP" : sb.toString();
    }

    public boolean hasDevices() {
        return devices.length > 0;
    }

    public String describe() {
        StringBuilder sb = new StringBuilder();
        for (Device d : devices) {
            if (sb.length() > 0) sb.append(", ");
            sb.append(d.name).append("=").append(d.rootPath);
        }
        return sb.toString();
    }

    public void setClientName(String n) {
        if (n != null && !n.isEmpty()) clientName = n;
    }

    /** 启动 U 盘拔出监测线程: 拔出后主动通知 Windows 移除磁盘图标并关闭本地句柄。 */
    public synchronized void startMonitor() {
        if (monitorThread != null || closed || devices.length == 0) return;
        monitorThread = new Thread(new Runnable() {
            public void run() {
                while (!closed) {
                    try {
                        Thread.sleep(800);
                    } catch (InterruptedException e) {
                        break;
                    }
                    try {
                        checkDevices();
                    } catch (Throwable t) {
                        RdpClient.logW("RDPDR 设备监测异常: " + t);
                    }
                }
            }
        }, "rdpdr-usb-monitor");
        monitorThread.setDaemon(true);
        monitorThread.start();
    }

    /** 关闭监测线程与全部打开的文件句柄 (断开/切换连接时调用)。 */
    public synchronized void close() {
        closed = true;
        Thread t = monitorThread;
        monitorThread = null;
        if (t != null) t.interrupt();
        closeAllHandles();
    }

    private synchronized void checkDevices() {
        for (Device d : devices) {
            if (d.removed) continue;
            if (!devicePresent(d)) removeDevice(d);
        }
    }

    private void removeDevice(Device d) {
        if (d.removed) return;
        d.removed = true;
        closeHandlesForDevice(d.id);
        RdpClient.log("RDPDR 检测到 U 盘已拔出: " + d.name + " (" + d.rootPath + ")");
        if (devicesAnnounced) {
            Stream r = core(PAKID_DEVICELIST_REMOVE);
            r.w32(1);
            r.w32(d.id);
            send(r);
            RdpClient.log("RDPDR 已通知远程 Windows 移除磁盘图标: " + d.name + " deviceId=" + d.id);
        }
    }

    private void closeHandlesForDevice(int deviceId) {
        java.util.Iterator<Map.Entry<Integer, Handle>> it = handles.entrySet().iterator();
        while (it.hasNext()) {
            Handle h = it.next().getValue();
            if (h != null && h.deviceId == deviceId) {
                closeRaf(h);
                it.remove();
            }
        }
    }

    private static boolean devicePresent(Device d) {
        File r = d.root;
        if (r == null || !r.exists() || !r.isDirectory()) return false;
        if (d.checkMount && !isPathMounted(d.rootPath)) return false;
        return true;
    }

    /** 读取 /proc/mounts 判断路径是否仍是有效挂载点 (Android 拔出 U 盘后挂载项会消失)。 */
    private static boolean isPathMounted(String path) {
        if (path == null || path.isEmpty()) return false;
        java.io.BufferedReader br = null;
        try {
            br = new java.io.BufferedReader(new java.io.FileReader("/proc/mounts"));
            String line;
            while ((line = br.readLine()) != null) {
                String[] p = line.split("\\s+");
                if (p.length < 2) continue;
                String mp = p[1];
                if (mp.equals(path) || unescapeMount(mp).equals(path)) return true;
            }
        } catch (Throwable t) {
            // 桌面 JVM 测试或无法读取 /proc/mounts 时, 退化为文件存在性判断
            return true;
        } finally {
            if (br != null) {
                try { br.close(); } catch (Throwable ignored) {}
            }
        }
        return false;
    }

    private static String unescapeMount(String s) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '\\' && i + 3 < s.length()) {
                try {
                    int v = Integer.parseInt(s.substring(i + 1, i + 4), 8);
                    sb.append((char) v);
                    i += 3;
                    continue;
                } catch (Throwable ignored) {
                }
            }
            sb.append(c);
        }
        return sb.toString();
    }

    // ================= packet entry =================
    public synchronized void onPacket(byte[] data) {
        if (data == null || data.length < 4) return;
        try {
            int component = Stream.u16(data, 0);
            int pakid = Stream.u16(data, 2);
            if (component != CTYP_CORE) {
                if (dbgOther < 4) {
                    dbgOther++;
                    log("RDPDR 丢弃非 core 包: len=" + data.length + " comp=0x" + Integer.toHexString(component));
                }
                return;
            }
            Stream s = new Stream(data, data.length);
            s.pos = 4;
            switch (pakid) {
                case PAKID_SERVER_ANNOUNCE:
                    onServerAnnounce(s);
                    break;
                case PAKID_SERVER_CAPABILITY:
                    haveServerCaps = true;
                    sendCapabilityResponse();
                    maybeAnnounceDevices();
                    break;
                case PAKID_CLIENTID_CONFIRM:
                    haveClientId = true;
                    maybeAnnounceDevices();
                    break;
                case PAKID_USER_LOGGEDON:
                    if (!devicesAnnounced) {
                        devicesAnnounced = true;
                        sendDeviceAnnounce();
                    }
                    break;
                case PAKID_DEVICE_REPLY: {
                    if (s.remaining() >= 8) {
                        int deviceId = s.u32();
                        int status = s.u32();
                        log("RDPDR 设备回应 deviceId=" + deviceId + " status=0x"
                                + Integer.toHexString(status));
                    }
                    break;
                }
                case PAKID_DEVICE_IOREQUEST:
                    onIrp(s);
                    break;
                default:
                    if (dbgOther < 4) {
                        dbgOther++;
                        log("RDPDR 未知 pakid=0x" + Integer.toHexString(pakid) + " len=" + data.length);
                    }
                    break;
            }
        } catch (Throwable t) {
            RdpClient.logW("RDPDR 处理异常: " + t);
        }
    }

    private void onServerAnnounce(Stream s) {
        int major = s.remaining() >= 2 ? s.u16() : 1;
        int minor = s.remaining() >= 2 ? s.u16() : 5;
        int clientId = s.remaining() >= 4 ? s.u32() : 0;
        if (minor < 0x000C || clientId == 0) {
            clientId = 0x815ED39D;
        }
        RdpClient.log("RDPDR 服务器宣告 version=" + major + "." + minor + " devices=[" + describe() + "]");
        haveServerCaps = false;
        haveClientId = false;
        devicesAnnounced = false;
        closeAllHandles();

        // 回复协商版本: 与 FreeRDP 一致取 min(客户端支持 1.13, 服务端宣告版本)，
        // 不能固定回 1.5，否则 Windows 10/11(1.13) 会忽略并不断重发 Server Announce。
        int replyMajor = Math.min(1, major);
        int replyMinor = Math.min(0x000D, minor);
        if (replyMinor < 0) replyMinor = 5;

        Stream r = core(PAKID_CLIENTID_CONFIRM);
        r.w16(replyMajor);
        r.w16(replyMinor);
        r.w32(clientId);
        send(r);

        // DR_CORE_CLIENT_NAME_REQ
        byte[] nameBytes = utf16(clientName, true);
        Stream n = core(PAKID_CLIENT_NAME);
        n.w32(1); // UnicodeFlag
        n.w32(0); // CodePage
        n.w32(nameBytes.length);
        n.writeBytes(nameBytes);
        send(n);
    }

    private void sendCapabilityResponse() {
        Stream c = core(PAKID_CLIENT_CAPABILITY);
        c.w16(2); // numCapabilities: general + drive
        c.w16(0); // pad
        // GENERAL_CAPS_SET (version 1, 40 bytes)
        c.w16(0x0001);
        c.w16(40);
        c.w32(1);
        c.w32(0);          // osType
        c.w32(0);          // osVersion
        c.w16(1);          // protocolMajorVersion
        c.w16(5);          // protocolMinorVersion
        c.w32(0x0000FFFF); // ioCode1: all file IRPs
        c.w32(0);          // ioCode2
        c.w32(0x00000003); // extendedPDU: DEVICE_REMOVE_PDUS | CLIENT_DISPLAY_NAME_PDU
        c.w32(0);          // extraFlags1
        c.w32(0);          // extraFlags2
        // DRIVE_CAPS_SET (version 2, 8 bytes header only)
        c.w16(0x0004);
        c.w16(8);
        c.w32(2);
        send(c);
    }

    private void maybeAnnounceDevices() {
        if (haveServerCaps && haveClientId && !devicesAnnounced && activeDeviceCount() > 0) {
            devicesAnnounced = true;
            sendDeviceAnnounce();
        }
    }

    private int activeDeviceCount() {
        int n = 0;
        for (Device d : devices) if (!d.removed) n++;
        return n;
    }

    private void sendDeviceAnnounce() {
        int count = activeDeviceCount();
        if (count == 0) return;
        Stream s = core(PAKID_DEVICELIST_ANNOUNCE);
        s.w32(count);
        for (Device d : devices) {
            if (d.removed) continue;
            s.w32(DTYP_FILESYSTEM);
            s.w32(d.id);
            byte[] pref = new byte[8];
            byte[] nb = d.name.getBytes(java.nio.charset.StandardCharsets.ISO_8859_1);
            System.arraycopy(nb, 0, pref, 0, Math.min(8, nb.length));
            s.writeBytes(pref);
            byte[] data = (d.name + "\0").getBytes(java.nio.charset.StandardCharsets.ISO_8859_1);
            s.w32(data.length);
            s.writeBytes(data);
        }
        send(s);
        RdpClient.log("RDPDR 已向远程宣告磁盘: " + describe());
    }

    // ================= IRP dispatch =================
    private void onIrp(Stream s) {
        if (s.remaining() < 20) return;
        int deviceId = s.u32();
        int fileId = s.u32();
        int completionId = s.u32();
        int major = s.u32();
        int minor = s.u32();

        Device dev = deviceById(deviceId);
        if (dev != null && !dev.removed && !devicePresent(dev)) {
            removeDevice(dev);
        }
        if (dev == null || dev.removed) {
            if (dbgIrpErrors < 20) {
                dbgIrpErrors++;
                log("RDPDR 设备已移除或不存在, 拒绝 IRP: deviceId=" + deviceId
                        + " major=0x" + Integer.toHexString(major) + " completionId=" + completionId);
            }
            sendCompletion(deviceId, completionId, STATUS_NO_SUCH_DEVICE, new byte[0]);
            return;
        }
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        int status;
        try {
            switch (major) {
                case IRP_MJ_CREATE:
                    status = irpCreate(dev, s, out);
                    break;
                case IRP_MJ_CLOSE:
                    status = irpClose(dev, fileId, out);
                    break;
                case IRP_MJ_READ:
                    status = irpRead(dev, fileId, s, out);
                    break;
                case IRP_MJ_WRITE:
                    status = irpWrite(dev, fileId, s, out);
                    break;
                case IRP_MJ_QUERY_INFORMATION:
                    status = irpQueryInformation(dev, fileId, s, out);
                    break;
                case IRP_MJ_SET_INFORMATION:
                    status = irpSetInformation(dev, fileId, s, out);
                    break;
                case IRP_MJ_QUERY_VOLUME_INFORMATION:
                    status = irpQueryVolume(dev, s, out);
                    break;
                case IRP_MJ_DIRECTORY_CONTROL:
                    if (minor == IRP_MN_QUERY_DIRECTORY) {
                        status = irpQueryDirectory(dev, fileId, s, out);
                    } else {
                        out.reset();
                        w32(out, 0);
                        w8(out, 0);
                        status = STATUS_NOT_SUPPORTED;
                    }
                    break;
                case IRP_MJ_FLUSH_BUFFERS:
                    out.reset();
                    status = irpFlush(dev, fileId);
                    break;
                case IRP_MJ_DEVICE_CONTROL:
                case IRP_MJ_LOCK_CONTROL:
                    w32(out, 0);
                    status = STATUS_SUCCESS;
                    break;
                default:
                    status = STATUS_NOT_SUPPORTED;
                    break;
            }
        } catch (Throwable t) {
            RdpClient.logW("RDPDR IRP major=0x" + Integer.toHexString(major) + " 异常: " + t);
            out.reset();
            status = mapException(t);
        }
        if (status != STATUS_SUCCESS && status != STATUS_NO_MORE_FILES && dbgIrpErrors < 30) {
            dbgIrpErrors++;
            log("RDPDR IRP 失败 major=0x" + Integer.toHexString(major) + " minor=0x"
                    + Integer.toHexString(minor) + " fileId=" + fileId + " status=0x"
                    + Integer.toHexString(status));
        }
        sendCompletion(deviceId, completionId, status, out.toByteArray());
    }

    private void sendCompletion(int deviceId, int completionId, int status, byte[] payload) {
        Stream s = new Stream(20 + (payload == null ? 0 : payload.length));
        s.w16(CTYP_CORE);
        s.w16(PAKID_DEVICE_IOCOMPLETION);
        s.w32(deviceId);
        s.w32(completionId);
        s.w32(status);
        if (payload != null && payload.length > 0) s.writeBytes(payload);
        send(s);
    }

    // ================= IRP: CREATE =================
    private int irpCreate(Device dev, Stream s, ByteArrayOutputStream out) throws IOException {
        if (s.remaining() < 32) return STATUS_INVALID_PARAMETER;
        if (!devicePresent(dev)) return failCreate(out, STATUS_NO_SUCH_DEVICE);
        int desiredAccess = s.u32();
        u64(s); // AllocationSize (不预分配: 与 FreeRDP 一致, 由后续 WRITE / EndOfFile 决定)
        s.u32(); // FileAttributes
        s.u32(); // SharedAccess
        int disposition = s.u32();
        int options = s.u32();
        int pathLen = s.u32();
        if (pathLen < 0 || s.remaining() < pathLen) return STATUS_INVALID_PARAMETER;
        String rel = readUtf16(s, pathLen).replace('\\', '/').trim();
        File file = resolve(dev, rel);
        if (file == null) return failCreate(out, STATUS_OBJECT_PATH_SYNTAX_BAD);

        if (handles.size() >= MAX_OPEN_FILES) return failCreate(out, STATUS_TOO_MANY_OPENED_FILES);

        boolean exists = file.exists();
        boolean wantDir = (options & FILE_DIRECTORY_FILE) != 0;
        boolean noDir = (options & FILE_NON_DIRECTORY_FILE) != 0;
        boolean needWrite = (desiredAccess & (GENERIC_WRITE | GENERIC_ALL | FILE_WRITE_DATA
                | FILE_APPEND_DATA)) != 0;

        Handle h = new Handle();
        h.deviceId = dev.id;
        h.file = file;
        h.deleteOnClose = (options & FILE_DELETE_ON_CLOSE) != 0;
        boolean createdNew = false;
        boolean overwritten = false;

        if (exists && file.isDirectory()) {
            if (noDir) return failCreate(out, STATUS_FILE_IS_A_DIRECTORY);
            if (disposition == FILE_CREATE) return failCreate(out, STATUS_OBJECT_NAME_COLLISION);
            h.isDir = true;
        } else if (!exists && wantDir) {
            if (disposition == FILE_OPEN || disposition == FILE_OVERWRITE)
                return failCreate(out, STATUS_OBJECT_NAME_NOT_FOUND);
            File parent = file.getParentFile();
            if (parent != null && !parent.isDirectory())
                return failCreate(out, STATUS_OBJECT_PATH_NOT_FOUND);
            if (!file.mkdir() && !file.isDirectory())
                return failCreate(out, STATUS_ACCESS_DENIED);
            h.isDir = true;
            createdNew = true;
        } else if (exists) {
            // existing regular file
            if (wantDir) return failCreate(out, STATUS_NOT_A_DIRECTORY);
            if (disposition == FILE_CREATE) return failCreate(out, STATUS_OBJECT_NAME_COLLISION);
            h.writable = needWrite;
            try {
                if (disposition == FILE_OPEN || disposition == FILE_OPEN_IF) {
                    h.raf = new RandomAccessFile(file, needWrite ? "rw" : "r");
                } else {
                    h.raf = new RandomAccessFile(file, "rw");
                    h.raf.setLength(0);
                    overwritten = true;
                }
            } catch (FileNotFoundException e) {
                return failCreate(out, STATUS_ACCESS_DENIED);
            }
        } else {
            // new regular file
            if (wantDir) return failCreate(out, STATUS_NOT_A_DIRECTORY);
            if (disposition == FILE_OPEN || disposition == FILE_OVERWRITE)
                return failCreate(out, STATUS_OBJECT_NAME_NOT_FOUND);
            File parent = file.getParentFile();
            if (parent != null && !parent.isDirectory())
                return failCreate(out, STATUS_OBJECT_PATH_NOT_FOUND);
            h.writable = true;
            try {
                h.raf = new RandomAccessFile(file, "rw");
                createdNew = true;
            } catch (FileNotFoundException e) {
                return failCreate(out, STATUS_ACCESS_DENIED);
            }
        }

        h.id = nextFileId++;
        if (nextFileId <= 0) nextFileId = 1;
        handles.put(h.id, h);

        int information;
        if (createdNew) {
            information = 2; // FILE_CREATED
        } else if (overwritten) {
            information = disposition == FILE_SUPERSEDE ? 0 : 3; // FILE_SUPERSEDED / FILE_OVERWRITTEN
        } else {
            information = 1; // FILE_OPENED
        }
        w32(out, h.id);
        w8(out, information);
        return STATUS_SUCCESS;
    }

    private static int failCreate(ByteArrayOutputStream out, int status) {
        out.reset();
        w32(out, 0);
        w8(out, 0);
        return status;
    }

    // ================= IRP: CLOSE / READ / WRITE / FLUSH =================
    private int irpClose(Device dev, int fileId, ByteArrayOutputStream out) {
        Handle h = handles.remove(fileId);
        int status = STATUS_SUCCESS;
        if (h == null) {
            status = STATUS_UNSUCCESSFUL;
        } else {
            closeRaf(h);
            if (h.deletePending || h.deleteOnClose) {
                if (h.isDir) {
                    if (sameFile(h.file, dev.root)) {
                        // never delete the shared root folder
                    } else if (!deleteRecursive(h.file)) {
                        status = STATUS_ACCESS_DENIED;
                    }
                } else if (h.file.exists() && !h.file.delete()) {
                    status = STATUS_ACCESS_DENIED;
                }
            }
        }
        out.reset();
        w32(out, 0);
        return status;
    }

    private int irpRead(Device dev, int fileId, Stream s, ByteArrayOutputStream out) {
        if (s.remaining() < 12) return STATUS_INVALID_PARAMETER;
        int length = s.u32();
        long offset = u64(s);
        Handle h = handles.get(fileId);
        out.reset();
        if (h == null) {
            w32(out, 0);
            return STATUS_UNSUCCESSFUL;
        }
        if (h.raf == null) {
            w32(out, 0);
            return STATUS_INVALID_HANDLE;
        }
        if (length <= 0 || offset < 0) {
            w32(out, 0);
            return STATUS_SUCCESS;
        }
        int want = Math.min(length, READ_CHUNK_MAX);
        try {
            h.raf.seek(offset);
            byte[] buf = new byte[want];
            int n = h.raf.read(buf);
            if (n < 0) n = 0;
            w32(out, n);
            out.write(buf, 0, n);
            return STATUS_SUCCESS;
        } catch (IOException e) {
            out.reset();
            w32(out, 0);
            return mapException(e);
        }
    }

    private int irpWrite(Device dev, int fileId, Stream s, ByteArrayOutputStream out) {
        if (s.remaining() < 32) return STATUS_INVALID_PARAMETER;
        int length = s.u32();
        long offset = u64(s);
        s.skip(20); // padding
        if (length < 0 || s.remaining() < length) return STATUS_INVALID_PARAMETER;
        byte[] data = s.readBytes(length);
        Handle h = handles.get(fileId);
        out.reset();
        if (h == null) {
            w32(out, 0);
            w8(out, 0);
            return STATUS_UNSUCCESSFUL;
        }
        if (h.raf == null) {
            w32(out, 0);
            w8(out, 0);
            return STATUS_INVALID_HANDLE;
        }
        try {
            h.raf.seek(offset);
            h.raf.write(data);
            w32(out, length);
            w8(out, 0);
            return STATUS_SUCCESS;
        } catch (IOException e) {
            out.reset();
            w32(out, 0);
            w8(out, 0);
            return mapException(e);
        }
    }

    private int irpFlush(Device dev, int fileId) {
        Handle h = handles.get(fileId);
        if (h != null && h.raf != null) {
            try {
                h.raf.getFD().sync();
            } catch (Throwable ignored) {
            }
        }
        return STATUS_SUCCESS;
    }

    // ================= IRP: QUERY_INFORMATION =================
    private int irpQueryInformation(Device dev, int fileId, Stream s, ByteArrayOutputStream out) {
        if (s.remaining() < 4) return STATUS_INVALID_PARAMETER;
        int cls = s.u32();
        Handle h = handles.get(fileId);
        out.reset();
        if (h == null || h.file == null || !h.file.exists()) {
            w32(out, 0);
            return STATUS_UNSUCCESSFUL;
        }
        File f = h.file;
        int attrs = attrsOf(f, h.isDir);
        long ft = filetime(f.lastModified());
        long size = h.isDir ? 0 : f.length();
        switch (cls) {
            case FileBasicInformation:
                w32(out, 36);
                w64(out, ft); // creation
                w64(out, ft); // last access
                w64(out, ft); // last write
                w64(out, ft); // change
                w32(out, attrs);
                return STATUS_SUCCESS;
            case FileStandardInformation:
                w32(out, 22);
                w64(out, size); // allocation size
                w64(out, size); // end of file
                w32(out, 1);    // number of links
                w8(out, h.deletePending ? 1 : 0);
                w8(out, h.isDir ? 1 : 0);
                return STATUS_SUCCESS;
            case FileAttributeTagInformation:
                w32(out, 8);
                w32(out, attrs);
                w32(out, 0);
                return STATUS_SUCCESS;
            default:
                w32(out, 0);
                return STATUS_NOT_SUPPORTED;
        }
    }

    // ================= IRP: SET_INFORMATION =================
    private int irpSetInformation(Device dev, int fileId, Stream s, ByteArrayOutputStream out) {
        if (s.remaining() < 32) return STATUS_INVALID_PARAMETER;
        int cls = s.u32();
        int len = s.u32();
        s.skip(24);
        out.reset();
        Handle h = handles.get(fileId);
        int status = STATUS_SUCCESS;
        if (h == null) {
            w32(out, len);
            return STATUS_UNSUCCESSFUL;
        }
        try {
            if (len < 0 || s.remaining() < len) {
                w32(out, len);
                return STATUS_INVALID_PARAMETER;
            }
            switch (cls) {
                case FileBasicInformation: {
                    if (len != 36) {
                        status = STATUS_INVALID_PARAMETER;
                        break;
                    }
                    u64(s); // creation
                    u64(s); // last access
                    long wt = u64(s);
                    long cht = u64(s);
                    int attrs = s.u32();
                    long ms = wt != 0 ? fromFiletime(wt) : 0;
                    if (cht != 0 && cht > wt) ms = fromFiletime(cht);
                    if (ms > 0) h.file.setLastModified(ms);
                    if ((attrs & FILE_ATTRIBUTE_READONLY) != 0) h.file.setReadOnly();
                    else h.file.setWritable(true);
                    break;
                }
                case FileEndOfFileInformation:
                case FileAllocationInformation: {
                    if (len != 8) {
                        status = STATUS_INVALID_PARAMETER;
                        break;
                    }
                    long size = u64(s);
                    if (h.raf == null) {
                        status = STATUS_INVALID_HANDLE;
                    } else if (size < 0) {
                        status = STATUS_INVALID_PARAMETER;
                    } else {
                        h.raf.setLength(size);
                    }
                    break;
                }
                case FileDispositionInformation: {
                    boolean del = len == 0 || (s.u8() != 0);
                    if (h.isDir) {
                        if (del) {
                            String[] children = h.file.list();
                            if (children == null) {
                                status = STATUS_ACCESS_DENIED;
                            } else if (children.length > 0) {
                                status = STATUS_DIRECTORY_NOT_EMPTY;
                            } else {
                                h.deletePending = true;
                            }
                        } else {
                            h.deletePending = false;
                        }
                    } else {
                        if (del && (attrsOf(h.file, false) & FILE_ATTRIBUTE_READONLY) != 0) {
                            status = STATUS_ACCESS_DENIED;
                        } else {
                            h.deletePending = del;
                        }
                    }
                    break;
                }
                case FileRenameInformation: {
                    if (len < 6) {
                        status = STATUS_INVALID_PARAMETER;
                        break;
                    }
                    boolean replace = s.u8() != 0;
                    s.u8(); // RootDirectory
                    long nameLen = s.u32() & 0xFFFFFFFFL;
                    if (nameLen < 0 || nameLen > s.remaining()) {
                        status = STATUS_INVALID_PARAMETER;
                        break;
                    }
                    String newName = readUtf16(s, (int) nameLen).replace('\\', '/');
                    Device d2 = deviceById(h.deviceId);
                    File target = d2 == null ? null : resolve(d2, newName);
                    if (target == null) {
                        status = STATUS_OBJECT_PATH_SYNTAX_BAD;
                        break;
                    }
                    if (!sameFile(target, h.file) && target.exists()) {
                        if (!replace) {
                            status = STATUS_OBJECT_NAME_COLLISION;
                            break;
                        }
                        if (target.isDirectory() ? !deleteRecursive(target) : !target.delete()) {
                            status = STATUS_ACCESS_DENIED;
                            break;
                        }
                    }
                    File parent = target.getParentFile();
                    if (parent != null && !parent.isDirectory()) {
                        status = STATUS_OBJECT_PATH_NOT_FOUND;
                        break;
                    }
                    closeRaf(h);
                    if (h.file.renameTo(target)) {
                        h.file = target;
                        h.entries = null;
                        h.entryIndex = 0;
                        if (!h.isDir) {
                            try {
                                h.raf = new RandomAccessFile(h.file, h.writable ? "rw" : "r");
                            } catch (IOException e) {
                                status = STATUS_ACCESS_DENIED;
                            }
                        }
                    } else {
                        status = STATUS_ACCESS_DENIED;
                    }
                    break;
                }
                default:
                    status = STATUS_NOT_SUPPORTED;
                    break;
            }
        } catch (Throwable t) {
            status = mapException(t);
        }
        out.reset();
        w32(out, len);
        return status;
    }

    // ================= IRP: QUERY_VOLUME_INFORMATION =================
    private int irpQueryVolume(Device dev, Stream s, ByteArrayOutputStream out) {
        if (s.remaining() < 4) return STATUS_INVALID_PARAMETER;
        int cls = s.u32();
        out.reset();
        long total = dev.root.getTotalSpace();
        long free = dev.root.getFreeSpace();
        if (total < 0) total = 0;
        if (free < 0) free = 0;
        final int bytesPerSector = 512;
        final int sectorsPerCluster = 8;
        long cluster = (long) bytesPerSector * sectorsPerCluster;
        long totalClusters = total / cluster;
        long freeClusters = free / cluster;
        switch (cls) {
            case FileFsVolumeInformation: {
                byte[] label = utf16(dev.name, true);
                w32(out, 17 + label.length);
                w64(out, filetime(System.currentTimeMillis())); // creation time
                w32(out, 0x5678);                              // serial number
                w32(out, label.length);
                w8(out, 0);                                    // supports objects
                out.write(label, 0, label.length);
                return STATUS_SUCCESS;
            }
            case FileFsSizeInformation:
                w32(out, 24);
                w64(out, totalClusters);
                w64(out, freeClusters);
                w32(out, sectorsPerCluster);
                w32(out, bytesPerSector);
                return STATUS_SUCCESS;
            case FileFsAttributeInformation: {
                byte[] fsName = utf16("FAT32", true);
                w32(out, 12 + fsName.length);
                w32(out, 7); // CASE_SENSITIVE_SEARCH | CASE_PRESERVED_NAMES | UNICODE_ON_DISK
                w32(out, 255);
                w32(out, fsName.length);
                out.write(fsName, 0, fsName.length);
                return STATUS_SUCCESS;
            }
            case FileFsFullSizeInformation:
                w32(out, 32);
                w64(out, totalClusters);
                w64(out, freeClusters);
                w64(out, freeClusters);
                w32(out, sectorsPerCluster);
                w32(out, bytesPerSector);
                return STATUS_SUCCESS;
            case FileFsDeviceInformation:
                w32(out, 8);
                w32(out, 7); // FILE_DEVICE_DISK
                w32(out, 0);
                return STATUS_SUCCESS;
            default:
                w32(out, 0);
                return STATUS_UNSUCCESSFUL;
        }
    }

    // ================= IRP: QUERY_DIRECTORY =================
    private int irpQueryDirectory(Device dev, int fileId, Stream s, ByteArrayOutputStream out) {
        if (s.remaining() < 32) return STATUS_INVALID_PARAMETER;
        int cls = s.u32();
        int initial = s.u8();
        int pathLen = s.u32();
        s.skip(23);
        if (pathLen < 0 || s.remaining() < pathLen) return STATUS_INVALID_PARAMETER;
        String rel = pathLen > 0 ? readUtf16(s, pathLen).replace('\\', '/').trim() : "";

        Handle h = handles.get(fileId);
        out.reset();
        if (h == null || !h.isDir || h.file == null || !h.file.isDirectory()) {
            w32(out, 0);
            w8(out, 0);
            return STATUS_UNSUCCESSFUL;
        }

        if (initial != 0) {
            String r = rel;
            while (r.startsWith("/")) r = r.substring(1);
            String parentRel = "";
            String pat = r;
            int slash = r.lastIndexOf('/');
            if (slash >= 0) {
                parentRel = r.substring(0, slash);
                pat = r.substring(slash + 1);
            }
            if (pat.isEmpty()) pat = "*";
            File dir = resolve(dev, parentRel);
            if (dir == null || !dir.isDirectory()) {
                w32(out, 0);
                w8(out, 0);
                return STATUS_OBJECT_PATH_NOT_FOUND;
            }
            File[] list = dir.listFiles();
            if (list == null) {
                w32(out, 0);
                w8(out, 0);
                return STATUS_ACCESS_DENIED;
            }
            Pattern regex = wildcardToRegex(pat);
            List<Entry> entries = new ArrayList<Entry>();
            if (regex.matcher(".").matches()) {
                Entry dot = new Entry();
                dot.file = dir;
                dot.name = ".";
                entries.add(dot);
            }
            if (regex.matcher("..").matches()) {
                Entry dotdot = new Entry();
                File p = dir.getParentFile();
                if (p == null || !isUnderRoot(dev, p)) p = dev.root;
                dotdot.file = p;
                dotdot.name = "..";
                entries.add(dotdot);
            }
            for (File f : list) {
                if (f == null) continue;
                String nm = f.getName();
                if (regex.matcher(nm).matches()) {
                    Entry e = new Entry();
                    e.file = f;
                    e.name = nm;
                    entries.add(e);
                }
            }
            Collections.sort(entries, new Comparator<Entry>() {
                public int compare(Entry a, Entry b) {
                    boolean ad = ".".equals(a.name) || "..".equals(a.name);
                    boolean bd = ".".equals(b.name) || "..".equals(b.name);
                    if (ad != bd) return ad ? -1 : 1;
                    if (ad && bd) return a.name.compareTo(b.name);
                    return a.name.compareToIgnoreCase(b.name);
                }
            });
            h.entries = entries;
            h.entryIndex = 0;
        }

        if (h.entries == null) {
            w32(out, 0);
            w8(out, 0);
            return STATUS_UNSUCCESSFUL;
        }
        if (h.entryIndex >= h.entries.size()) {
            w32(out, 0);
            w8(out, 0);
            return STATUS_NO_MORE_FILES;
        }
        Entry e = h.entries.get(h.entryIndex++);
        File f = e.file;
        boolean dir = f.isDirectory();
        int attrs = dir ? FILE_ATTRIBUTE_DIRECTORY : (FILE_ATTRIBUTE_ARCHIVE
                | (f.canWrite() ? 0 : FILE_ATTRIBUTE_READONLY));
        if (e.name.startsWith(".")) attrs |= FILE_ATTRIBUTE_HIDDEN;
        long ft = filetime(f.lastModified());
        long size = dir ? 0 : f.length();
        byte[] name = utf16(e.name, false);
        int nameLen = name.length;

        switch (cls) {
            case FileDirectoryInformation:
                w32(out, 64 + nameLen);
                w32(out, 0); // next entry offset
                w32(out, 0); // file index
                w64(out, ft); w64(out, ft); w64(out, ft); w64(out, ft);
                w64(out, size); w64(out, size);
                w32(out, attrs);
                w32(out, nameLen);
                out.write(name, 0, nameLen);
                return STATUS_SUCCESS;
            case FileFullDirectoryInformation:
                w32(out, 68 + nameLen);
                w32(out, 0);
                w32(out, 0);
                w64(out, ft); w64(out, ft); w64(out, ft); w64(out, ft);
                w64(out, size); w64(out, size);
                w32(out, attrs);
                w32(out, nameLen);
                w32(out, 0); // EaSize
                out.write(name, 0, nameLen);
                return STATUS_SUCCESS;
            case FileBothDirectoryInformation:
                w32(out, 93 + nameLen);
                w32(out, 0);
                w32(out, 0);
                w64(out, ft); w64(out, ft); w64(out, ft); w64(out, ft);
                w64(out, size); w64(out, size);
                w32(out, attrs);
                w32(out, nameLen);
                w32(out, 0); // EaSize
                w8(out, 0);  // ShortNameLength
                for (int i = 0; i < 24; i++) w8(out, 0); // ShortName
                out.write(name, 0, nameLen);
                return STATUS_SUCCESS;
            case FileNamesInformation:
                w32(out, 12 + nameLen);
                w32(out, 0);
                w32(out, 0);
                w32(out, nameLen);
                out.write(name, 0, nameLen);
                return STATUS_SUCCESS;
            default:
                w32(out, 0);
                w8(out, 0);
                return STATUS_NOT_SUPPORTED;
        }
    }

    // ================= helpers =================
    private Device deviceById(int id) {
        for (Device d : devices) if (d.id == id) return d;
        return null;
    }

    private static Stream core(int pakid) {
        Stream s = new Stream(64);
        s.w16(CTYP_CORE);
        s.w16(pakid);
        return s;
    }

    private void send(Stream s) {
        if (sender != null) sender.send(s.trim());
    }

    private static void w8(ByteArrayOutputStream o, int v) {
        o.write(v & 0xFF);
    }

    private static void w32(ByteArrayOutputStream o, int v) {
        o.write(v & 0xFF);
        o.write((v >> 8) & 0xFF);
        o.write((v >> 16) & 0xFF);
        o.write((v >> 24) & 0xFF);
    }

    private static void w64(ByteArrayOutputStream o, long v) {
        w32(o, (int) v);
        w32(o, (int) (v >>> 32));
    }

    private static long u64(Stream s) {
        long lo = s.u32() & 0xFFFFFFFFL;
        long hi = s.u32() & 0xFFFFFFFFL;
        return lo | (hi << 32);
    }

    private static void log(String msg) {
        RdpClient.log(msg);
    }

    private static byte[] utf16(String str, boolean nul) {
        int n = str.length();
        byte[] b = new byte[(n + (nul ? 1 : 0)) * 2];
        for (int i = 0; i < n; i++) {
            char c = str.charAt(i);
            b[i * 2] = (byte) c;
            b[i * 2 + 1] = (byte) (c >> 8);
        }
        return b;
    }

    private static String readUtf16(Stream s, int byteLen) {
        StringBuilder sb = new StringBuilder(byteLen / 2);
        int chars = byteLen / 2;
        for (int i = 0; i < chars; i++) {
            int c = s.u16();
            if (c == 0) {
                s.skip((chars - i - 1) * 2);
                break;
            }
            sb.append((char) c);
        }
        return sb.toString();
    }

    private static long filetime(long ms) {
        if (ms <= 0) return 0;
        return (ms + 11644473600000L) * 10000L;
    }

    private static long fromFiletime(long ft) {
        if (ft <= 0) return 0;
        long ms = ft / 10000L - 11644473600000L;
        return ms > 0 ? ms : 0;
    }

    private static int attrsOf(File f, boolean dir) {
        if (dir || f.isDirectory()) return FILE_ATTRIBUTE_DIRECTORY;
        int a = FILE_ATTRIBUTE_ARCHIVE;
        if (!f.canWrite()) a |= FILE_ATTRIBUTE_READONLY;
        if (f.getName().startsWith(".")) a |= FILE_ATTRIBUTE_HIDDEN;
        return a;
    }

    private File resolve(Device dev, String rel) {
        if (rel == null) rel = "";
        rel = rel.replace('\\', '/').trim();
        while (rel.startsWith("/")) rel = rel.substring(1);
        File f = dev.root;
        if (rel.isEmpty()) return f;
        for (String seg : rel.split("/")) {
            if (seg.isEmpty() || ".".equals(seg)) continue;
            if ("..".equals(seg)) return null;
            if (seg.indexOf(':') >= 0 || seg.indexOf('\0') >= 0) return null;
            f = new File(f, seg);
        }
        return f;
    }

    private static boolean isUnderRoot(Device dev, File f) {
        try {
            String root = dev.root.getCanonicalPath();
            String p = f.getCanonicalPath();
            return p.equals(root) || p.startsWith(root + File.separator);
        } catch (IOException e) {
            return false;
        }
    }

    private static boolean sameFile(File a, File b) {
        try {
            return a.getCanonicalPath().equals(b.getCanonicalPath());
        } catch (IOException e) {
            return a.getAbsolutePath().equals(b.getAbsolutePath());
        }
    }

    private static Pattern wildcardToRegex(String pat) {
        if (pat.equals("*") || pat.equals("*.*") || pat.isEmpty()) {
            return Pattern.compile(".*", Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE);
        }
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < pat.length(); i++) {
            char c = pat.charAt(i);
            if (c == '*') sb.append(".*");
            else if (c == '?' || c == '>') sb.append('.');
            else if (c == '<') sb.append(".*");
            else sb.append(Pattern.quote(String.valueOf(c)));
        }
        return Pattern.compile(sb.toString(), Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE);
    }

    private static void closeRaf(Handle h) {
        if (h.raf != null) {
            try {
                h.raf.close();
            } catch (IOException ignored) {
            }
            h.raf = null;
        }
    }

    private void closeAllHandles() {
        for (Handle h : handles.values()) closeRaf(h);
        handles.clear();
    }

    private static boolean deleteRecursive(File f) {
        if (f == null || !f.exists()) return true;
        if (f.isDirectory()) {
            File[] ch = f.listFiles();
            if (ch != null) {
                for (File c : ch) {
                    if (!deleteRecursive(c)) return false;
                }
            }
        }
        return f.delete();
    }

    private static int mapException(Throwable t) {
        if (t instanceof FileNotFoundException) {
            String m = String.valueOf(t.getMessage());
            if (m.contains("Permission denied") || m.contains("Access is denied")) {
                return STATUS_ACCESS_DENIED;
            }
            return STATUS_OBJECT_NAME_NOT_FOUND;
        }
        if (t instanceof SecurityException) return STATUS_ACCESS_DENIED;
        String m = String.valueOf(t.getMessage());
        if (m.contains("ENOSPC") || m.contains("No space")) return STATUS_DISK_FULL;
        return STATUS_UNSUCCESSFUL;
    }
}
