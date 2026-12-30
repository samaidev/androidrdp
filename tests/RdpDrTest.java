import com.literdp.rdp.RdpDr;
import com.literdp.rdp.Stream;
import java.io.*;
import java.nio.file.*;
import java.util.*;

/** JVM test harness for RdpDr drive redirection protocol. */
public class RdpDrTest {
    static List<byte[]> sent = new ArrayList<byte[]>();
    static RdpDr dr;
    static int fails = 0;

    static void check(boolean ok, String what) {
        System.out.println((ok ? "PASS " : "FAIL ") + what);
        if (!ok) fails++;
    }

    static byte[] pkt(int pakid, byte[] body) {
        Stream s = new Stream(8 + (body == null ? 0 : body.length));
        s.w16(0x4472);
        s.w16(pakid);
        if (body != null) s.writeBytes(body);
        return s.trim();
    }

    static byte[] u16(int v) { Stream s = new Stream(2); s.w16(v); return s.trim(); }
    static byte[] u32(int v) { Stream s = new Stream(4); s.w32(v); return s.trim(); }
    static byte[] cat(byte[]... arrs) throws IOException {
        ByteArrayOutputStream o = new ByteArrayOutputStream();
        for (byte[] a : arrs) o.write(a);
        return o.toByteArray();
    }
    static byte[] utf16(String s) {
        ByteArrayOutputStream o = new ByteArrayOutputStream();
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            o.write(c & 0xFF); o.write((c >> 8) & 0xFF);
        }
        return o.toByteArray();
    }
    static int u16at(byte[] b, int p) { return (b[p] & 0xFF) | ((b[p + 1] & 0xFF) << 8); }
    static int u32at(byte[] b, int p) { return (b[p] & 0xFF) | ((b[p + 1] & 0xFF) << 8) | ((b[p + 2] & 0xFF) << 16) | ((b[p + 3] & 0xFF) << 24); }
    static long u64at(byte[] b, int p) { return (u32at(b, p) & 0xFFFFFFFFL) | ((long) u32at(b, p + 4) << 32); }

    static byte[] irp(int device, int file, int completion, int major, int minor, byte[] input) throws IOException {
        sent.clear();
        dr.onPacket(pkt(0x4952, cat(u32(device), u32(file), u32(completion), u32(major), u32(minor), input == null ? new byte[0] : input)));
        if (sent.isEmpty()) return null;
        return sent.get(sent.size() - 1);
    }
    static int statusOf(byte[] r) { return r == null ? -1 : u32at(r, 12); }
    static byte[] payload(byte[] r) { return r == null || r.length <= 16 ? new byte[0] : Arrays.copyOfRange(r, 16, r.length); }

    public static void main(String[] args) throws Exception {
        File root = Files.createTempDirectory("usbtest").toFile();
        File sub = new File(root, "sub");
        sub.mkdir();
        Files.write(new File(root, "hello.txt").toPath(), "hello usb".getBytes("UTF-8"));
        Files.write(new File(sub, "inner.bin").toPath(), new byte[]{1, 2, 3, 4, 5});

        dr = new RdpDr(new String[]{"USB"}, new String[]{root.getAbsolutePath()}, new RdpDr.Sender() {
            public void send(byte[] data) { sent.add(data); }
        });

        // handshake
        sent.clear();
        dr.onPacket(pkt(0x496E, cat(u16(1), u16(13), u32(0x12345678))));
        check(sent.size() == 2, "announce -> confirm + name (" + sent.size() + ")");
        check(sent.size() >= 1 && u16at(sent.get(0), 2) == 0x4343, "CLIENTID_CONFIRM");
        check(sent.size() >= 2 && u16at(sent.get(1), 2) == 0x434E, "CLIENT_NAME");

        sent.clear();
        dr.onPacket(pkt(0x5350, cat(u16(1), u16(0), u16(1), u16(40), u32(1), new byte[36])));
        check(sent.size() == 1 && u16at(sent.get(0), 2) == 0x4350, "CLIENT_CAPABILITY");

        sent.clear();
        dr.onPacket(pkt(0x4343, cat(u16(1), u16(5), u32(0x12345678))));
        check(sent.size() == 1 && u16at(sent.get(0), 2) == 0x4441, "DEVICELIST_ANNOUNCE after confirm");
        if (sent.size() == 1) {
            byte[] da = sent.get(0);
            check(u32at(da, 4) == 1 && u32at(da, 8) == 8 && u32at(da, 12) == 1, "device announce fields");
            String dos = new String(da, 16, 8, "ISO-8859-1");
            check(dos.startsWith("USB"), "preferred dos name " + dos);
        }

        // CREATE existing file read
        byte[] create = cat(u32(0x80000000), new byte[8], u32(0), u32(0), u32(1/*OPEN*/), u32(0x40), u32(18), utf16("hello.txt"));
        byte[] r = irp(1, 0, 1, 0, 0, create);
        check(statusOf(r) == 0, "CREATE hello.txt status=" + Integer.toHexString(statusOf(r)));
        int fid = u32at(r, 16);
        check(fid > 0 && r[20] == 0, "CREATE fileId=" + fid + " info=" + (r.length > 20 ? r[20] : -1));

        // READ
        byte[] readIn = cat(u32(100), new byte[8]);
        r = irp(1, fid, 2, 3, 0, readIn);
        check(statusOf(r) == 0, "READ status");
        byte[] p = payload(r);
        check(p.length >= 4 && u32at(p, 0) == 9 && new String(p, 4, 9, "UTF-8").equals("hello usb"), "READ data");

        // QUERY_INFORMATION FileStandardInformation (5)
        r = irp(1, fid, 3, 5, 0, u32(5));
        p = payload(r);
        check(statusOf(r) == 0 && p.length == 26 && u32at(p, 0) == 22 && u64at(p, 12) == 9, "QUERY StandardInformation len=" + p.length + " size=" + (p.length >= 20 ? u64at(p, 12) : -1));

        // QUERY_INFORMATION FileBasicInformation (4)
        r = irp(1, fid, 4, 5, 0, u32(4));
        p = payload(r);
        check(statusOf(r) == 0 && p.length == 40 && u32at(p, 0) == 36 && (u32at(p, 36) & 0x10) == 0, "QUERY BasicInformation len=" + p.length);

        // CLOSE
        r = irp(1, fid, 5, 2, 0, null);
        check(statusOf(r) == 0 && r.length == 20, "CLOSE status payload=" + (r.length - 16));

        // CREATE new file + WRITE + CLOSE
        byte[] createNew = cat(u32(0xC0000000), new byte[8], u32(0), u32(0), u32(2/*CREATE*/), u32(0x40), u32(14), utf16("new.txt"));
        r = irp(1, 0, 6, 0, 0, createNew);
        check(statusOf(r) == 0, "CREATE new.txt status=" + Integer.toHexString(statusOf(r)));
        int nfid = u32at(r, 16);
        byte[] data = "written!".getBytes("UTF-8");
        byte[] writeIn = cat(u32(data.length), new byte[8], new byte[20], data);
        r = irp(1, nfid, 7, 4, 0, writeIn);
        check(statusOf(r) == 0 && u32at(payload(r), 0) == data.length, "WRITE status");
        r = irp(1, nfid, 8, 2, 0, null);
        check(statusOf(r) == 0, "CLOSE new");
        check(new String(Files.readAllBytes(new File(root, "new.txt").toPath()), "UTF-8").equals("written!"), "file content on disk");

        // QUERY_VOLUME_INFORMATION FileFsSizeInformation (3)
        r = irp(1, 0, 9, 10, 0, u32(3));
        p = payload(r);
        check(statusOf(r) == 0 && p.length == 28 && u32at(p, 0) == 24, "QUERY volume size len=" + p.length);

        // CREATE dir to list: "\" with FILE_DIRECTORY_FILE
        byte[] createDir = cat(u32(0x80000000), new byte[8], u32(0), u32(0), u32(1/*OPEN*/), u32(1/*DIR*/), u32(2), utf16("\\"));
        r = irp(1, 0, 10, 0, 0, createDir);
        check(statusOf(r) == 0, "CREATE root dir status=" + Integer.toHexString(statusOf(r)));
        int dfid = u32at(r, 16);
        System.out.println("root dir fid=" + dfid);

        // QUERY_DIRECTORY initial "\*" FileDirectoryInformation (1)
        Set<String> names = new TreeSet<String>();
        boolean first = true;
        for (int i = 0; i < 20; i++) {
            byte[] q = cat(u32(1), new byte[]{(byte)(first ? 1 : 0)}, u32(4), new byte[23], utf16("\\*"));
            r = irp(1, dfid, 11 + i, 12, 1, q);
            first = false;
            int st = statusOf(r);
            if (st != 0) {
                check(st == (int) 0x80000006, "QUERY_DIRECTORY end status=" + Integer.toHexString(st));
                break;
            }
            p = payload(r);
            int entryLen = u32at(p, 0);
            byte[] pb = new byte[p.length - 4];
            System.arraycopy(p, 4, pb, 0, pb.length);
            int nameLen = u32at(p, 4 + 4 + 4 + 32 + 8 + 8 + 4);
            String nm = new String(p, 4 + 64, nameLen, "UTF-16LE");
            names.add(nm);
            check(entryLen == 64 + nameLen && p.length == 4 + entryLen, "entry " + nm + " len ok");
        }
        check(names.contains("hello.txt") && names.contains("new.txt") && names.contains("sub"), "dir names=" + names);

        // QUERY_DIRECTORY with FileBothDirectoryInformation on new.txt
        r = irp(1, dfid, 40, 12, 1, cat(u32(3), new byte[]{1}, u32(12), new byte[23], utf16("\\new.*")));
        check(statusOf(r) == 0, "QUERY_DIRECTORY Both filter status");
        r = irp(1, dfid, 41, 12, 1, cat(u32(3), new byte[]{0}, u32(0), new byte[23]));
        check(statusOf(r) == (int) 0x80000006, "QUERY_DIRECTORY Both next(end)=" + Integer.toHexString(statusOf(r)));
        if (statusOf(r) == 0) {
            p = payload(r);
            int nameLen = u32at(p, 4 + 60);
            String nm = new String(p, 4 + 93, nameLen, "UTF-16LE");
            check(nm.equals("new.txt"), "Both filter name=" + nm);
        }

        // SET_INFORMATION rename new.txt -> renamed.txt
        byte[] rn = utf16("renamed.txt");
        byte[] setIn = cat(u32(10), u32(6 + rn.length), new byte[24], new byte[]{0, 0}, u32(rn.length), rn);
        r = irp(1, dfid, 50, 6, 0, setIn);
        System.out.println("set on dir handle status=" + Integer.toHexString(statusOf(r)) + " (expected failure on wrong handle)");

        // reopen new.txt then rename
        r = irp(1, 0, 51, 0, 0, cat(u32(0xC0000000), new byte[8], u32(0), u32(0), u32(1), u32(0x40), u32(14), utf16("new.txt")));
        int afid = u32at(r, 16);
        r = irp(1, afid, 52, 6, 0, setIn);
        check(statusOf(r) == 0, "RENAME status=" + Integer.toHexString(statusOf(r)));
        check(new File(root, "renamed.txt").exists() && !new File(root, "new.txt").exists(), "renamed on disk");
        r = irp(1, afid, 53, 2, 0, null);

        // delete renamed.txt: disposition then close
        r = irp(1, 0, 54, 0, 0, cat(u32(0x80000000), new byte[8], u32(0), u32(0), u32(1), u32(0x40), u32(22), utf16("renamed.txt")));
        int dfid2 = u32at(r, 16);
        r = irp(1, dfid2, 55, 6, 0, cat(u32(13), u32(1), new byte[24], new byte[]{1}));
        check(statusOf(r) == 0, "SET disposition delete");
        r = irp(1, dfid2, 56, 2, 0, null);
        check(statusOf(r) == 0 && !new File(root, "renamed.txt").exists(), "deleted on close");

        // delete dir with delete-on-close? test CREATE missing path -> error
        r = irp(1, 0, 57, 0, 0, cat(u32(0x80000000), new byte[8], u32(0), u32(0), u32(1), u32(0x40), u32(26), utf16("missing\\x.txt")));
        check(statusOf(r) == (int) 0xC0000034 || statusOf(r) == (int) 0xC000003A, "CREATE missing error=" + Integer.toHexString(statusOf(r)));

        // path traversal rejected
        r = irp(1, 0, 58, 0, 0, cat(u32(0x80000000), new byte[8], u32(0), u32(0), u32(1), u32(0x40), u32(22), utf16("..\\..\\x.txt")));
        check(statusOf(r) == (int) 0xC000003B, "path traversal rejected=" + Integer.toHexString(statusOf(r)));

        System.out.println(fails == 0 ? "ALL PASS" : (fails + " FAILED"));
        System.exit(fails == 0 ? 0 : 1);
    }
}
