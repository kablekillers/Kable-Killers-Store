package com.kablekillers.installer;

import android.content.ContentValues;
import android.content.Context;
import android.media.MediaCodec;
import android.media.MediaExtractor;
import android.media.MediaFormat;
import android.media.MediaMuxer;
import android.media.MediaRecorder;
import android.net.Uri;
import android.os.Build;
import android.os.Environment;
import android.provider.MediaStore;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.util.List;

/** Phone-mic recording and joining the TV's screen video with the voice track. */
final class RecordingTools {
    private RecordingTools() { }

    static MediaRecorder startMic(File out) throws IOException {
        MediaRecorder r = new MediaRecorder();
        r.setAudioSource(MediaRecorder.AudioSource.MIC);
        r.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4);
        r.setAudioEncoder(MediaRecorder.AudioEncoder.AAC);
        r.setAudioSamplingRate(44100);
        r.setAudioEncodingBitRate(128000);
        r.setAudioChannels(1);
        r.setOutputFile(out.getAbsolutePath());
        r.prepare();
        r.start();
        return r;
    }

    static void stopMic(MediaRecorder r) {
        if (r == null) return;
        try {
            r.stop();
        } catch (RuntimeException ignored) {
            // stop() throws if almost nothing was recorded
        }
        r.release();
    }

    /**
     * Joins the TV's 3-minute recording pieces into one MP4 and adds the voice.
     * offsetsUs = when each piece started (relative to the first), so short gaps between pieces
     * keep the picture in step with the voice. totalUs = first piece start to last piece end.
     * Both recordings stop together, so the voice is lined up by its end.
     */
    static void mux(List<File> pieces, List<Long> offsetsUs, File voice, long totalUs, File out) throws IOException {
        MediaMuxer mux = new MediaMuxer(out.getAbsolutePath(), MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4);
        MediaExtractor ae = null;
        try {
            MediaExtractor first = new MediaExtractor();
            first.setDataSource(pieces.get(0).getAbsolutePath());
            int vt0 = findTrack(first, "video/");
            if (vt0 < 0) {
                first.release();
                throw new IOException("The TV recording has no video (the app on screen may block recording).");
            }
            int outV = mux.addTrack(first.getTrackFormat(vt0));
            first.release();

            int outA = -1;
            long skipUs = 0;
            if (voice != null && voice.length() > 0) {
                ae = new MediaExtractor();
                ae.setDataSource(voice.getAbsolutePath());
                int at = findTrack(ae, "audio/");
                if (at >= 0) {
                    MediaFormat af = ae.getTrackFormat(at);
                    ae.selectTrack(at);
                    outA = mux.addTrack(af);
                    long ad = af.containsKey(MediaFormat.KEY_DURATION) ? af.getLong(MediaFormat.KEY_DURATION) : 0;
                    if (totalUs > 0 && ad > totalUs) skipUs = Math.min(ad - totalUs, 5_000_000L);
                } else {
                    ae.release();
                    ae = null;
                }
            }

            mux.start();
            ByteBuffer buf = ByteBuffer.allocate(8 * 1024 * 1024);
            MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
            long[] last = {-1};
            for (int i = 0; i < pieces.size(); i++) {
                File f = pieces.get(i);
                if (f.length() < 1000) continue;
                MediaExtractor ve = new MediaExtractor();
                try {
                    ve.setDataSource(f.getAbsolutePath());
                    int vt = findTrack(ve, "video/");
                    if (vt < 0) continue;
                    ve.selectTrack(vt);
                    copy(ve, mux, outV, buf, info, 0, offsetsUs.get(i), last);
                } finally {
                    ve.release();
                }
            }
            if (ae != null && outA >= 0) copy(ae, mux, outA, buf, info, skipUs, 0, new long[]{-1});
            mux.stop();
        } finally {
            try { mux.release(); } catch (RuntimeException ignored) { }
            if (ae != null) ae.release();
        }
    }

    private static int findTrack(MediaExtractor ex, String prefix) {
        for (int i = 0; i < ex.getTrackCount(); i++) {
            String mime = ex.getTrackFormat(i).getString(MediaFormat.KEY_MIME);
            if (mime != null && mime.startsWith(prefix)) return i;
        }
        return -1;
    }

    private static void copy(MediaExtractor ex, MediaMuxer mux, int track, ByteBuffer buf,
                             MediaCodec.BufferInfo info, long skipUs, long offsetUs, long[] last) {
        long first = -1;
        while (true) {
            buf.clear();
            int n = ex.readSampleData(buf, 0);
            if (n < 0) break;
            long t = ex.getSampleTime();
            if (t >= skipUs) {
                if (first < 0) first = t;
                info.offset = 0;
                info.size = n;
                long pts = t - first + offsetUs;
                if (pts <= last[0]) pts = last[0] + 1000; // keep time moving forward across pieces
                last[0] = pts;
                info.presentationTimeUs = pts;
                info.flags = (ex.getSampleFlags() & MediaExtractor.SAMPLE_FLAG_SYNC) != 0
                        ? MediaCodec.BUFFER_FLAG_KEY_FRAME : 0;
                mux.writeSampleData(track, buf, info);
            }
            ex.advance();
        }
    }

    /** Saves to the phone's Movies/KK Installer folder. Returns a content Uri (Android 10+) or null. */
    static Uri saveToMovies(Context ctx, File src, String name, String[] whereOut) throws IOException {
        if (Build.VERSION.SDK_INT >= 29) {
            ContentValues v = new ContentValues();
            v.put(MediaStore.MediaColumns.DISPLAY_NAME, name);
            v.put(MediaStore.MediaColumns.MIME_TYPE, "video/mp4");
            v.put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_MOVIES + "/KK Installer");
            Uri uri = ctx.getContentResolver().insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, v);
            if (uri == null) throw new IOException("Couldn't save to Movies");
            try (InputStream is = new FileInputStream(src); OutputStream os = ctx.getContentResolver().openOutputStream(uri)) {
                if (os == null) throw new IOException("Couldn't save to Movies");
                copyStream(is, os);
            }
            whereOut[0] = "Movies/KK Installer/" + name;
            return uri;
        }
        File dir = ctx.getExternalFilesDir(Environment.DIRECTORY_MOVIES);
        if (dir == null) dir = ctx.getFilesDir();
        File dest = new File(dir, name);
        try (InputStream is = new FileInputStream(src); OutputStream os = new FileOutputStream(dest)) {
            copyStream(is, os);
        }
        whereOut[0] = dest.getAbsolutePath();
        return null;
    }

    private static void copyStream(InputStream is, OutputStream os) throws IOException {
        byte[] b = new byte[256 * 1024];
        int n;
        while ((n = is.read(b)) != -1) os.write(b, 0, n);
    }
}
