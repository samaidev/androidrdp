package com.literdp.rdp;

import java.security.MessageDigest;

/**
 * Standard RDP security layer (RC4 128/40-bit, salted MAC).
 * Pure Java, per MS-RDPBCGR 3.1.8 / FreeRDP security.c semantics.
 */
public final class RdpSec {
    public static final int SEC_EXCHANGE_PKT = 0x0001;
    public static final int SEC_ENCRYPT = 0x0008;
    public static final int SEC_RESET_SEQNO = 0x0010;
    public static final int SEC_INFO_PKT = 0x0040;
    public static final int SEC_LICENSE_PKT = 0x0080;
    public static final int SEC_LICENSE_ENCRYPT_CS = 0x0200;
    public static final int SEC_LICENSE_ENCRYPT_SC = 0x0200;
    public static final int SEC_ENCRYPT_SC = 0x0200;

    public static final int ENCRYPTION_METHOD_40BIT = 0x00000001;
    public static final int ENCRYPTION_METHOD_128BIT = 0x00000002;
    public static final int ENCRYPTION_METHOD_56BIT = 0x00000004;
    public static final int ENCRYPTION_METHOD_FIPS = 0x00000008;

    private static final byte[] PAD1 = new byte[36]; // 36 x 0x36
    private static final byte[] PAD2 = new byte[48]; // 48 x 0x5C
    static {
        java.util.Arrays.fill(PAD1, (byte) 0x36);
        java.util.Arrays.fill(PAD2, (byte) 0x5C);
    }
    private static final byte[] SALT40 = { (byte) 0xD1, (byte) 0x26, (byte) 0x9E };

    public boolean serverMode; // 服务器方向密钥 (mock/服务端用)

    public byte[] clientRandom = new byte[32];
    public byte[] serverRandom; // from GCC server security data
    public int encryptionMethod; // chosen (server-reported)
    public int rc4KeyLen;

    public byte[] signKey() { return signKey; }

    private byte[] signKey = new byte[16];
    private byte[] decryptKey = new byte[16];
    private byte[] encryptKey = new byte[16];
    private byte[] decryptUpdateKey = new byte[16];
    private byte[] encryptUpdateKey = new byte[16];
    private Rc4 decryptRc4;
    private Rc4 encryptRc4;
    private int decryptUseCount;
    private int encryptUseCount;
    public byte[] licensingEncryptionKey = new byte[16];

    public RdpSec() {
        java.security.SecureRandom r = new java.security.SecureRandom();
        r.nextBytes(clientRandom);
    }

    private static byte[] sha1(byte[] d) {
        try { return MessageDigest.getInstance("SHA-1").digest(d); }
        catch (Exception e) { throw new RuntimeException(e); }
    }

    private static byte[] md5(byte[] d) {
        try { return MessageDigest.getInstance("MD5").digest(d); }
        catch (Exception e) { throw new RuntimeException(e); }
    }

    /** SaltedHash(Salt, Input, Salt1, Salt2) = MD5(Salt + SHA1(Input + Salt + Salt1 + Salt2)) */
    private static byte[] saltedHash(byte[] salt, byte[] input, byte[] salt1, byte[] salt2) {
        Stream s = new Stream(input.length + salt.length + salt1.length + salt2.length);
        s.writeBytes(input); s.writeBytes(salt); s.writeBytes(salt1); s.writeBytes(salt2);
        byte[] sha1d = sha1(s.trim());
        Stream m = new Stream(salt.length + sha1d.length);
        m.writeBytes(salt); m.writeBytes(sha1d);
        return md5(m.trim());
    }

    private static byte[] md5_16_32_32(byte[] in0, byte[] in1, byte[] in2) {
        Stream s = new Stream(80);
        s.writeBytes(in0, 0, 16); s.writeBytes(in1, 0, 32); s.writeBytes(in2, 0, 32);
        return md5(s.trim());
    }

    /** Establish session keys from clientRandom/serverRandom. */
    public void establishKeys() {
        byte[] premaster = new byte[48];
        System.arraycopy(clientRandom, 0, premaster, 0, 24);
        System.arraycopy(serverRandom, 0, premaster, 24, 24);
        // MasterSecret = PremasterHash('A')+'BB'+'CCC'; PremasterHash(I) = SaltedHash(Premaster, I, C, S)
        byte[] masterSecret = new byte[48];
        System.arraycopy(saltedHash(premaster, single((byte) 'A'), clientRandom, serverRandom), 0, masterSecret, 0, 16);
        System.arraycopy(saltedHash(premaster, single((byte) 'B', (byte) 'B'), clientRandom, serverRandom), 0, masterSecret, 16, 16);
        System.arraycopy(saltedHash(premaster, single((byte) 'C', (byte) 'C', (byte) 'C'), clientRandom, serverRandom), 0, masterSecret, 32, 16);
        // SessionKeyBlob = MasterHash('A')+'BB'+'CCC'; MasterHash(I) = SaltedHash(MasterSecret, I, S, C)
        byte[] blob = new byte[48];
        System.arraycopy(saltedHash(masterSecret, single((byte) 'A'), serverRandom, clientRandom), 0, blob, 0, 16);
        System.arraycopy(saltedHash(masterSecret, single((byte) 'B', (byte) 'B'), serverRandom, clientRandom), 0, blob, 16, 16);
        System.arraycopy(saltedHash(masterSecret, single((byte) 'C', (byte) 'C', (byte) 'C'), serverRandom, clientRandom), 0, blob, 32, 16);
        System.arraycopy(blob, 0, signKey, 0, 16);
        if (serverMode) {
            // 服务器: encrypt=blob[16], decrypt=blob[32]
            encryptKey = md5_16_32_32(slice(blob, 16, 16), clientRandom, serverRandom);
            decryptKey = md5_16_32_32(slice(blob, 32, 16), clientRandom, serverRandom);
        } else {
            decryptKey = md5_16_32_32(slice(blob, 16, 16), clientRandom, serverRandom);
            encryptKey = md5_16_32_32(slice(blob, 32, 16), clientRandom, serverRandom);
        }
        applyStrength();
        decryptUpdateKey = decryptKey.clone();
        encryptUpdateKey = encryptKey.clone();
        decryptRc4 = new Rc4(decryptKey);
        encryptRc4 = new Rc4(encryptKey);
        decryptUseCount = 0;
        encryptUseCount = 0;
        // LicensingEncryptionKey = MD5(blob[16..31] + clientRandom + serverRandom)
        System.arraycopy(md5_16_32_32(slice(blob, 16, 16), clientRandom, serverRandom), 0, licensingEncryptionKey, 0, 16);
    }

    private void applyStrength() {
        if (encryptionMethod == ENCRYPTION_METHOD_40BIT) {
            System.arraycopy(SALT40, 0, signKey, 0, 3);
            System.arraycopy(SALT40, 0, decryptKey, 0, 3);
            System.arraycopy(SALT40, 0, encryptKey, 0, 3);
            rc4KeyLen = 8;
        } else {
            rc4KeyLen = 16;
        }
    }

    private static byte[] single(byte... b) { return b; }
    private static byte[] slice(byte[] d, int off, int len) {
        byte[] out = new byte[len];
        System.arraycopy(d, off, out, 0, len);
        return out;
    }

    private static void keyUpdate(byte[] key, byte[] updateKey, int keyLen) {
        // SHA1(update_key + pad1 + key)
        Stream s = new Stream(updateKey.length + PAD1.length + keyLen);
        s.writeBytes(updateKey, 0, keyLen); s.writeBytes(PAD1); s.writeBytes(key, 0, keyLen);
        byte[] sh = sha1(s.trim());
        Stream m = new Stream(keyLen + PAD2.length + sh.length);
        m.writeBytes(updateKey, 0, keyLen); m.writeBytes(PAD2); m.writeBytes(sh);
        byte[] nk = md5(m.trim());
        Rc4 rc4 = new Rc4(nk);
        rc4.crypt(nk, 0, nk.length, nk, 0);
        System.arraycopy(nk, 0, key, 0, keyLen);
    }

    private static final int MAC_UPDATE_COUNT = 4096;

    public void encrypt(byte[] data, int off, int len) {
        if (encryptUseCount >= MAC_UPDATE_COUNT) {
            keyUpdate(encryptKey, encryptUpdateKey, rc4KeyLen);
            encryptRc4 = new Rc4(encryptKey);
            encryptUseCount = 0;
        }
        encryptRc4.crypt(data, off, len, data, off);
        encryptUseCount++;
    }

    public void decrypt(byte[] data, int off, int len) {
        if (decryptUseCount >= MAC_UPDATE_COUNT) {
            keyUpdate(decryptKey, decryptUpdateKey, rc4KeyLen);
            decryptRc4 = new Rc4(decryptKey);
            decryptUseCount = 0;
        }
        decryptRc4.crypt(data, off, len, data, off);
        decryptUseCount++;
    }

    /** 8-byte MAC over data using the given key (salted). */
    public byte[] macSignature(byte[] key, byte[] data, int off, int len) {
        Stream s = new Stream(key.length + PAD1.length + 4 + len);
        s.writeBytes(key, 0, rc4KeyLen);
        s.writeBytes(PAD1);
        s.w32(len);
        s.writeBytes(data, off, len);
        byte[] sh = sha1(s.trim());
        Stream m = new Stream(rc4KeyLen + PAD2.length + sh.length);
        m.writeBytes(key, 0, rc4KeyLen);
        m.writeBytes(PAD2);
        m.writeBytes(sh);
        byte[] md = md5(m.trim());
        byte[] out = new byte[8];
        System.arraycopy(md, 0, out, 0, 8);
        return out;
    }
}
