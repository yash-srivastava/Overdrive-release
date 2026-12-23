package com.overdrive.app.telegram;

import android.media.MediaCodec;
import android.media.MediaExtractor;
import android.media.MediaFormat;
import android.media.MediaMetadataRetriever;
import android.media.MediaMuxer;
import android.os.StatFs;

import com.overdrive.app.storage.removable.RemovableStorageFs;
import com.overdrive.app.util.ScratchRoot;

import java.io.File;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Splits an MP4 into Telegram-sized parts without decoding or re-encoding.
 *
 * <p>Samples are stream-copied with {@link MediaExtractor}/{@link MediaMuxer}; a new part starts
 * only at a video sync frame once the current part reaches {@link #TARGET_PART_BYTES}. The target
 * leaves headroom below Telegram's 50 MB bot-upload ceiling for MP4 boxes and variable bitrate.
 * Audio, when present, is copied with the same rebased timestamps. Temporary parts live under
 * {@link ScratchRoot} and the caller must delete them after upload.
 */
public final class TelegramVideoSplitter {
    static final long TARGET_PART_BYTES = 45L * 1000L * 1000L;
    static final long MAX_PART_BYTES = 50L * 1000L * 1000L;
    static final int MAX_PARTS = 12;
    private static final int MIN_BUFFER_BYTES = 1 << 20;
    /** Internal storage left free on top of the parts, for recordings and the system. */
    static final long FREE_RESERVE_BYTES = 2_000_000_000L;
    private static boolean leftoversCleared;

    private TelegramVideoSplitter() {}

    static boolean shouldSplit(long partBytes, boolean syncFrame, int videoFrames) {
        return syncFrame && videoFrames > 0 && partBytes >= TARGET_PART_BYTES;
    }

    /** The parts together are about as large as the clip. */
    static boolean hasRoom(long freeBytes, long sourceBytes) {
        return freeBytes - sourceBytes >= FREE_RESERVE_BYTES;
    }

    /** Once per process: parts a killed daemon left behind. */
    private static synchronized void clearLeftovers(File root) {
        if (leftoversCleared) return;
        leftoversCleared = true;
        File[] old = root.listFiles();
        if (old != null) for (File dir : old) deleteDir(dir);
    }

    static int estimatedParts(long sourceBytes) {
        if (sourceBytes <= 0) return 0;
        return (int) Math.min(Integer.MAX_VALUE,
                (sourceBytes + TARGET_PART_BYTES - 1) / TARGET_PART_BYTES);
    }

    public static String partCaption(String caption, int part, int parts) {
        String label = String.format(Locale.ROOT, "Part %d/%d", part, parts);
        return caption == null || caption.isEmpty() ? label : caption + "\n" + label;
    }

    /** Returns ordered part files, or an empty list when splitting is unsafe or fails. */
    public static List<File> split(File source, long sourceBytes) {
        List<File> parts = new ArrayList<>();
        if (source == null || sourceBytes <= MAX_PART_BYTES
                || estimatedParts(sourceBytes) > MAX_PARTS) {
            return parts;
        }

        File root = new File(ScratchRoot.path("telegram_video_parts"));
        clearLeftovers(root);
        File dir = new File(root, String.valueOf(System.nanoTime()));
        MediaExtractor video = new MediaExtractor();
        MediaExtractor audio = null;
        PartWriter writer = null;
        try {
            if (!dir.mkdirs() && !dir.isDirectory()) return parts;
            if (!hasRoom(new StatFs(dir.getAbsolutePath()).getAvailableBytes(), sourceBytes)) {
                deleteDir(dir);
                return parts;
            }
            RemovableStorageFs.setDataSource(video, source);
            int videoTrack = track(video, "video/");
            if (videoTrack < 0) return parts;
            video.selectTrack(videoTrack);
            MediaFormat videoFormat = video.getTrackFormat(videoTrack);

            MediaFormat audioFormat = null;
            int audioTrack = -1;
            try {
                audio = new MediaExtractor();
                RemovableStorageFs.setDataSource(audio, source);
                audioTrack = track(audio, "audio/");
                if (audioTrack >= 0) {
                    audio.selectTrack(audioTrack);
                    audioFormat = audio.getTrackFormat(audioTrack);
                } else {
                    audio.release();
                    audio = null;
                }
            } catch (Throwable ignored) {
                if (audio != null) audio.release();
                audio = null;
                audioFormat = null;
            }

            int orientation = orientation(source);
            String base = baseName(source.getName());
            ByteBuffer buffer = ByteBuffer.allocateDirect(MIN_BUFFER_BYTES);
            MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
            long partStartUs = -1L;

            while (true) {
                long ptsUs = video.getSampleTime();
                if (ptsUs < 0) break;
                boolean sync = (video.getSampleFlags() & MediaExtractor.SAMPLE_FLAG_SYNC) != 0;
                if (writer == null) {
                    if (!sync) {
                        if (!video.advance()) break;
                        continue;
                    }
                    partStartUs = ptsUs;
                    writer = new PartWriter(dir, base, parts.size() + 1,
                            videoFormat, audioFormat, orientation);
                } else if (shouldSplit(writer.bytes, sync, writer.videoFrames)) {
                    if (audio != null) {
                        pumpAudio(audio, writer, ptsUs, partStartUs, buffer, info);
                    }
                    File finished = writer.finish();
                    writer = null;
                    if (!validPart(finished)) throw new IllegalStateException("part too large");
                    parts.add(finished);
                    if (parts.size() >= MAX_PARTS) throw new IllegalStateException("too many parts");
                    partStartUs = ptsUs;
                    writer = new PartWriter(dir, base, parts.size() + 1,
                            videoFormat, audioFormat, orientation);
                }

                if (audio != null) {
                    pumpAudio(audio, writer, ptsUs, partStartUs, buffer, info);
                }
                long sampleSize = Math.max(0L, video.getSampleSize());
                buffer = ensure(buffer, (int) Math.min(Integer.MAX_VALUE, sampleSize));
                buffer.clear();
                int size = video.readSampleData(buffer, 0);
                if (size < 0) break;
                info.set(0, size, Math.max(0L, ptsUs - partStartUs),
                        sync ? MediaCodec.BUFFER_FLAG_KEY_FRAME : 0);
                writer.writeVideo(buffer, info);
                if (!video.advance()) break;
            }
            if (writer != null) {
                if (audio != null) {
                    pumpAudio(audio, writer, Long.MAX_VALUE, partStartUs, buffer, info);
                }
                File finished = writer.finish();
                writer = null;
                if (!validPart(finished)) throw new IllegalStateException("part too large");
                parts.add(finished);
            }
            if (parts.size() < 2) {
                deleteParts(parts);
                return new ArrayList<>();
            }
            return parts;
        } catch (Throwable t) {
            if (writer != null) writer.abort();
            deleteParts(parts);
            deleteDir(dir);
            return new ArrayList<>();
        } finally {
            video.release();
            if (audio != null) audio.release();
        }
    }

    public static void deleteParts(List<File> parts) {
        if (parts == null) return;
        File dir = null;
        for (File part : parts) {
            if (part == null) continue;
            dir = part.getParentFile();
            //noinspection ResultOfMethodCallIgnored
            part.delete();
        }
        deleteDir(dir);
    }

    private static void pumpAudio(MediaExtractor audio, PartWriter writer, long beforeUs,
                                  long partStartUs, ByteBuffer buffer,
                                  MediaCodec.BufferInfo info) {
        if (!writer.hasAudio()) return;
        while (true) {
            long ptsUs = audio.getSampleTime();
            if (ptsUs < 0 || ptsUs >= beforeUs) return;
            if (ptsUs >= partStartUs) {
                long sizeLong = Math.max(0L, audio.getSampleSize());
                ByteBuffer audioBuffer = ensure(buffer,
                        (int) Math.min(Integer.MAX_VALUE, sizeLong));
                audioBuffer.clear();
                int size = audio.readSampleData(audioBuffer, 0);
                if (size > 0) {
                    info.set(0, size, ptsUs - partStartUs,
                            MediaCodec.BUFFER_FLAG_KEY_FRAME);
                    writer.writeAudio(audioBuffer, info);
                }
            }
            if (!audio.advance()) return;
        }
    }

    private static boolean validPart(File file) {
        long length = file == null ? 0 : file.length();
        return length > 0 && length <= MAX_PART_BYTES;
    }

    private static int track(MediaExtractor extractor, String prefix) {
        for (int i = 0; i < extractor.getTrackCount(); i++) {
            String mime = extractor.getTrackFormat(i).getString(MediaFormat.KEY_MIME);
            if (mime != null && mime.startsWith(prefix)) return i;
        }
        return -1;
    }

    private static int orientation(File source) {
        MediaMetadataRetriever retriever = new MediaMetadataRetriever();
        try {
            RemovableStorageFs.setDataSource(retriever, source);
            String value = retriever.extractMetadata(
                    MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION);
            return value == null ? 0 : Integer.parseInt(value);
        } catch (Throwable ignored) {
            return 0;
        } finally {
            try {
                retriever.release();
            } catch (Throwable ignored) {
            }
        }
    }

    private static String baseName(String name) {
        String safe = name == null ? "video" : name.replaceAll("[^A-Za-z0-9._-]", "_");
        int dot = safe.lastIndexOf('.');
        return dot > 0 ? safe.substring(0, dot) : safe;
    }

    private static ByteBuffer ensure(ByteBuffer buffer, int need) {
        return need <= buffer.capacity()
                ? buffer : ByteBuffer.allocateDirect(Math.max(need, buffer.capacity() * 2));
    }

    private static void deleteDir(File dir) {
        if (dir != null && dir.isDirectory()) {
            File[] files = dir.listFiles();
            if (files != null) {
                for (File file : files) {
                    //noinspection ResultOfMethodCallIgnored
                    file.delete();
                }
            }
            //noinspection ResultOfMethodCallIgnored
            dir.delete();
        }
    }

    private static final class PartWriter {
        final File file;
        long bytes;
        int videoFrames;
        private final MediaMuxer muxer;
        private final int videoTrack;
        private int audioTrack = -1;
        private boolean started;
        private long lastVideoPtsUs = -1L;
        private long lastAudioPtsUs = -1L;

        PartWriter(File dir, String base, int part, MediaFormat videoFormat,
                   MediaFormat audioFormat, int orientation) throws Exception {
            file = new File(dir, String.format(Locale.ROOT, "%s-part%02d.mp4", base, part));
            muxer = new MediaMuxer(file.getAbsolutePath(),
                    MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4);
            if (orientation == 90 || orientation == 180 || orientation == 270) {
                muxer.setOrientationHint(orientation);
            }
            videoTrack = muxer.addTrack(videoFormat);
            if (audioFormat != null) {
                try {
                    audioTrack = muxer.addTrack(audioFormat);
                } catch (Throwable ignored) {
                    audioTrack = -1;
                }
            }
            muxer.start();
            started = true;
        }

        boolean hasAudio() {
            return audioTrack >= 0;
        }

        void writeVideo(ByteBuffer buffer, MediaCodec.BufferInfo info) {
            info.presentationTimeUs = Math.max(info.presentationTimeUs, lastVideoPtsUs + 1);
            lastVideoPtsUs = info.presentationTimeUs;
            muxer.writeSampleData(videoTrack, buffer, info);
            bytes += info.size + 64L;
            videoFrames++;
        }

        void writeAudio(ByteBuffer buffer, MediaCodec.BufferInfo info) {
            if (audioTrack < 0) return;
            info.presentationTimeUs = Math.max(info.presentationTimeUs, lastAudioPtsUs + 1);
            lastAudioPtsUs = info.presentationTimeUs;
            muxer.writeSampleData(audioTrack, buffer, info);
            bytes += info.size + 64L;
        }

        File finish() {
            try {
                if (started) muxer.stop();
            } finally {
                started = false;
                muxer.release();
            }
            return file;
        }

        void abort() {
            try {
                if (started) muxer.stop();
            } catch (Throwable ignored) {
            }
            try {
                muxer.release();
            } catch (Throwable ignored) {
            }
            //noinspection ResultOfMethodCallIgnored
            file.delete();
        }
    }
}
