package com.literdp.rdp;

/**
 * GCC (T.124) Conference Create Request/Response data blocks for RDP.
 * Pure Java.
 */
public final class Gcc {
    // client data block types
    public static final int CS_CORE = 0xC001;
    public static final int CS_SECURITY = 0xC002;
    public static final int CS_NET = 0xC003;
    public static final int CS_CLUSTER = 0xC004;
    // server data block types
    public static final int SC_CORE = 0x0C01;
    public static final int SC_SECURITY = 0x0C02;
    public static final int SC_NET = 0x0C03;

    public static final int PROTOCOL_RDP = 0x00000000;
    public static final int PROTOCOL_SSL = 0x00000001;
    public static final int PROTOCOL_HYBRID = 0x00000002;
    public static final int PROTOCOL_RDSTLS = 0x00000004;
    public static final int PROTOCOL_HYBRID_EX = 0x00000008;

    public static final int RNS_UD_CS_SUPPORT_ERRINFO_PDU = 0x0001;
    public static final int RNS_UD_CS_WANT_32BPP_SESSION = 0x0002;
    public static final int RNS_UD_CS_SUPPORT_STATUSINFO_PDU = 0x0004;

    public static final int RDP_VERSION_5_PLUS = 0x00080004;

    /** Result of parsing the server GCC response. */
    public static final class ServerGcc {
        public int serverVersion;
        public int encryptionMethod;
        public int encryptionLevel;
        public byte[] serverRandom;
        public byte[] serverCert; // raw certificate blob
        public int ioChannelId = 1003;
        public int channelCount;
        public String[] channelNames;
        public int[] channelOptions;
    }

    /** Build the full GCC Conference Create Request (PER-encoded, inside MCS userData). */
    public static byte[] writeConferenceCreateRequest(byte[] userDataBlocks) {
        Stream s = new Stream(userDataBlocks.length + 64);
        // ConnectData
        perWriteChoice(s, 0);
        perWriteObjectIdentifier(s);
        // connectPDU length = userData length + 14
        s.w16be(userDataBlocks.length + 14);
        // ConnectGCCPDU
        perWriteChoice(s, 0);
        perWriteSelection(s, 0x08);
        // conferenceName numeric "1"
        s.w8(0x10); // length 1 + '1'
        s.w8('1');
        s.w8(0); // padding
        // UserData: one set, choice 0xC0 (h221NonStandard)
        s.w8(0x01); // number of sets
        s.w8(0xC0); // choice
        s.writeBytes(new byte[]{'D', 'u', 'c', 'a'}); // h221 key, client-to-server
        // userData octet string with 0 length prefix
        perWriteOctetString(s, userDataBlocks, 0);
        return s.trim();
    }

    /** Parse the server GCC Connect Response userData (ConferenceCreateResponse). */
    public static byte[] readConferenceCreateResponse(Stream s) {
        // ConnectGCCPDU: choice 0 (conferenceCreateResponse), then statusCode etc.
        // Simplified PER parse: skip choice, result, number-of-sets, h221 key "McDn"
        s.skip(1); // choice
        s.skip(1); // result
        s.skip(1); // number of sets
        s.skip(4); // h221NonStandard "McDn"
        int len = s.u16(); // userData length (0-prefixed octet string)
        if ((len & 0x8000) != 0) len = s.u16(); // long form
        return s.readBytes(len);
    }

    /** Write the array of client data blocks. */
    public static byte[] writeClientDataBlocks(int width, int height, int colorDepth,
                                               String clientName, int selectedProtocol,
                                               int channelCount, String[] channelNames, int[] channelOptions) {
        Stream s = new Stream(512);
        writeClientCoreData(s, width, height, colorDepth, clientName, selectedProtocol);
        writeClientClusterData(s);
        writeClientSecurityData(s, selectedProtocol);
        writeClientNetworkData(s, channelCount, channelNames, channelOptions);
        return s.trim();
    }

    private static void writeBlockHeader(Stream s, int type, int len) {
        s.w16(type);
        s.w16(len + 4);
    }

    private static void writeClientCoreData(Stream s, int width, int height, int colorDepth,
                                            String clientName, int selectedProtocol) {
        int start = s.pos;
        writeBlockHeader(s, CS_CORE, 216);
        s.w32(RDP_VERSION_5_PLUS);       // version
        s.w16(width);                    // desktopWidth
        s.w16(height);                   // desktopHeight
        s.w16(0x0100);                   // colorDepth (8bpp, ignored)
        s.w16(0x0400);                   // SASSequence (Ctrl+Alt+Del sequence)
        s.w32(0x00000409);               // keyboardLayout (en-US)
        s.w32(2600);                     // clientBuild
        // clientName: 32 bytes UTF-16 null-terminated, max 15 chars
        byte[] name = Ntlm.utf16(clientName == null ? "" : clientName);
        if (name.length > 30) name = Ntlm.utf16((clientName.substring(0, 15)));
        s.writeBytes(name);
        s.zeros(32 - name.length);
        s.w32(4);                        // keyboardType (4 = IBM enhanced 101/102)
        s.w32(0);                        // keyboardSubType
        s.w32(12);                       // keyboardFunctionKeys
        s.zeros(64);                     // imeFileName
        s.w16(0x0100);                   // postBeta2ColorDepth (8bpp)
        s.w16(1);                        // clientProductID
        s.w32(0);                        // serialNumber
        s.w16(colorDepth);               // highColorDepth
        s.w16(colorDepth >= 32 ? 0x000F : (colorDepth >= 24 ? 0x0007 : 0x0003)); // supportedColorDepths
        s.w16(RNS_UD_CS_SUPPORT_ERRINFO_PDU | (colorDepth >= 32 ? RNS_UD_CS_WANT_32BPP_SESSION : 0)); // earlyCapabilityFlags
        s.zeros(64);                     // clientDigProductId
        s.w8(1);                         // connectionType (1 = modem? 7 = high speed LAN)
        s.w8(0);                         // pad1octet
        s.w32(selectedProtocol);         // serverSelectedProtocol
        s.w32(0);                        // desktopPhysicalWidth
        s.w32(0);                        // desktopPhysicalHeight
        s.w16(0);                        // desktopOrientation
        s.w32(100);                      // desktopScaleFactor
        s.w32(100);                      // deviceScaleFactor
        int len = s.pos - start - 4;
        Stream.w16At(s.data, start + 2, len + 4);
    }

    private static void writeClientClusterData(Stream s) {
        int start = s.pos;
        writeBlockHeader(s, CS_CLUSTER, 8);
        s.w32(0x0000000B); // REDIRECTION_SUPPORTED | REDIRECTION_VERSION3
        s.w32(0);          // RedirectedSessionId
        Stream.w16At(s.data, start + 2, s.pos - start);
    }

    private static void writeClientSecurityData(Stream s, int selectedProtocol) {
        int start = s.pos;
        writeBlockHeader(s, CS_SECURITY, 12);
        if (selectedProtocol == PROTOCOL_RDP) {
            s.w32(RdpSec.ENCRYPTION_METHOD_40BIT | RdpSec.ENCRYPTION_METHOD_128BIT
                  | RdpSec.ENCRYPTION_METHOD_56BIT); // encryptionMethods
            s.w32(0); // extEncryptionMethods
        } else {
            s.w32(0); // no standard RDP encryption (TLS/NLA)
            s.w32(0);
        }
        Stream.w16At(s.data, start + 2, s.pos - start);
    }

    private static void writeClientNetworkData(Stream s, int channelCount,
                                               String[] channelNames, int[] channelOptions) {
        int start = s.pos;
        writeBlockHeader(s, CS_NET, 5 + channelCount * 12);
        s.w16(channelCount);
        for (int i = 0; i < channelCount; i++) {
            byte[] name = new byte[8];
            byte[] nb = (channelNames[i]).getBytes(java.nio.charset.StandardCharsets.ISO_8859_1);
            System.arraycopy(nb, 0, name, 0, Math.min(7, nb.length));
            s.writeBytes(name);
            s.w32(channelOptions[i]);
        }
        Stream.w16At(s.data, start + 2, s.pos - start);
    }

    /** Parse server data blocks. Returns parsed ServerGcc. */
    public static ServerGcc readServerDataBlocks(byte[] data, int len) {
        ServerGcc g = new ServerGcc();
        Stream s = new Stream(data, len);
        while (s.remaining() >= 4) {
            int type = s.u16();
            int blockLen = s.u16();
            int body = blockLen - 4;
            if (body < 0 || s.remaining() < body) break;
            int endPos = s.pos + body;
            if (type == SC_CORE) {
                g.serverVersion = s.u32();
                if (s.pos + 4 <= endPos) s.u32(); // clientRequestedProtocols
                if (s.pos + 4 <= endPos) s.u32(); // earlyCapabilityFlags
            } else if (type == SC_SECURITY) {
                g.encryptionMethod = s.u32();
                g.encryptionLevel = s.u32();
                if (g.encryptionMethod != 0 && g.encryptionLevel != 0 && s.remaining() >= 36) {
                    g.serverRandom = s.readBytes(32);
                    int certLen = s.u32();
                    if (certLen > 0 && certLen <= s.remaining()) {
                        g.serverCert = s.readBytes(certLen);
                    }
                }
            } else if (type == SC_NET) {
                g.ioChannelId = s.u16();
                int count = s.u16();
                g.channelCount = count;
                g.channelNames = new String[count];
                g.channelOptions = new int[count];
                for (int i = 0; i < count; i++) {
                    byte[] name = s.readBytes(8);
                    int e = 0;
                    while (e < 8 && name[e] != 0) e++;
                    g.channelNames[i] = new String(name, 0, e, java.nio.charset.StandardCharsets.ISO_8859_1);
                    g.channelOptions[i] = s.u32();
                }
            }
            s.seek(Math.min(endPos, s.length));
        }
        return g;
    }

    // ---------- PER helpers ----------
    private static void perWriteChoice(Stream s, int v) { s.w8(v); }
    private static void perWriteSelection(Stream s, int v) { s.w8(v); }

    private static void perWriteObjectIdentifier(Stream s) {
        // ITU-T T.124 (02/98) OID: 0.0.20.124.0.1? encoded: 0x00 0x05 0x00 0x14 0x7C 0x00 0x01
        s.w8(0x00); // length 0? actually: (0) length of first two arcs packed
        s.w8(0x05);
        s.w16be(0x0014);
        s.w8(0x7C);
        s.w16be(0x0001);
    }

    private static void perWriteOctetString(Stream s, byte[] data, int minLength) {
        int len = data.length;
        if (len < 128 && len >= minLength) {
            s.w8(len); // short form, no bit count prefix
        } else {
            s.w16be(len | 0x8000);
        }
        s.writeBytes(data);
    }
}
