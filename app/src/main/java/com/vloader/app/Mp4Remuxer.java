package com.vloader.app;

import android.media.MediaCodec;
import android.media.MediaExtractor;
import android.media.MediaFormat;
import android.media.MediaMuxer;

import java.io.File;
import java.nio.ByteBuffer;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 用系统 MediaExtractor + MediaMuxer 把拼接后的 TS 重封装为标准 MP4 容器。
 * 逐轨复制编码数据，不转码、不损失画质，不依赖第三方库。
 *
 * 面向大文件（GB 级）的处理：
 *  1) 按轨道 KEY_MAX_INPUT_SIZE 动态分配缓冲，适配高码率关键帧；
 *  2) 每个轨道的写入时间戳保持单调递增；
 *  3) 逐 sample 写入并校验结果。
 */
public final class Mp4Remuxer {

    /** 缓冲上限 16MB：覆盖高码率关键帧并控制内存占用。 */
    private static final int MAX_BUFFER = 16 << 20;
    /** 缓冲下限 1MB。 */
    private static final int MIN_BUFFER = 1 << 20;

    /**
     * @param errorOut 可选，长度 >=1 的数组，失败时写入原因；成功不写。
     */
    public static boolean remux(File ts, File mp4, String[] errorOut) {
        if (!ts.exists() || ts.length() == 0) {
            fail(errorOut, "源文件为空");
            return false;
        }
        if (mp4.exists()) {
            mp4.delete();
        }
        MediaExtractor extractor = new MediaExtractor();
        MediaMuxer muxer = null;
        try {
            extractor.setDataSource(ts.getAbsolutePath());
            muxer = new MediaMuxer(mp4.getAbsolutePath(),
                    MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4);

            Map<Integer, Integer> trackMap = new LinkedHashMap<>();
            Map<Integer, Long> basePts = new HashMap<>();
            Map<Integer, Long> lastPts = new HashMap<>();
            int needBuf = MIN_BUFFER;
            for (int i = 0; i < extractor.getTrackCount(); i++) {
                MediaFormat f = extractor.getTrackFormat(i);
                String mime = f.getString(MediaFormat.KEY_MIME);
                if (mime != null && (mime.startsWith("video/") || mime.startsWith("audio/"))) {
                    trackMap.put(i, muxer.addTrack(f));
                    basePts.put(i, -1L);
                    lastPts.put(i, -1L);
                    try {
                        if (f.containsKey(MediaFormat.KEY_MAX_INPUT_SIZE)) {
                            int maxIn = f.getInteger(MediaFormat.KEY_MAX_INPUT_SIZE);
                            if (maxIn > needBuf) { needBuf = maxIn; }
                        }
                    } catch (Exception ignored) { }
                    extractor.selectTrack(i);
                }
            }
            if (trackMap.isEmpty()) {
                throw new IllegalStateException("未找到可封装的音视频轨道");
            }
            int bufSize = Math.max(MIN_BUFFER, Math.min(needBuf, MAX_BUFFER));
            ByteBuffer buf = ByteBuffer.allocateDirect(bufSize);
            MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
            muxer.start();

            int written = 0;
            int skipped = 0;
            while (true) {
                int trackIndex = extractor.getSampleTrackIndex();
                if (trackIndex < 0) {
                    break;
                }
                Integer outTrack = trackMap.get(trackIndex);
                buf.clear();
                int size = extractor.readSampleData(buf, 0);
                if (size < 0) {
                    break;
                }
                if (outTrack != null && size > 0) {
                    long pts = extractor.getSampleTime();
                    long base = basePts.get(trackIndex);
                    if (base < 0) {
                        base = pts > 0 ? pts : 0;
                        basePts.put(trackIndex, base);
                    }
                    long norm = Math.max(0, pts - base);
                    // 时间戳单调化：保证写入 MediaMuxer 的 PTS 单调递增
                    Long last = lastPts.get(trackIndex);
                    if (last != null && norm <= last) {
                        norm = last + 1;
                    }
                    lastPts.put(trackIndex, norm);
                    int flags = extractor.getSampleFlags()
                            & MediaCodec.BUFFER_FLAG_SYNC_FRAME;
                    info.set(0, size, norm, flags);
                    try {
                        muxer.writeSampleData(outTrack, buf, info);
                        written++;
                    } catch (Exception ignored) {
                        // 单个 sample 不合法只跳过，不牺牲整部影片的 MP4 封装
                        skipped++;
                    }
                }
                extractor.advance();
            }
            muxer.stop();
            if (written == 0) {
                throw new IllegalStateException("没有成功写入任何音视频帧");
            }
            return mp4.exists() && mp4.length() > 0;
        } catch (Exception e) {
            fail(errorOut, e.getMessage() == null ? e.toString() : e.getMessage());
            if (mp4.exists()) {
                mp4.delete();
            }
            return false;
        } finally {
            try {
                extractor.release();
            } catch (Exception ignored) {
            }
            if (muxer != null) {
                try {
                    muxer.release();
                } catch (Exception ignored) {
                }
            }
        }
    }

    public static boolean remux(File ts, File mp4) {
        return remux(ts, mp4, null);
    }

    private static void fail(String[] errorOut, String msg) {
        if (errorOut != null && errorOut.length > 0) {
            errorOut[0] = msg;
        }
    }

    private Mp4Remuxer() {
    }
}
