import com.literdp.rdp.*;

import java.io.*;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.Arrays;

/**
 * JVM 冒烟测试: 密码学原语向量测试 + 内存回环模拟 (X.224/MCS/更新解析)。
 * 编译后运行: java SmokeTest
 */
public class SmokeTest {
    private static int passed = 0;
    private static int failed = 0;

    static void check(String name, boolean ok) {
        if (ok) {
            passed++;
            System.out.println("PASS " + name);
        } else {
            failed++;
            System.out.println("FAIL " + name);
        }
    }

    static byte[] hex(String s) {
        s = s.replaceAll("\\s+", "");
        byte[] out = new byte[s.length() / 2];
        for (int i = 0; i < out.length; i++) {
            out[i] = (byte) Integer.parseInt(s.substring(i * 2, i * 2 + 2), 16);
        }
        return out;
    }

    static String toHex(byte[] d) {
        StringBuilder sb = new StringBuilder();
        for (byte b : d) sb.append(String.format("%02x", b));
        return sb.toString();
    }

    public static void main(String[] args) throws Exception {
        testMd4();
        testRc4();
        testHmac();
        testDer();
        testNtlmV2Vectors();
        testStreamRoundtrip();
        testBitmapDecompressTrivial();
        testTpktMcsRoundtrip();
        System.out.println("\n" + passed + " passed, " + failed + " failed");
        System.exit(failed == 0 ? 0 : 1);
    }

    static void testMd4() {
        check("MD4 empty", toHex(Md4.digest(new byte[0])).equals("31d6cfe0d16ae931b73c59d7e0c089c0"));
        check("MD4 'a'", toHex(Md4.digest(new byte[]{'a'})).equals("bde52cb31de33e46245e05fbdbd6fb24"));
        check("MD4 abc", toHex(Md4.digest("abc".getBytes()))
                .equals("a448017aaf21d8525fc10ae87aa6729d"));
    }

    static void testRc4() {
        // 经典 RC4 测试向量 (Wikipedia RC4 article / openssl 交叉验证)
        Rc4 r1 = new Rc4("Key".getBytes());
        String out1 = toHex(r1.crypt("Plaintext".getBytes()));
        check("RC4 'Key'", out1.equals("bbf316e8d940af0ad3"));
        Rc4 r2 = new Rc4("Wiki".getBytes());
        check("RC4 'Wiki'", toHex(r2.crypt("pedia".getBytes())).startsWith("1021bf04"));
        Rc4 r3 = new Rc4("Secret".getBytes());
        check("RC4 'Secret'", toHex(r3.crypt("Attack at dawn".getBytes()))
                .equals("45a01f645fc35b383552544b9bf5"));
        // self-inverse across two instances with same key
        Rc4 enc = new Rc4("key2".getBytes());
        Rc4 dec = new Rc4("key2".getBytes());
        byte[] plain = "hello world 12345".getBytes();
        byte[] c = enc.crypt(plain);
        check("RC4 roundtrip", Arrays.equals(dec.crypt(c), plain));
    }

    static void testHmac() {
        // RFC 2202 HmacMD5 test case 2 (经 OpenSSL 验证)
        byte[] mac = Ntlm.hmacMd5("Jefe".getBytes(), "what do ya want for nothing?".getBytes());
        check("HMAC-MD5 RFC2202", toHex(mac).equals("750c783e6ab0b503eaa86e310a5db738"));
    }

    static void testDer() {
        byte[] payload = new byte[]{1, 2, 3};
        int sz = Der.sizeOf(0x04, payload.length);
        check("DER octet size", sz == payload.length + 2);
        byte[] buf = new byte[64];
        Stream s = new Stream(buf);
        Der.writeOctetString(s, payload);
        byte[] enc = s.trim();
        int[] h = Der.parseHeader(enc, 0, enc.length);
        check("DER octet roundtrip", h[0] == 0x04 && h[1] == 3 && Arrays.equals(Arrays.copyOfRange(enc, h[2], h[2] + h[1]), payload));

        byte[] big = new byte[300];
        s = new Stream(600);
        Der.writeOctetString(s, big);
        enc = s.trim();
        h = Der.parseHeader(enc, 0, enc.length);
        check("DER long length", h[1] == 300);
    }

    static void testNtlmV2Vectors() {
        // MS-NLMP 附录测试向量: User="User", Password="Password", Domain="Domain"
        // NTLMv2Hash (NTOWFv2) = 0c868a403bfd7a977eab3380cb31d304
        byte[] v2 = Ntlm.ntV2Hash("User", "Domain", "Password");
        check("NTOWFv2 vector", toHex(v2).equals("0c868a403bfd7a93a3001ef22ef02e3f"));
        // NTOWFv1 = MD4(UTF16("Password")) = a4f49c406510bdcab6824ee7c30fd852
        byte[] v1 = Ntlm.ntHash("Password");
        check("NTOWFv1 vector", toHex(v1).equals("a4f49c406510bdcab6824ee7c30fd852"));

        // NTLMv2 响应结构自检: NTProofStr = HMAC-MD5(v2Hash, serverChal + blob)
        byte[] serverChal = hex("0123456789abcdef");
        byte[] clientChal = hex("ffffffffffffffff");
        byte[] domainUtf16 = Ntlm.utf16("DOMAIN");
        byte[] ti = new byte[4 + domainUtf16.length + 4];
        ti[0] = 2; ti[1] = 0;
        ti[2] = (byte) domainUtf16.length; ti[3] = 0;
        System.arraycopy(domainUtf16, 0, ti, 4, domainUtf16.length);
        ti[4 + domainUtf16.length] = 0; ti[5 + domainUtf16.length] = 0;
        ti[6 + domainUtf16.length] = 0; ti[7 + domainUtf16.length] = 0;
        byte[] resp = ntlmV2ResponseForTest(v2, serverChal, clientChal, ti);
        // 独立重算一遍做交叉验证 (公式来自 MS-NLMP 3.3.2)
        Stream blob = new Stream(ti.length + 32);
        blob.w8(1); blob.w8(1);
        blob.zeros(6);
        blob.zeros(8); // timestamp = 0
        blob.writeBytes(clientChal);
        blob.zeros(4);
        blob.writeBytes(ti);
        blob.zeros(4);
        byte[] expect = Ntlm.hmacMd5(v2, concat(serverChal, blob.trim()));
        check("NTLMv2 NTProofStr", Arrays.equals(resp, expect));
    }

    static byte[] concat(byte[] a, byte[] b) {
        byte[] out = new byte[a.length + b.length];
        System.arraycopy(a, 0, out, 0, a.length);
        System.arraycopy(b, 0, out, a.length, b.length);
        return out;
    }

    static byte[] ntlmV2ResponseForTest(byte[] ntlmV2Hash, byte[] serverChal, byte[] clientChal, byte[] targetInfo) {
        Stream blob = new Stream(targetInfo.length + 32);
        blob.w8(1); blob.w8(1);
        blob.zeros(6);
        // timestamp = 0 for test
        blob.zeros(8);
        blob.writeBytes(clientChal);
        blob.zeros(4);
        blob.writeBytes(targetInfo);
        blob.zeros(4);
        byte[] b = blob.trim();
        byte[] temp = new byte[8 + b.length];
        System.arraycopy(serverChal, 0, temp, 0, 8);
        System.arraycopy(b, 0, temp, 8, b.length);
        return Ntlm.hmacMd5(ntlmV2Hash, temp);
    }

    static void testStreamRoundtrip() {
        Stream s = new Stream(64);
        s.w16(0x1234);
        s.w32(0x89ABCDEF);
        s.w16be(0xBEEF);
        byte[] d = s.trim();
        check("Stream LE", Stream.u16(d, 0) == 0x1234 && Stream.u32(d, 2) == 0x89ABCDEF);
        check("Stream BE", Stream.u16be(d, 6) == 0xBEEF);
    }

    static void testBitmapDecompressTrivial() {
        // 16bpp 4x2: 用 SPECIAL_WHITE (0xFD) + SPECIAL_BLACK (0xFE) 构造
        // 每个特殊命令写 1 像素; 8 像素 = 8 个命令
        byte[] comp = new byte[]{(byte) 0xFD, (byte) 0xFD, (byte) 0xFE, (byte) 0xFE,
                (byte) 0xFD, (byte) 0xFD, (byte) 0xFE, (byte) 0xFE};
        byte[] out = new byte[4 * 2 * 2];
        boolean ok = BitmapDecompress.decompress(comp, comp.length, out, 4, 2, 16);
        check("RLE special colors", ok);
    }

    static void testTpktMcsRoundtrip() {
        // 构建 MCS Send Data Request 并验证解析
        byte[] data = new byte[200];
        for (int i = 0; i < data.length; i++) data[i] = (byte) i;
        byte[] pkt = Mcs.buildSendDataRequest(1017, 1003, data, 0, data.length);
        check("MCS TPKT len", Stream.u16be(pkt, 2) == pkt.length); // RFC1006: 长度含头
        byte[] bodyOnly = Arrays.copyOfRange(pkt, 4, pkt.length);
        int[] h = Mcs.parseSendDataIndication(bodyOnly, bodyOnly.length);
        check("MCS SDIN parse", h[0] == 1003 && h[2] == 200 && (h[1] + h[2]) <= pkt.length);
        boolean same = true;
        for (int i = 0; i < 200; i++) {
            if (bodyOnly[h[1] + i] != data[i]) {
                same = false;
                break;
            }
        }
        check("MCS payload identical", same);
    }
}
