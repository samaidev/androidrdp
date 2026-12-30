package com.literdp.client;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileReader;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * 查找电视盒子上挂载的 USB 优盘目录 (Android 4.4 等老系统无统一 API, 读 /proc/mounts + 扫描常见挂载点)。
 */
public final class UsbStorage {
    public static final class Drive {
        public final String path;
        public final String name;
        public final String fs;
        Drive(String path, String name, String fs) {
            this.path = path;
            this.name = name;
            this.fs = fs;
        }
    }

    private static final String[] REMOVABLE_FS = {
            "vfat", "exfat", "ntfs", "ntfs3", "fuseblk", "tntfs", "texfat",
            "iso9660", "udf", "msdos", "fat", "extfat"
    };

    private static final String[] CANDIDATE_DIRS = {
            "/mnt/usb", "/mnt/usb1", "/mnt/usb2", "/mnt/usbhost", "/mnt/usbhost1",
            "/mnt/udisk", "/mnt/udisk1", "/storage/udisk", "/storage/udisk1",
            "/storage/usb", "/storage/usb1", "/storage/usbhost", "/storage/usbhost1",
            "/mnt/sda1", "/mnt/sdb1", "/mnt/sda/sda1", "/mnt/sdb/sdb1",
            "/storage/external_storage/sda1", "/storage/external_storage/sdb1",
            "/storage/sda1", "/storage/extsd", "/mnt/extsd", "/storage/extSdCard",
            "/mnt/extSdCard", "/storage/sdcard1", "/mnt/UsbDriveA"
    };

    private static final String[] EXCLUDE_PREFIXES = {
            "/", "/system", "/data", "/cache", "/proc", "/sys", "/dev", "/vendor",
            "/mnt/asec", "/mnt/obb", "/mnt/runtime", "/mnt/shell", "/mnt/sdcard",
            "/mnt/secure", "/storage/emulated", "/storage/self", "/storage/sdcard0",
            "/sdcard", "/mnt/media_rw", "/firmware", "/efs", "/persist"
    };

    public static List<Drive> find(String internalPath) {
        Set<String> seen = new LinkedHashSet<String>();
        List<Drive> out = new ArrayList<Drive>();

        // 1) /proc/mounts
        try {
            BufferedReader br = new BufferedReader(new FileReader("/proc/mounts"));
            String line;
            while ((line = br.readLine()) != null) {
                String[] p = line.split("\\s+");
                if (p.length < 3) continue;
                String dev = unescape(p[0]);
                String mp = unescape(p[1]);
                String fs = p[2].toLowerCase(Locale.US);
                if (!isRemovableFs(fs) && !looksLikeUsbPath(mp)) continue;
                add(out, seen, mp, fs, internalPath);
            }
            br.close();
        } catch (Throwable ignored) {
        }

        // 2) 候选目录
        for (String c : CANDIDATE_DIRS) add(out, seen, c, "", internalPath);
        String[] parents = {"/mnt", "/storage", "/storage/external_storage", "/media", "/usb"};
        for (String parent : parents) {
            File dir = new File(parent);
            File[] kids = dir.listFiles();
            if (kids == null) continue;
            for (File k : kids) {
                if (k == null || !k.isDirectory()) continue;
                String nm = k.getName().toLowerCase(Locale.US);
                if (nm.matches("sd[a-z]\\d*") || nm.matches("usb.*") || nm.matches("udisk.*")
                        || nm.matches("extsd.*") || nm.matches("external_sd.*")
                        || nm.matches("usbdrive.*") || nm.matches("sdcard1")) {
                    add(out, seen, k.getAbsolutePath(), "", internalPath);
                }
            }
        }

        // 过滤掉只是其它真实挂载点父目录的空壳目录 (例如同时扫到 /mnt/sda 和 /mnt/sda/sda1 时只保留 /mnt/sda/sda1)
        List<Drive> filtered = new ArrayList<Drive>();
        for (int i = 0; i < out.size(); i++) {
            Drive a = out.get(i);
            boolean isParentOfAnother = false;
            for (int j = 0; j < out.size(); j++) {
                if (i == j) continue;
                Drive b = out.get(j);
                if (b.path.startsWith(a.path + "/")) {
                    isParentOfAnother = true;
                    break;
                }
            }
            if (!isParentOfAnother) filtered.add(a);
        }

        // 命名: 远程桌面里显示为 androidRDP, 多个优盘时 androidRDP2/androidRDP3...
        List<Drive> named = new ArrayList<Drive>();
        for (int i = 0; i < filtered.size(); i++) {
            Drive d = filtered.get(i);
            String name = i == 0 ? "androidRDP" : ("androidRDP" + (i + 1));
            named.add(new Drive(d.path, name, d.fs));
        }
        return named;
    }

    private static void add(List<Drive> out, Set<String> seen, String path, String fs, String internalPath) {
        try {
            if (path == null || path.isEmpty()) return;
            File f = new File(path);
            if (!f.isDirectory() || !f.canRead()) return;
            String canon = f.getCanonicalPath();
            if (isExcluded(canon, internalPath)) return;
            File[] ch = f.listFiles();
            if (ch == null) return; // 无读取权限
            if (!seen.add(canon)) return;
            out.add(new Drive(canon, "", fs));
        } catch (Throwable ignored) {
        }
    }

    private static boolean isRemovableFs(String fs) {
        for (String r : REMOVABLE_FS) if (r.equals(fs)) return true;
        return false;
    }

    private static boolean looksLikeUsbPath(String mp) {
        String p = mp.toLowerCase(Locale.US);
        if (p.contains("usb") || p.contains("udisk") || p.contains("extsd")
                || p.contains("external_storage/sd") || p.contains("sdcard1")) {
            return true;
        }
        return p.matches(".*/sd[a-z]\\d*(/.*)?");
    }

    private static boolean isExcluded(String canon, String internalPath) {
        String p = canon.replace('\\', '/');
        for (String e : EXCLUDE_PREFIXES) {
            if ("/".equals(e)) {
                if ("/".equals(p)) return true;
            } else if (p.equals(e) || p.startsWith(e + "/")) {
                return true;
            }
        }
        if (p.contains("/emulated/") || p.startsWith("/data/")) return true;
        if (internalPath != null && !internalPath.isEmpty()) {
            try {
                String ip = new File(internalPath).getCanonicalPath();
                if (p.equals(ip) || p.startsWith(ip + "/") || ip.startsWith(p + "/")) return true;
            } catch (Throwable ignored) {
            }
        }
        return false;
    }

    private static String unescape(String s) {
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
}
