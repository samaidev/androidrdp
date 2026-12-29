package com.literdp.rdp;

import java.security.cert.Certificate;
import java.security.cert.X509Certificate;

import javax.net.ssl.SSLSession;
import javax.net.ssl.SSLSocket;

/**
 * CredSSP (NLA) client implementation per MS-CSSP, driven over the TLS layer.
 * TSRequest version 6 with clientNonce, SHA-256 pubkey binding, NTLMv2.
 */
public final class CredSsp {
    public static final int TS_REQUEST_VERSION = 6;

    private final String host;
    private final String user;
    private final String domain;
    private final String password;
    private final boolean trustAll;

    private Ntlm.AuthenticateResult ntlm;
    private byte[] clientNonce = new byte[32];
    private byte[] serverPublicKey;
    private int peerVersion = 0;

    public CredSsp(String host, String user, String domain, String password, boolean trustAll) {
        this.host = host;
        this.user = user;
        this.domain = domain == null ? "" : domain;
        this.password = password;
        this.trustAll = trustAll;
        Ntlm.RNG.nextBytes(clientNonce);
    }

    /** Extract the server certificate's SubjectPublicKeyInfo (DER) from the TLS session. */
    public void captureServerPublicKey(SSLSocket socket) throws java.io.IOException {
        SSLSession session = socket.getSession();
        Certificate[] certs = session.getPeerCertificates();
        X509Certificate cert = (X509Certificate) certs[0];
        try {
            // MS-CSSP 3.1.5 绑定的是 SubjectPublicKeyInfo 中的 subjectPublicKey 子字段
            // (BIT STRING 内容, 对 RSA 即 RSAPublicKey 的 DER), 不是整个 SPKI。
            byte[] spki = cert.getPublicKey().getEncoded();
            int[] top = Der.parseHeader(spki, 0, spki.length); // SEQUENCE
            int p = top[2];
            int[] alg = Der.parseHeader(spki, p, top[2] + top[1]); // AlgorithmIdentifier
            p = alg[2] + alg[1];
            int[] bits = Der.parseHeader(spki, p, top[2] + top[1]); // BIT STRING
            if (bits[0] != 0x03 || bits[1] < 1) throw new IllegalStateException("not a BIT STRING");
            serverPublicKey = new byte[bits[1] - 1]; // skip unused-bits octet
            System.arraycopy(spki, bits[2] + 1, serverPublicKey, 0, serverPublicKey.length);
        } catch (Exception e) {
            throw new java.io.IOException("cannot read server public key", e);
        }
    }

    // ---------- TSRequest encode/decode ----------
    /** Full TSRequest for the negoToken step. */
    public byte[] encodeTsRequest(byte[] negoToken, byte[] pubKeyAuth, byte[] authInfo, boolean withClientNonce) {
        // Build inner fields first to compute sizes
        int inner = 0;
        // [0] version INTEGER (EXPLICIT)
        inner += Der.sizeOfContextualExplicit(0, Der.sizeOfInteger(TS_REQUEST_VERSION));

        if (negoToken != null) {
            // NegoData ::= SEQUENCE OF NegoDataItem{ [0] OCTET STRING }
            int item = Der.sizeOf(0x30, Der.sizeOfContextualExplicit(0, Der.sizeOfOctetString(negoToken)));
            int negoData = Der.sizeOf(0x30, item);
            inner += Der.sizeOfContextualExplicit(1, negoData);
        }
        if (pubKeyAuth != null) {
            inner += Der.sizeOfContextualExplicit(3, Der.sizeOfOctetString(pubKeyAuth));
        }
        if (authInfo != null) {
            inner += Der.sizeOfContextualExplicit(2, Der.sizeOfOctetString(authInfo));
        }
        if (withClientNonce) {
            inner += Der.sizeOfContextualExplicit(5, Der.sizeOfOctetString(clientNonce));
        }
        byte[] innerBytes = new byte[Der.sizeOf(0x30, inner)];
        Stream s = new Stream(innerBytes);
        Der.writeHeader(s, 0xA0, Der.sizeOfInteger(TS_REQUEST_VERSION));
        Der.writeInteger(s, TS_REQUEST_VERSION);
        if (negoToken != null) {
            int item = Der.sizeOf(0x30, Der.sizeOfContextualExplicit(0, Der.sizeOfOctetString(negoToken)));
            int negoData = Der.sizeOf(0x30, item);
            Der.writeHeader(s, 0xA1, negoData);
            Der.writeHeader(s, 0x30, item); // SEQUENCE OF (1 item)
            Der.writeHeader(s, 0x30, Der.sizeOfContextualExplicit(0, Der.sizeOfOctetString(negoToken)));
            Der.writeHeader(s, 0xA0, Der.sizeOfOctetString(negoToken));
            Der.writeOctetString(s, negoToken);
        }
        if (pubKeyAuth != null) {
            Der.writeHeader(s, 0xA3, Der.sizeOfOctetString(pubKeyAuth));
            Der.writeOctetString(s, pubKeyAuth);
        }
        if (authInfo != null) {
            Der.writeHeader(s, 0xA2, Der.sizeOfOctetString(authInfo));
            Der.writeOctetString(s, authInfo);
        }
        if (withClientNonce) {
            Der.writeHeader(s, 0xA5, Der.sizeOfOctetString(clientNonce));
            Der.writeOctetString(s, clientNonce);
        }
        byte[] inner2 = s.trim();
        if (inner2.length != inner) throw new IllegalStateException("TSRequest size mismatch " + inner2.length + " vs " + inner);
        Stream out = new Stream(Der.sizeOf(0x30, inner) + 8);
        Der.writeHeader(out, 0x30, inner);
        out.writeBytes(inner2);
        return out.trim();
    }

    /** Parse a TSRequest; returns Object[]{version, negoToken, authInfo, pubKeyAuth}. */
    public static Object[] decodeTsRequest(byte[] data) {
        int[] top = Der.parseHeader(data, 0, data.length);
        if (top[0] != 0x30) throw new IllegalArgumentException("TSRequest not a SEQUENCE");
        Stream s = new Stream(data, top[1] + top[2]);
        s.pos = top[2];
        int version = 0;
        byte[] negoToken = null, authInfo = null, pubKeyAuth = null;
        while (s.hasMore()) {
            int[] h = Der.parseHeader(s.data, s.pos, s.length);
            s.pos = h[2] + h[1];
            int tag = h[0];
            if (tag == 0xA0 || tag == 0x02) {
                // version: [0] EXPLICIT INTEGER (some impls send bare INTEGER)
                int[] ih = (tag == 0xA0) ? Der.parseHeader(data, h[2], h[2] + h[1]) : h;
                version = 0;
                for (int i = 0; i < ih[1]; i++) version = (version << 8) | (data[ih[2] + i] & 0xFF);
            } else if (tag == 0xA1) {
                // negoTokens: SEQUENCE OF NegoDataItem; NegoDataItem SEQUENCE { [0] OCTET STRING }
                byte[] nd = new byte[h[1]];
                System.arraycopy(data, h[2], nd, 0, h[1]);
                int[] seq = Der.parseHeader(nd, 0, nd.length);
                int[] item = Der.parseHeader(nd, seq[2], seq[2] + seq[1]);
                int[] tok = Der.parseHeader(nd, item[2], item[2] + item[1]);
                int[] oct = Der.parseHeader(nd, tok[2], tok[2] + tok[1]);
                negoToken = new byte[oct[1]];
                System.arraycopy(nd, oct[2], negoToken, 0, oct[1]);
            } else if (tag == 0xA2) {
                int[] oct = Der.parseHeader(data, h[2], h[2] + h[1]);
                authInfo = new byte[oct[1]];
                System.arraycopy(data, oct[2], authInfo, 0, oct[1]);
            } else if (tag == 0xA3) {
                int[] oct = Der.parseHeader(data, h[2], h[2] + h[1]);
                pubKeyAuth = new byte[oct[1]];
                System.arraycopy(data, oct[2], pubKeyAuth, 0, oct[1]);
            } else if (tag == 0xA4) {
                // errorCode - ignore
            } else if (tag == 0xA5) {
                // clientNonce - ignore
            } else {
                // unknown - skip
            }
        }
        return new Object[]{version, negoToken, authInfo, pubKeyAuth};
    }

    // ---------- authentication flow ----------
    /** Step 1: client's first TSRequest (NTLM NEGOTIATE). Returns the negotiate message. */
    public byte[] createNegotiate() {
        int flags = Ntlm.NEGOTIATE_KEY_EXCH | Ntlm.NEGOTIATE_128 | Ntlm.NEGOTIATE_VERSION
                | Ntlm.NEGOTIATE_EXTENDED_SESSION_SECURITY | Ntlm.NEGOTIATE_ALWAYS_SIGN
                | Ntlm.NEGOTIATE_NTLM | Ntlm.NEGOTIATE_SIGN | Ntlm.NEGOTIATE_SEAL
                | Ntlm.REQUEST_TARGET | Ntlm.NEGOTIATE_UNICODE;
        byte[] msg = Ntlm.buildNegotiate(flags);
        negotiateMessage = msg;
        return msg;
    }

    private byte[] negotiateMessage;

    /** Step 2: consume server challenge TSRequest. */
    public void processChallenge(byte[] tsRequest) {
        Object[] r = decodeTsRequest(tsRequest);
        peerVersion = (Integer) r[0];
        byte[] ntlmChallengeMsg = (byte[]) r[1];
        if (ntlmChallengeMsg == null) throw new IllegalArgumentException("no challenge token");
        Ntlm.Challenge ch = new Ntlm.Challenge().parse(ntlmChallengeMsg);
        challengeMessage = ntlmChallengeMsg;
        byte[] clientChallenge = new byte[8];
        byte[] dummyNonce = new byte[32];
        Ntlm.RNG.nextBytes(clientChallenge);
        int negoFlags = Ntlm.NEGOTIATE_KEY_EXCH | Ntlm.NEGOTIATE_128 | Ntlm.NEGOTIATE_VERSION
                | Ntlm.NEGOTIATE_EXTENDED_SESSION_SECURITY | Ntlm.NEGOTIATE_ALWAYS_SIGN
                | Ntlm.NEGOTIATE_NTLM | Ntlm.NEGOTIATE_SIGN | Ntlm.NEGOTIATE_SEAL
                | Ntlm.REQUEST_TARGET | Ntlm.NEGOTIATE_UNICODE;
        ntlm = Ntlm.buildAuthenticate(user, domain, password, ntlmChallengeMsg, ch,
                clientChallenge, dummyNonce, TS_REQUEST_VERSION, negoFlags, negotiateMessage);
    }

    /**
     * Step 3: client's final TSRequest: AUTHENTICATE negoToken + sealed pubKeyAuth.
     * Returns {fullTsRequest, authInfoTsRequest}.
     */
    public byte[][] createFinalRequests() {
        byte[] pubKeyAuth = sealPubKeyHash();
        byte[] tsRequest = encodeTsRequest(ntlm.message, pubKeyAuth, null, true);
        return new byte[][]{tsRequest, null};
    }

    private byte[] challengeMessage;

    private byte[] sealPubKeyHash() {
        // SHA256(ClientServerHashMagic || clientNonce || serverPublicKey)
        byte[] magic = bytes("CredSSP Client-To-Server Binding Hash\0");
        Stream hs = new Stream(magic.length + clientNonce.length + serverPublicKey.length);
        hs.writeBytes(magic);
        hs.writeBytes(clientNonce);
        hs.writeBytes(serverPublicKey);
        byte[] hash = Ntlm.digest("SHA-256", hs.trim());
        byte[] sealed = Ntlm.seal(ntlm, hash);
        return sealed;
    }

    /** Step 4: verify server's pubKeyAuth echo, then build authInfo TSRequest. */
    public byte[] createAuthInfo(byte[] serverTsRequest) {
        Object[] r = decodeTsRequest(serverTsRequest);
        byte[] serverPubKeyAuth = (byte[]) r[3];
        if (serverPubKeyAuth == null) throw new IllegalArgumentException("no pubKeyAuth echo");
        // verify: unseal -> sha256(ServerClientHashMagic || clientNonce || serverPublicKey)
        byte[] hash = Ntlm.unseal(ntlm, serverPubKeyAuth);
        byte[] magic = bytes("CredSSP Server-To-Client Binding Hash\0");
        Stream hs = new Stream(magic.length + clientNonce.length + serverPublicKey.length);
        hs.writeBytes(magic);
        hs.writeBytes(clientNonce);
        hs.writeBytes(serverPublicKey);
        byte[] expected = Ntlm.digest("SHA-256", hs.trim());
        if (hash.length != expected.length) {
            throw new IllegalStateException("pubKeyAuth echo length mismatch");
        }
        for (int i = 0; i < expected.length; i++) {
            if (hash[i] != expected[i]) {
                throw new IllegalStateException("pubKeyAuth echo mismatch (possible MITM)");
            }
        }
        // authInfo = seal(TSCredentials)
        byte[] creds = buildTsCredentials();
        byte[] sealed = Ntlm.seal(ntlm, creds);
        return encodeTsRequest(null, null, sealed, false);
    }

    private byte[] buildTsCredentials() {
        // TSCredentials ::= SEQUENCE { credType [0] INTEGER (1), credentials [1] TSPasswordCreds }
        byte[] dom = utf16Bytes(domain);
        byte[] usr = utf16Bytes(user);
        byte[] pwd = utf16Bytes(password == null ? "" : password);

        // TSPasswordCreds ::= SEQUENCE { domainName [0], userName [1], password [2] }
        int inner = Der.sizeOfContextualExplicit(0, Der.sizeOfOctetString(dom))
                + Der.sizeOfContextualExplicit(1, Der.sizeOfOctetString(usr))
                + Der.sizeOfContextualExplicit(2, Der.sizeOfOctetString(pwd));
        byte[] tsp = new byte[Der.sizeOf(0x30, inner)];
        Stream s = new Stream(tsp);
        Der.writeHeader(s, 0x30, inner);
        Der.writeHeader(s, 0xA0, Der.sizeOfOctetString(dom)); Der.writeOctetString(s, dom);
        Der.writeHeader(s, 0xA1, Der.sizeOfOctetString(usr)); Der.writeOctetString(s, usr);
        Der.writeHeader(s, 0xA2, Der.sizeOfOctetString(pwd)); Der.writeOctetString(s, pwd);
        byte[] tspass = s.trim();

        // TSCredentials
        int inner2 = Der.sizeOfContextualExplicit(0, Der.sizeOfInteger(1))
                + Der.sizeOfContextualExplicit(1, Der.sizeOfOctetString(tspass));
        byte[] ts = new byte[Der.sizeOf(0x30, inner2)];
        Stream s2 = new Stream(ts);
        Der.writeHeader(s2, 0x30, inner2);
        Der.writeHeader(s2, 0xA0, Der.sizeOfInteger(1)); Der.writeInteger(s2, 1);
        Der.writeHeader(s2, 0xA1, Der.sizeOfOctetString(tspass)); Der.writeOctetString(s2, tspass);
        return s2.trim();
    }

    private static byte[] utf16Bytes(String s) {
        return Ntlm.utf16(s);
    }

    private static byte[] bytes(String s) {
        return s.getBytes(java.nio.charset.StandardCharsets.ISO_8859_1);
    }
}
