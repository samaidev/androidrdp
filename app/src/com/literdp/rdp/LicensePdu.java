package com.literdp.rdp;

import java.math.BigInteger;
import java.security.SecureRandom;

/**
 * RDP licensing (MS-RDPELE) minimal client:
 * - respond to LICENSE_REQUEST with NEW_LICENSE_REQUEST
 * - respond to PLATFORM_CHALLENGE with PLATFORM_CHALLENGE_RESPONSE
 * - handle ERROR_ALERT / NEW_LICENSE / UPGRADE_LICENSE (ignore payload)
 * Pure Java.
 */
public final class LicensePdu {
    public static final int LICENSE_REQUEST = 0x01;
    public static final int PLATFORM_CHALLENGE = 0x02;
    public static final int NEW_LICENSE = 0x03;
    public static final int UPGRADE_LICENSE = 0x04;
    public static final int LICENSE_INFO = 0x05;
    public static final int NEW_LICENSE_REQUEST = 0x06;
    public static final int PLATFORM_CHALLENGE_RESPONSE = 0x07;
    public static final int ERROR_ALERT = 0x08;

    public static final int PREAMBLE_VERSION_2_0 = 0x02;
    public static final int PREAMBLE_VERSION_3_0 = 0x03;
    public static final int EXTENDED_ERROR_MSG_SUPPORTED = 0x80;

    private final RdpSec sec;
    private byte[] serverModulus;
    private byte[] serverExponent;
    private final byte[] premaster = new byte[48];
    public byte[] macSaltKey = new byte[16];
    public byte[] licensingEncryptionKey = new byte[16];

    /** 服务器 RSA 公钥原始加密 (modexp, 无填充, rdesktop 兼容的字节序约定)。 */
    public byte[] encryptWithServerKey(byte[] plain) {
        if (serverModulus == null || serverExponent == null) return null;
        try {
            // serverModulus 已是大端 (parseServerCert 转换过), 不再反转
            java.math.BigInteger n = new java.math.BigInteger(1, serverModulus);
            java.math.BigInteger e = new java.math.BigInteger(1, reverse(serverExponent));
            java.math.BigInteger m = new java.math.BigInteger(1, reverse(plain));
            java.math.BigInteger res = m.modPow(e, n);
            byte[] be = res.toByteArray();
            int start = (be.length > 1 && be[0] == 0) ? 1 : 0;
            int blen = be.length - start;
            byte[] blob = new byte[serverModulus.length];
            for (int i = 0; i < blen && i < blob.length; i++) {
                blob[i] = be[be.length - 1 - i];
            }
            return blob;
        } catch (Exception e) {
            return null;
        }
    }

    private static byte[] reverse(byte[] d) {
        byte[] out = new byte[d.length];
        for (int i = 0; i < d.length; i++) out[i] = d[d.length - 1 - i];
        return out;
    }

    public LicensePdu(RdpSec sec, byte[] serverCert) {
        this.sec = sec;
        new SecureRandom().nextBytes(premaster);
        parseServerCert(serverCert);
        deriveKeys();
    }

    /** Parse the proprietary server certificate (version 2.0) for the RSA public key. */
    private void parseServerCert(byte[] cert) {
        if (cert == null || cert.length < 20) return;
        try {
            Stream s = new Stream(cert, cert.length);
            int version = s.u32();
            if (version == 2) {
                int sigAlg = s.u32();
                int keyAlg = s.u32();
                int keyBlobType = s.u16();
                int keyBlobLen = s.u16();
                if (keyBlobType == 0x000B && keyBlobLen > 8 && s.remaining() >= keyBlobLen) {
                    int blobStart = s.pos;
                    int magic = s.u32be();
                    int keyLen = s.u32();   // modulus length
                    s.u32();                // bitlen
                    s.u32();                // datalen
                    int exp = s.u32();
                    if (magic == 0x52534131 && keyLen > 0 && keyLen <= s.remaining()) { // "RSA1"
                        byte[] modulus = s.readBytes(keyLen);
                        // modulus is stored little-endian
                        byte[] mle = new byte[keyLen];
                        for (int i = 0; i < keyLen; i++) mle[i] = modulus[keyLen - 1 - i];
                        serverModulus = mle;
                        byte[] ex = new byte[4];
                        ex[0] = (byte) exp;
                        ex[1] = (byte) (exp >> 8);
                        ex[2] = (byte) (exp >> 16);
                        ex[3] = (byte) (exp >> 24);
                        serverExponent = ex;
                    }
                }
            }
        } catch (Exception ignored) {
        }
    }

    private void deriveKeys() {
        // Same salted-hash family as session keys but over the license premaster
        byte[] clientRandom = sec.clientRandom;
        byte[] serverRandom = sec.serverRandom;
        byte[] master = new byte[48];
        System.arraycopy(saltedHash(premaster, single('A'), clientRandom, serverRandom), 0, master, 0, 16);
        System.arraycopy(saltedHash(premaster, single('B', 'B'), clientRandom, serverRandom), 0, master, 16, 16);
        System.arraycopy(saltedHash(premaster, single('C', 'C', 'C'), clientRandom, serverRandom), 0, master, 32, 16);
        byte[] blob = new byte[48];
        System.arraycopy(saltedHash(master, single('A'), serverRandom, clientRandom), 0, blob, 0, 16);
        System.arraycopy(saltedHash(master, single('B', 'B'), serverRandom, clientRandom), 0, blob, 16, 16);
        System.arraycopy(saltedHash(master, single('C', 'C', 'C'), serverRandom, clientRandom), 0, blob, 32, 16);
        System.arraycopy(blob, 0, macSaltKey, 0, 16);
        Stream m = new Stream(80);
        m.writeBytes(blob, 16, 16);
        m.writeBytes(clientRandom);
        m.writeBytes(serverRandom);
        System.arraycopy(md5Of(m.trim()), 0, licensingEncryptionKey, 0, 16);
    }

    private static byte[] single(char... c) {
        byte[] out = new byte[c.length];
        for (int i = 0; i < c.length; i++) out[i] = (byte) c[i];
        return out;
    }

    private static byte[] md5Of(byte[] d) {
        return Ntlm.md5(d);
    }

    private static byte[] sha1Of(byte[] d) {
        return Ntlm.sha1(d);
    }

    private static byte[] saltedHash(byte[] salt, byte[] input, byte[] salt1, byte[] salt2) {
        Stream s = new Stream(input.length + salt.length + salt1.length + salt2.length);
        s.writeBytes(input);
        s.writeBytes(salt);
        s.writeBytes(salt1);
        s.writeBytes(salt2);
        byte[] sh = sha1Of(s.trim());
        Stream m = new Stream(salt.length + sh.length);
        m.writeBytes(salt);
        m.writeBytes(sh);
        return md5Of(m.trim());
    }

    /** MAC over data with the mac salt key (16-byte full MAC used in licensing). */
    public byte[] macData(byte[] data) {
        Stream s = new Stream(16 + 36 + 4 + data.length);
        s.writeBytes(macSaltKey, 0, 16);
        s.writeBytes(pad1());
        s.w32(data.length);
        s.writeBytes(data);
        byte[] sh = sha1Of(s.trim());
        Stream m = new Stream(16 + 48 + sh.length);
        m.writeBytes(macSaltKey, 0, 16);
        m.writeBytes(pad2());
        m.writeBytes(sh);
        return md5Of(m.trim());
    }

    private static byte[] P1;
    private static byte[] P2;

    private static byte[] pad1() {
        if (P1 == null) {
            P1 = new byte[36];
            java.util.Arrays.fill(P1, (byte) 0x36);
            P2 = new byte[48];
            java.util.Arrays.fill(P2, (byte) 0x5C);
        }
        return P1;
    }

    private static byte[] pad2() { return P2; }

    /** Wrap a license message with preamble. */
    public static byte[] wrap(byte bMsgType, byte flags, byte[] payload) {
        Stream s = new Stream((payload != null ? payload.length : 0) + 8);
        s.w8(bMsgType);
        s.w8(flags);
        s.w16(payload != null ? payload.length + 4 : 4);
        if (payload != null) s.writeBytes(payload);
        return s.trim();
    }

    /** Build NEW_LICENSE_REQUEST payload (after preamble). */
    public byte[] buildNewLicenseRequest(String clientName) {
        // key exchange blob: RSA-encrypt premaster with server public key (raw modexp)
        byte[] encryptedPremaster = null;
        if (serverModulus != null) {
            try {
                BigInteger m = new BigInteger(1, serverModulus);
                BigInteger e = new BigInteger(1, serverExponent);
                BigInteger v = new BigInteger(1, premaster);
                BigInteger res = v.modPow(e, m);
                byte[] out = res.toByteArray();
                byte[] padded = new byte[serverModulus.length];
                if (out.length <= padded.length) {
                    System.arraycopy(out, 0, padded, padded.length - out.length, out.length);
                    encryptedPremaster = padded;
                }
            } catch (Exception ignored) {
            }
        }
        if (encryptedPremaster == null) {
            encryptedPremaster = new byte[premaster.length];
            System.arraycopy(premaster, 0, encryptedPremaster, 0, premaster.length);
        }

        Stream s = new Stream(512);
        s.w32(2); // dwVersion
        writeBlob(s, Ntlm.utf16(clientName));      // clientName blob
        writeBlob(s, Ntlm.utf16("LITERDP-CLIENT")); // clientMachineName blob
        writeBlob(s, encryptedPremaster);          // KEY_EXCH blob
        // MACData = MAC(clientRandom + serverRandom + premaster)
        Stream mac = new Stream(32 + 32 + 48);
        mac.writeBytes(sec.clientRandom);
        mac.writeBytes(sec.serverRandom);
        mac.writeBytes(premaster);
        s.writeBytes(macData(mac.trim()));
        return s.trim();
    }

    private static void writeBlob(Stream s, byte[] data) {
        s.w32(data.length);
        s.writeBytes(data);
    }

    /** Build PLATFORM_CHALLENGE_RESPONSE payload. */
    public byte[] buildPlatformChallengeResponse(byte[] platformChallengeData) {
        // RC4-encrypt the platform challenge with the licensing encryption key
        Rc4 rc4 = new Rc4(licensingEncryptionKey);
        byte[] encryptedChallenge = rc4.crypt(platformChallengeData);
        Stream s = new Stream(encryptedChallenge.length + 64);
        // MACData(16) over (encryptedChallenge + clientRandom)
        Stream mac = new Stream(encryptedChallenge.length + 32);
        mac.writeBytes(encryptedChallenge);
        mac.writeBytes(sec.clientRandom);
        s.writeBytes(macData(mac.trim()));
        writeBlob(s, encryptedChallenge);
        byte[] mac2 = new byte[16];
        System.arraycopy(macData(sec.clientRandom), 0, mac2, 0, 16);
        s.writeBytes(mac2);
        return s.trim();
    }
}
