package com.literdp.rdp;

import android.media.AudioFormat;
import android.media.AudioManager;
import android.media.AudioTrack;

import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/**
 * MS-RDPEA 音频重定向 (rdpsnd 静态虚拟通道)。
 *
 * 协议流程:
 *   Server -> SNDC_FORMATS      服务端列出可用音频格式
 *   Client -> SNDC_FORMATS      客户端回复支持的 PCM 格式 (16bit PCM, 优先 44100 立体声)
 *   Client -> SNDC_QUALITYMODE  服务端版本 >= Win7 时回复音质模式
 *   Server -> SNDC_TRAINING     训练包, 客户端原样回显时间戳/包大小
 *   Server -> SNDC_WAVE2(Win8+) 或 SNDC_WAVE(WaveInfo + Wave) 音频块, 客户端确认 (SNDC_WAVECONFIRM)
 *
 * 播放: 独立音频线程 + ArrayBlockingQueue, 不阻塞 RDP 读线程; AudioTrack 使用 STREAM_MUSIC,
 * 电视遥控器/系统音量可直接调节。后台会话可关闭播放 (仍正常确认, 避免服务端积压/断音)。
 */
final class RdpSnd {
    interface Sender {
        void send(byte[] pdu);
    }

    private static final int SNDC_CLOSE = 1;
    private static final int SNDC_WAVE = 2;
    private static final int SNDC_SETVOLUME = 3;
    private static final int SNDC_WAVECONFIRM = 5;
    private static final int SNDC_TRAINING = 6;
    private static final int SNDC_FORMATS = 7;
    private static final int SNDC_QUALITYMODE = 12;
    private static final int SNDC_WAVE2 = 13;

    private static final int TSSNDCAPS_ALIVE = 1;
    private static final int TSSNDCAPS_VOLUME = 2;
    private static final int HIGH_QUALITY = 2;
    /** 与 FreeRDP 一致, 上报 Win8 (8) 版本; 服务端会优先使用单包 Wave2。 */
    private static final int CHANNEL_VERSION_WIN_MAX = 8;

    private static final int WAVE_FORMAT_PCM = 1;

    // 选择后的服务端格式 (同时作为客户端唯一提供的格式, wFormatNo 恒为 0)
    private int fmtTag;
    private int fmtChannels;
    private int fmtRate;
    private int fmtBits;
    private int fmtBlockAlign;
    private byte[] fmtWire; // 服务端格式的原始 18+cbSize 字节, 原样回给服务端

    private final Sender sender;
    private final AtomicLong wavePackets = new AtomicLong();
    private final AtomicLong waveBytes = new AtomicLong();
    private final AtomicLong playedBytes = new AtomicLong();
    private final AtomicLong droppedWaves = new AtomicLong();
    private final AtomicLong confirmTx = new AtomicLong();
    private final AtomicLong writeErrors = new AtomicLong();
    private volatile int serverVersion = -1;
    private volatile int serverFormats;
    private volatile boolean formatChosen;
    private volatile boolean closed;
    private volatile boolean playbackEnabled = true;
    private volatile String trackState = "未初始化";
    private volatile String lastError = "";
    private volatile AudioTrack track;
    private volatile int queuedBytes;
    private volatile int maxQueuedBytes;
    private int maxObservedQueue;
    private volatile long underruns;
    private Thread audioThread;
    private final ArrayBlockingQueue<byte[]> queue = new ArrayBlockingQueue<byte[]>(96);

    // Wave (旧版) 两包结构状态
    private boolean expectingWave;
    private int waveFmtNo;
    private int waveTimeStamp;
    private int waveBlockNo;
    private int waveDataSize;
    private final byte[] waveFirst4 = new byte[4];
    private volatile long lastWaveAt;

    RdpSnd(Sender sender) {
        this.sender = sender;
    }

    void setPlaybackEnabled(boolean enabled) {
        if (playbackEnabled == enabled) return;
        playbackEnabled = enabled;
        if (!enabled) {
            queue.clear();
            queuedBytes = 0;
        }
        RdpClient.log("音频: " + (enabled ? "恢复本会话声音播放" : "本会话转入后台, 静音(不播放)"));
    }

    boolean isPlaybackEnabled() { return playbackEnabled; }

    /** 处理一个已从虚拟通道分片重组完成的完整 RDPSND PDU。 */
    void handlePdu(byte[] pdu) {
        if (pdu == null || closed) return;
        try {
            handlePduInternal(pdu);
        } catch (Throwable t) {
            lastError = "处理异常: " + t;
            RdpClient.logW("音频: PDU 处理异常 " + t);
        }
    }

    private void handlePduInternal(byte[] pdu) {
        if (expectingWave) {
            // Wave PDU 没有常规 4 字节头, 前 4 字节是占位填充; 用 WaveInfo 里保存的真实前 4 字节覆盖
            receivingWavePdu(pdu);
            return;
        }
        if (pdu.length < 4) return;
        int msgType = pdu[0] & 0xFF;
        int bodySize = Stream.u16(pdu, 2);
        switch (msgType) {
            case SNDC_FORMATS:
                handleServerFormats(pdu, bodySize);
                break;
            case SNDC_TRAINING: {
                if (pdu.length < 8) return;
                int ts = Stream.u16(pdu, 4);
                int pack = Stream.u16(pdu, 6);
                byte[] out = new byte[8];
                out[0] = (byte) SNDC_TRAINING;
                out[1] = 0;
                Stream.w16At(out, 2, 4);
                Stream.w16At(out, 4, ts);
                Stream.w16At(out, 6, pack);
                sender.send(out);
                RdpClient.log("音频: 训练包 ts=" + ts + " pack=" + pack + ", 已回显");
                break;
            }
            case SNDC_WAVE:
                handleWaveInfo(pdu, bodySize);
                break;
            case SNDC_WAVE2:
                handleWave2(pdu, bodySize);
                break;
            case SNDC_CLOSE:
                queue.clear();
                queuedBytes = 0;
                RdpClient.log("音频: 服务端关闭音频输出");
                break;
            case SNDC_SETVOLUME:
                if (pdu.length >= 8) {
                    RdpClient.log("音频: 服务端音量 dwVolume=0x"
                            + Integer.toHexString(Stream.u32(pdu, 4)));
                }
                break;
            default:
                RdpClient.logW("音频: 忽略未知消息类型 " + msgType + " len=" + pdu.length);
                break;
        }
    }

    private void handleServerFormats(byte[] pdu, int bodySize) {
        if (pdu.length < 4 + 20) {
            RdpClient.logW("音频: 服务端格式包过短 len=" + pdu.length + " body=" + bodySize);
            return;
        }
        int n = Stream.u16(pdu, 4 + 14);
        int ver = Stream.u16(pdu, 4 + 17);
        serverFormats = n;
        serverVersion = ver;
        StringBuilder list = new StringBuilder();
        int p = 4 + 20;
        int bestScore = -1;
        int bestOff = -1;
        int bestLen = 0;
        int bestTag = 0, bestCh = 0, bestRate = 0, bestBits = 0, bestAlign = 0;
        for (int i = 0; i < n; i++) {
            if (p + 18 > pdu.length) break;
            int tag = Stream.u16(pdu, p);
            int ch = Stream.u16(pdu, p + 2);
            int rate = Stream.u32(pdu, p + 4);
            int align = Stream.u16(pdu, p + 12);
            int bits = Stream.u16(pdu, p + 14);
            int cb = Stream.u16(pdu, p + 16);
            int flen = 18 + cb;
            if (p + flen > pdu.length) break;
            if (list.length() > 0) list.append(", ");
            list.append(formatName(tag)).append('/').append(rate).append('/').append(ch)
                    .append("ch/").append(bits).append("bit");
            int score = scoreFormat(tag, ch, rate, bits, align);
            if (score > bestScore) {
                bestScore = score;
                bestOff = p;
                bestLen = flen;
                bestTag = tag; bestCh = ch; bestRate = rate; bestBits = bits; bestAlign = align;
            }
            p += flen;
        }
        RdpClient.log("音频: 服务端版本=" + ver + " 提供 " + n + " 种格式: " + list);
        if (bestScore < 0 || bestOff < 0) {
            lastError = "服务端没有可播放的 16bit PCM 格式";
            RdpClient.logW("音频: " + lastError + ", 本次会话不播放");
            // 仍然回复 0 个格式, 让服务端知道本客户端无可用输出
            sendClientFormats(false);
            return;
        }
        fmtTag = bestTag; fmtChannels = bestCh; fmtRate = bestRate; fmtBits = bestBits;
        fmtBlockAlign = bestAlign > 0 ? bestAlign : Math.max(1, bestCh * bestBits / 8);
        fmtWire = new byte[bestLen];
        System.arraycopy(pdu, bestOff, fmtWire, 0, bestLen);
        formatChosen = true;
        maxQueuedBytes = Math.max(4096, fmtRate * fmtChannels * (fmtBits / 8) / 2); // 最多约 0.5 秒积压
        RdpClient.log("音频: 选定格式 " + formatName(fmtTag) + " " + fmtRate + "Hz "
                + fmtChannels + "ch " + fmtBits + "bit align=" + fmtBlockAlign
                + ", 回送客户端格式");
        sendClientFormats(true);
        if (ver >= 6) {
            byte[] q = new byte[8];
            q[0] = (byte) SNDC_QUALITYMODE;
            q[1] = 0;
            Stream.w16At(q, 2, 4);
            Stream.w16At(q, 4, HIGH_QUALITY);
            Stream.w16At(q, 6, 0);
            sender.send(q);
        }
        ensureAudioThread();
    }

    private static int scoreFormat(int tag, int ch, int rate, int bits, int align) {
        if (tag != WAVE_FORMAT_PCM || bits != 16) return -1;
        if (ch != 1 && ch != 2) return -1;
        if (rate < 8000 || rate > 48000) return -1;
        int score = 0;
        if (rate == 44100) score += 100;
        else if (rate == 48000) score += 90;
        else score += 10;
        if (ch == 2) score += 50;
        if (align == ch * 2) score += 20;
        return score;
    }

    private void sendClientFormats(boolean withFormat) {
        int count = withFormat ? 1 : 0;
        int flen = withFormat ? fmtWire.length : 0;
        int total = 24 + flen; // 4 字节头 + 20 字节固定体 + 格式
        byte[] out = new byte[total];
        out[0] = (byte) SNDC_FORMATS;
        out[1] = 0;
        Stream.w16At(out, 2, total - 4); // BodySize
        Stream.w32At(out, 4, TSSNDCAPS_ALIVE | TSSNDCAPS_VOLUME);
        Stream.w32At(out, 8, 0xFFFFFFFF);
        Stream.w32At(out, 12, 0); // dwPitch
        Stream.w16At(out, 16, 0); // wDGramPort
        Stream.w16At(out, 18, count);
        out[20] = 0; // cLastBlockConfirmed
        Stream.w16At(out, 21, CHANNEL_VERSION_WIN_MAX);
        out[23] = 0;
        if (withFormat) System.arraycopy(fmtWire, 0, out, 24, flen);
        sender.send(out);
    }

    private void handleWave2(byte[] pdu, int bodySize) {
        if (pdu.length < 16) return;
        int ts = Stream.u16(pdu, 4);
        int fmtNo = Stream.u16(pdu, 6);
        int block = pdu[8] & 0xFF;
        int audioLen = bodySize - 12;
        int avail = pdu.length - 16;
        if (audioLen <= 0 || audioLen > avail) {
            RdpClient.logW("音频: Wave2 长度异常 body=" + bodySize + " avail=" + avail);
            audioLen = Math.min(Math.max(audioLen, 0), avail);
        }
        if (audioLen <= 0 || fmtNo != 0 || !formatChosen) {
            sendWaveConfirm(ts, block);
            return;
        }
        byte[] pcm = new byte[audioLen];
        System.arraycopy(pdu, 16, pcm, 0, audioLen);
        deliverPcm(pcm, ts, block);
    }

    private void handleWaveInfo(byte[] pdu, int bodySize) {
        // 头 4 + wTimeStamp(2)+wFormatNo(2)+cBlockNo(1)+pad(3)+前4字节音频(4) = 16
        if (pdu.length < 16 || bodySize < 8) {
            RdpClient.logW("音频: WaveInfo 过短 len=" + pdu.length + " body=" + bodySize);
            return;
        }
        waveTimeStamp = Stream.u16(pdu, 4);
        waveFmtNo = Stream.u16(pdu, 6);
        waveBlockNo = pdu[8] & 0xFF;
        System.arraycopy(pdu, 12, waveFirst4, 0, 4);
        waveDataSize = bodySize - 8; // 含前 4 字节在内的完整音频样本字节数
        expectingWave = true;
        if (waveDataSize < 4) {
            expectingWave = false;
            RdpClient.logW("音频: WaveInfo 数据长度异常 " + waveDataSize);
        }
    }

    private void receivingWavePdu(byte[] pdu) {
        expectingWave = false;
        if (!formatChosen || waveFmtNo != 0) {
            sendWaveConfirm(waveTimeStamp, waveBlockNo);
            return;
        }
        int size = waveDataSize;
        if (pdu.length < size) {
            RdpClient.logW("音频: Wave PDU 长度不足 需要 " + size + " 实际 " + pdu.length);
            size = pdu.length;
        }
        if (size < 4) {
            sendWaveConfirm(waveTimeStamp, waveBlockNo);
            return;
        }
        byte[] pcm = new byte[size];
        System.arraycopy(waveFirst4, 0, pcm, 0, 4);
        System.arraycopy(pdu, 4, pcm, 4, size - 4);
        deliverPcm(pcm, waveTimeStamp, waveBlockNo);
    }

    private void deliverPcm(byte[] pcm, int ts, int block) {
        wavePackets.incrementAndGet();
        waveBytes.addAndGet(pcm.length);
        lastWaveAt = System.currentTimeMillis();
        if (playbackEnabled) {
            int len = pcm.length - (pcm.length % fmtBlockAlign);
            if (len > 0) {
                if (queuedBytes + len > maxQueuedBytes) {
                    long d = droppedWaves.incrementAndGet();
                    if (d <= 5 || (d % 100) == 0) {
                        RdpClient.logW("音频: 播放队列积压, 丢弃音频块 #" + d
                                + " (队列 " + queuedBytes + "B, 新块 " + len + "B)");
                    }
                } else {
                    byte[] copy = len == pcm.length ? pcm : java.util.Arrays.copyOf(pcm, len);
                    if (queue.offer(copy)) {
                        queuedBytes += len;
                        if (queuedBytes > maxObservedQueue) maxObservedQueue = queuedBytes;
                    }
                }
            }
        }
        sendWaveConfirm(ts, block);
    }

    private void sendWaveConfirm(int ts, int block) {
        byte[] out = new byte[8];
        out[0] = (byte) SNDC_WAVECONFIRM;
        out[1] = 0;
        Stream.w16At(out, 2, 4);
        Stream.w16At(out, 4, ts);
        out[6] = (byte) block;
        out[7] = 0;
        sender.send(out);
        confirmTx.incrementAndGet();
    }

    // ---------- 播放线程 ----------
    private synchronized void ensureAudioThread() {
        if (audioThread != null || closed) return;
        audioThread = new Thread(new Runnable() {
            public void run() { audioLoop(); }
        }, "rdp-audio");
        audioThread.setDaemon(true);
        audioThread.start();
    }

    private void audioLoop() {
        AudioTrack tr = null;
        try {
            int chMask = fmtChannels == 2 ? AudioFormat.CHANNEL_OUT_STEREO : AudioFormat.CHANNEL_OUT_MONO;
            int minBuf = AudioTrack.getMinBufferSize(fmtRate, chMask, AudioFormat.ENCODING_PCM_16BIT);
            if (minBuf <= 0) {
                trackState = "设备不支持 " + fmtRate + "Hz/" + fmtChannels + "ch (minBuf=" + minBuf + ")";
                lastError = trackState;
                RdpClient.logW("音频: " + trackState);
                return;
            }
            int wantBuf = fmtRate * fmtChannels * 2 / 5; // 200ms
            int bufSize = Math.max(minBuf, wantBuf);
            tr = new AudioTrack(AudioManager.STREAM_MUSIC, fmtRate, chMask,
                    AudioFormat.ENCODING_PCM_16BIT, bufSize, AudioTrack.MODE_STREAM);
            if (tr.getState() != AudioTrack.STATE_INITIALIZED) {
                trackState = "AudioTrack 初始化失败 state=" + tr.getState();
                lastError = trackState;
                RdpClient.logW("音频: " + trackState + " (rate=" + fmtRate + " ch=" + fmtChannels + ")");
                try { tr.release(); } catch (Throwable ignored) {}
                tr = null;
                return;
            }
            track = tr;
            tr.play();
            trackState = "播放中 " + fmtRate + "Hz/" + fmtChannels + "ch/" + fmtBits + "bit buf=" + bufSize + "B";
            RdpClient.log("音频: AudioTrack 已启动 " + trackState + " minBuf=" + minBuf);
            while (!closed) {
                byte[] chunk = queue.poll(200, java.util.concurrent.TimeUnit.MILLISECONDS);
                if (chunk == null) continue;
                queuedBytes = Math.max(0, queuedBytes - chunk.length);
                if (!playbackEnabled) continue;
                int off = 0;
                while (off < chunk.length && !closed && playbackEnabled) {
                    int w = tr.write(chunk, off, chunk.length - off);
                    if (w <= 0) {
                        long e = writeErrors.incrementAndGet();
                        if (e <= 5) RdpClient.logW("音频: AudioTrack.write 返回 " + w);
                        lastError = "write 返回 " + w;
                        break;
                    }
                    off += w;
                    playedBytes.addAndGet(w);
                }
                // 队列空且 AudioTrack 缓冲欠载时计数 (仅供参考)
                if (playbackEnabled && queue.isEmpty()) {
                    try {
                        if (tr.getPlayState() == AudioTrack.PLAYSTATE_PLAYING) {
                            // 没有直接欠载 API; 用播放头停滞近似判断: 此处只统计队列空次数
                            underruns++;
                        }
                    } catch (Throwable ignored) {}
                }
            }
        } catch (Throwable t) {
            trackState = "音频线程异常: " + t;
            lastError = String.valueOf(t);
            RdpClient.logW("音频: 播放线程异常 " + t);
        } finally {
            if (tr != null) {
                try { tr.stop(); } catch (Throwable ignored) {}
                try { tr.release(); } catch (Throwable ignored) {}
            }
            track = null;
            if (!"未初始化".equals(trackState) && !trackState.startsWith("音频线程异常")) {
                trackState = closed ? "已关闭" : "已停止";
            }
        }
    }

    void close() {
        if (closed) return;
        closed = true;
        queue.clear();
        queuedBytes = 0;
        Thread t = audioThread;
        if (t != null) {
            t.interrupt();
        }
        AudioTrack tr = track;
        if (tr != null) {
            try { tr.pause(); } catch (Throwable ignored) {}
            try { tr.flush(); } catch (Throwable ignored) {}
            try { tr.release(); } catch (Throwable ignored) {}
        }
        trackState = "已关闭";
    }

    String describe() {
        StringBuilder sb = new StringBuilder();
        sb.append("rdpsnd: fmt=").append(formatChosen
                        ? formatName(fmtTag) + "/" + fmtRate + "Hz/" + fmtChannels + "ch/" + fmtBits + "bit"
                        : "未选择")
                .append(" serverVer=").append(serverVersion)
                .append(" serverFormats=").append(serverFormats)
                .append(" playback=").append(playbackEnabled)
                .append(" state=").append(trackState).append('\n');
        sb.append("rdpsnd wavePackets=").append(wavePackets.get())
                .append(" waveBytes=").append(waveBytes.get())
                .append(" playedBytes=").append(playedBytes.get())
                .append(" dropped=").append(droppedWaves.get())
                .append(" queued=").append(queuedBytes)
                .append(" maxQueued=").append(maxObservedQueue)
                .append(" confirmTx=").append(confirmTx.get())
                .append(" writeErrors=").append(writeErrors.get())
                .append(" idlePolls=").append(underruns).append('\n');
        if (lastError != null && !lastError.isEmpty()) sb.append("rdpsnd lastError=").append(lastError).append('\n');
        return sb.toString();
    }

    private static String formatName(int tag) {
        switch (tag) {
            case WAVE_FORMAT_PCM: return "PCM";
            case 0x0006: return "ALAW";
            case 0x0007: return "MULAW";
            case 0x0011: return "IMA-ADPCM";
            case 0x0002: return "MS-ADPCM";
            case 0x0055: return "MP3";
            case 0xA106: return "AAC";
            case 0x704F: return "OPUS";
            default: return "tag0x" + Integer.toHexString(tag);
        }
    }
}
