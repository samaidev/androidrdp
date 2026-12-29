package com.literdp.rdp;

import java.security.MessageDigest;
import java.security.SecureRandom;

/**
 * NTLMv2 authentication message construction + signing/sealing
 * (subset used by CredSSP/NLA). Pure Java.
 *
 * Based on MS-NLMP algorithms.
 */
public final class Ntlm {
    // NTLMSSP flags
    public static final int NEGOTIATE_56 = 0x80000000;
    public static final int NEGOTIATE_KEY_EXCH = 0x40000000;
    public static final int NEGOTIATE_128 = 0x20000000;
    public static final int NEGOTIATE_VERSION = 0x02000000;
    public static final int NEGOTIATE_TARGET_INFO = 0x00800000;
    public static final int NEGOTIATE_EXTENDED_SESSION_SECURITY = 0x00080000;
    public static final int NEGOTIATE_ALWAYS_SIGN = 0x00008000;
    public static final int NEGOTIATE_NTLM = 0x00000200;
    public static final int NEGOTIATE_SIGN = 0x00000010;
    public static final int NEGOTIATE_SEAL = 0x00000020;
    public static final int REQUEST_TARGET = 0x00000004;
    public static final int NEGOTIATE_UNICODE = 0x00000001;

    private static final byte[] CLIENT_SIGN_MAGIC =
            bytes("session key to client-to-server signing key magic constant\0");
    private static final byte[] SERVER_SIGN_MAGIC =
            bytes("session key to server-to-client signing key magic constant\0");
    private static final byte[] CLIENT_SEAL_MAGIC =
            bytes("session key to client-to-server sealing key magic constant\0");
    private static final byte[] SERVER_SEAL_MAGIC =
            bytes("session key to server-to-client sealing key magic constant\0");

    private static byte[] bytes(String s) {
        return s.getBytes(java.nio.charset.StandardCharsets.ISO_8859_1);
    }

    // ---------- crypto helpers ----------
    public static byte[] md5(byte[] data) {
        return digest("MD5", data);
    }

    public static byte[] sha1(byte[] data) {
        return digest("SHA-1", data);
    }

    public static byte[] digest(String alg, byte[] data) {
        try {
            return MessageDigest.getInstance(alg).digest(data);
        } catch (Exception e) {
            throw new RuntimeException("digest " + alg + " failed", e);
        }
    }

    public static byte[] hmacMd5(byte[] key, byte[] data) {
        try {
            javax.crypto.Mac mac = javax.crypto.Mac.getInstance("HmacMD5");
            mac.init(new javax.crypto.spec.SecretKeySpec(key, "HmacMD5"));
            return mac.doFinal(data);
        } catch (Exception e) {
            throw new RuntimeException("hmac-md5 failed", e);
        }
    }

    public static byte[] utf16(String s) {
        return s.getBytes(java.nio.charset.StandardCharsets.UTF_16LE);
    }

    public static byte[] ntHash(String password) {
        return Md4.digest(utf16(password));
    }

    /** NTOWFv2: HMAC-MD5(NTLMHash, UPPER(user) + domain) */
    public static byte[] ntV2Hash(String user, String domain, String password) {
        String dom = domain == null ? "" : domain;
        byte[] id = utf16(user.toUpperCase() + dom);
        return hmacMd5(ntHash(password), id);
    }

    public static SecureRandom RNG = new SecureRandom();

    // ---------- message building ----------
    /**
     * Build the NTLM NEGOTIATE message (type 1).
     */
    public static byte[] buildNegotiate(int flags) {
        Stream s = new Stream(64);
        s.writeBytes(new byte[]{'N', 'T', 'L', 'M', 'S', 'S', 'P', 0});
        s.w32(1); // type 1
        s.w32(flags);
        // DomainNameFields: Len(2) MaxLen(2) Offset(4)
        s.w16(0); s.w16(0); s.w32(0);
        // WorkstationFields: Len(2) MaxLen(2) Offset(4)
        s.w16(0); s.w16(0); s.w32(0);
        if ((flags & NEGOTIATE_VERSION) != 0) {
            // Version: Major(1) Minor(1) Build(2) Reserved(3) NTLMRevision(1)
            s.w8(10); s.w8(0); s.w16(19041); s.zeros(3); s.w8(15);
        }
        return s.trim();
    }

    /** Parse the CHALLENGE (type 2) message. Returns fields as arrays. */
    public static final class Challenge {
        public int flags;
        public byte[] serverChallenge = new byte[8];
        public byte[] targetInfo; // AV_PAIRS block or null

        public Challenge parse(byte[] m) {
            Stream s = new Stream(m);
            s.skip(8); // signature
            int type = s.u32();
            if (type != 2) throw new IllegalArgumentException("not a challenge message");
            s.skip(8); // target name fields
            flags = s.u32();
            s.copyInto(serverChallenge, 0, 8);
            s.skip(8); // reserved
            int tiLen = s.u16(); s.skip(2); int tiOff = s.u32();
            targetInfo = (tiLen > 0) ? copyOfRange(m, tiOff, tiOff + tiLen) : null;
            return this;
        }

        public byte[] getAv(int avId) {
            if (targetInfo == null) return null;
            int p = 0;
            while (p + 4 <= targetInfo.length) {
                int id = Stream.u16(targetInfo, p);
                int len = Stream.u16(targetInfo, p + 2);
                if (id == 0) break; // MsvAvEOL
                if (id == avId) return copyOfRange(targetInfo, p + 4, p + 4 + len);
                p += 4 + len;
            }
            return null;
        }
    }

    public static final int AV_EOL = 0;
    public static final int AV_NB_COMPUTER_NAME = 1;
    public static final int AV_NB_DOMAIN_NAME = 2;
    public static final int AV_DNS_COMPUTER_NAME = 3;
    public static final int AV_DNS_DOMAIN_NAME = 4;
    public static final int AV_DNS_TREE_NAME = 5;
    public static final int AV_FLAGS = 6;
    public static final int AV_TIMESTAMP = 7;
    public static final int AV_SINGLE_HOST = 8;
    public static final int AV_TARGET_NAME = 9;
    public static final int AV_CHANNEL_BINDINGS = 10;

    /**
     * Compute NTLMv2 responses and build the AUTHENTICATE (type 3) message.
     *
     * @return AuthenticateResult with sign/seal keys and the raw message bytes.
     */
    public static final class AuthenticateResult {
        public byte[] message;
        public byte[] clientSealingKey;
        public byte[] serverSealingKey;
        public byte[] clientSigningKey;
        public byte[] serverSigningKey;
        public Rc4 clientSealRc4;   // continuous RC4 state for sealing (send)
        public Rc4 serverSealRc4;   // continuous RC4 state for unsealing (recv)
        public int sendSeqNum = 0;
        public int recvSeqNum = 0;
        public int flags;           // 协商后的 NTLMSSP flags (判断 KEY_EXCH)
    }

    public static AuthenticateResult buildAuthenticate(
            String user, String domain, String password,
            byte[] challengeMsg, Challenge challenge, byte[] clientChallenge, byte[] clientNonce,
            int version, int negotiateFlagsIn, byte[] negotiateMsg) {
        byte[] ntlmV2Hash = ntV2Hash(user, domain, password);
        byte[] serverChallenge = challenge.serverChallenge;
        byte[] targetInfo = challenge.targetInfo;

        // timestamp: prefer AV_TIMESTAMP from the challenge
        byte[] timestamp = challenge.getAv(AV_TIMESTAMP);
        if (timestamp == null || timestamp.length != 8) {
            timestamp = currentFileTime();
        }

        // Build NTLMv2 blob
        Stream blob = new Stream(targetInfo != null ? targetInfo.length + 32 : 64);
        blob.w8(1); // RespType
        blob.w8(1); // HighRespType
        blob.zeros(6); // reserved
        blob.writeBytes(timestamp, 0, 8);
        blob.writeBytes(clientChallenge, 0, 8);
        blob.zeros(4); // reserved
        if (targetInfo != null) blob.writeBytes(targetInfo);
        blob.zeros(4);
        byte[] blobBytes = blob.trim();

        byte[] tempChal = new byte[8 + blobBytes.length];
        System.arraycopy(serverChallenge, 0, tempChal, 0, 8);
        System.arraycopy(blobBytes, 0, tempChal, 8, blobBytes.length);
        byte[] ntProof = hmacMd5(ntlmV2Hash, tempChal);

        byte[] ntResponse = new byte[16 + blobBytes.length];
        System.arraycopy(ntProof, 0, ntResponse, 0, 16);
        System.arraycopy(blobBytes, 0, ntResponse, 16, blobBytes.length);

        // LMv2: hmac(ntlmv2hash, serverChal + clientChal) + clientChal
        byte[] lv = new byte[16];
        System.arraycopy(serverChallenge, 0, lv, 0, 8);
        System.arraycopy(clientChallenge, 0, lv, 8, 8);
        byte[] lmResponse = new byte[24];
        System.arraycopy(hmacMd5(ntlmV2Hash, lv), 0, lmResponse, 0, 16);
        System.arraycopy(clientChallenge, 0, lmResponse, 16, 8);

        // Session base key
        byte[] sessionBaseKey = hmacMd5(ntlmV2Hash, ntProof);

        // Key exchange
        int flags = challenge.flags;
        int negFlags = negotiateFlagsIn;
        boolean keyExch = (flags & NEGOTIATE_KEY_EXCH) != 0;
        byte[] exportedSessionKey = sessionBaseKey;
        byte[] randomSessionKey = new byte[16];
        RNG.nextBytes(randomSessionKey);
        byte[] encryptedRandomSessionKey = null;
        if (keyExch) {
            encryptedRandomSessionKey = new Rc4(sessionBaseKey).crypt(randomSessionKey);
            exportedSessionKey = randomSessionKey;
        } else {
            randomSessionKey = sessionBaseKey;
        }

        // Assemble AUTHENTICATE message
        byte[] dom = utf16(domain == null ? "" : domain);
        byte[] usr = utf16(user);
        byte[] workstation = utf16("LITERDP-CLIENT");
        boolean useMic = true;
        boolean sendVersion = (negFlags & NEGOTIATE_VERSION) != 0;

        int offset = 64; // 12 header + 48 fields + 4 flags
        if (sendVersion) offset += 8;
        if (useMic) offset += 16;

        int domOff = offset, usrOff = domOff + dom.length, wsOff = usrOff + usr.length;
        int lmOff = wsOff + workstation.length, ntOff = lmOff + lmResponse.length;
        int keyOff = ntOff + ntResponse.length;
        int total = keyOff + (encryptedRandomSessionKey != null ? 16 : 0);

        Stream m = new Stream(total + 32);
        m.writeBytes(new byte[]{'N', 'T', 'L', 'M', 'S', 'S', 'P', 0});
        m.w32(3); // type 3
        wField(m, lmResponse.length, lmOff);
        wField(m, ntResponse.length, ntOff);
        wField(m, dom.length, domOff);
        wField(m, usr.length, usrOff);
        wField(m, workstation.length, wsOff);
        wField(m, encryptedRandomSessionKey != null ? 16 : 0, keyOff);
        int f = negFlags
                | NEGOTIATE_128 | NEGOTIATE_EXTENDED_SESSION_SECURITY | NEGOTIATE_ALWAYS_SIGN
                | NEGOTIATE_NTLM | NEGOTIATE_SIGN | NEGOTIATE_SEAL | NEGOTIATE_UNICODE
                | REQUEST_TARGET;
        if (keyExch) f |= NEGOTIATE_KEY_EXCH;
        if (sendVersion) f |= NEGOTIATE_VERSION;
        if (useMic) f |= NEGOTIATE_TARGET_INFO;
        if (dom.length > 0) f |= 0x00001000; // DOMAIN_SUPPLIED
        if (workstation.length > 0) f |= 0x00002000; // WORKSTATION_SUPPLIED
        m.w32(f);
        int micPos = 0;
        if (sendVersion) {
            // Version: Major(1) Minor(1) Build(2) Reserved(3) NTLMRevision(1)
            m.w8(10); m.w8(0); m.w16(19041);
            m.zeros(3); m.w8(15);
        }
        if (useMic) {
            micPos = m.pos;
            m.zeros(16);
        }
        m.writeBytes(dom); m.writeBytes(usr); m.writeBytes(workstation);
        m.writeBytes(lmResponse); m.writeBytes(ntResponse);
        if (encryptedRandomSessionKey != null) m.writeBytes(encryptedRandomSessionKey);
        byte[] message = m.trim();

        // MIC over negotiate||challenge||authenticate(zeroed mic)
        if (useMic) {
            byte[] concat = new byte[negotiateMsg.length + challengeMsg.length + message.length];
            System.arraycopy(negotiateMsg, 0, concat, 0, negotiateMsg.length);
            System.arraycopy(challengeMsg, 0, concat, negotiateMsg.length, challengeMsg.length);
            System.arraycopy(message, 0, concat, negotiateMsg.length + challengeMsg.length, message.length);
            byte[] mic = hmacMd5(exportedSessionKey, concat);
            System.arraycopy(mic, 0, message, micPos, 16);
        }

        AuthenticateResult r = new AuthenticateResult();
        r.message = message;
        r.flags = f;
        r.clientSigningKey = md5(concat(exportedSessionKey, CLIENT_SIGN_MAGIC));
        r.serverSigningKey = md5(concat(exportedSessionKey, SERVER_SIGN_MAGIC));
        r.clientSealingKey = md5(concat(exportedSessionKey, CLIENT_SEAL_MAGIC));
        r.serverSealingKey = md5(concat(exportedSessionKey, SERVER_SEAL_MAGIC));
        r.clientSealRc4 = new Rc4(r.clientSealingKey);
        r.serverSealRc4 = new Rc4(r.serverSealingKey);
        return r;
    }

    private static void wField(Stream m, int len, int off) {
        m.w16(len); m.w16(len); m.w32(off);
    }

    private static byte[] concat(byte[] a, byte[] b) {
        byte[] out = new byte[a.length + b.length];
        System.arraycopy(a, 0, out, 0, a.length);
        System.arraycopy(b, 0, out, a.length, b.length);
        return out;
    }

    /** NTLM SEAL MAC + payload. Returns [mac || ciphertext]. */
    public static byte[] seal(AuthenticateResult r, byte[] plaintext) {
        // MS-NLMP 3.4.3/3.4.4: 先用 RC4 流加密明文(SealState), 再用同一流的后续 8 字节加密 checksum
        // (仅当协商了 NEGOTIATE_KEY_EXCH, CredSSP 与 Windows 均如此)。
        byte[] cipher = r.clientSealRc4.crypt(plaintext);
        byte[] tmp = new byte[4 + plaintext.length];
        tmp[0] = (byte) (r.sendSeqNum & 0xFF);
        tmp[1] = (byte) ((r.sendSeqNum >> 8) & 0xFF);
        tmp[2] = (byte) ((r.sendSeqNum >> 16) & 0xFF);
        tmp[3] = (byte) ((r.sendSeqNum >> 24) & 0xFF);
        System.arraycopy(plaintext, 0, tmp, 4, plaintext.length);
        byte[] cksum = hmacMd5(r.clientSigningKey, tmp);
        byte[] ck8 = new byte[8];
        System.arraycopy(cksum, 0, ck8, 0, 8);
        if ((r.flags & NEGOTIATE_KEY_EXCH) != 0) {
            ck8 = r.clientSealRc4.crypt(ck8);
        }
        byte[] out = new byte[16 + cipher.length];
        out[0] = 0x01; out[1] = 0x00; out[2] = 0x00; out[3] = 0x00; // version 1
        System.arraycopy(ck8, 0, out, 4, 8);
        out[12] = (byte) (r.sendSeqNum & 0xFF);
        out[13] = (byte) ((r.sendSeqNum >> 8) & 0xFF);
        out[14] = (byte) ((r.sendSeqNum >> 16) & 0xFF);
        out[15] = (byte) ((r.sendSeqNum >> 24) & 0xFF);
        System.arraycopy(cipher, 0, out, 16, cipher.length);
        r.sendSeqNum++;
        return out;
    }

    /** Unseal a server message: returns the plaintext (8-byte MAC consumed). */
    public static byte[] unseal(AuthenticateResult r, byte[] sealed) {
        byte[] cipher = new byte[sealed.length - 16];
        System.arraycopy(sealed, 16, cipher, 0, cipher.length);
        return r.serverSealRc4.crypt(cipher);
    }

    public static byte[] currentFileTime() {
        // Windows FILETIME: 100ns ticks since 1601-01-01
        long now = System.currentTimeMillis() + 11644473600000L;
        long t = now * 10000L;
        byte[] out = new byte[8];
        for (int i = 0; i < 8; i++) out[i] = (byte) (t >>> (8 * i));
        return out;
    }

    private static byte[] copyOfRange(byte[] src, int from, int to) {
        byte[] out = new byte[Math.max(0, to - from)];
        System.arraycopy(src, from, out, 0, out.length);
        return out;
    }
}
