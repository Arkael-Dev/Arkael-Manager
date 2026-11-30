package com.arkael.app;

import android.Manifest;
import android.content.ContentValues;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.media.MediaMetadataRetriever;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.os.Handler;
import android.os.Looper;
import android.provider.MediaStore;
import android.view.View;
import android.webkit.MimeTypeMap;
import android.widget.Button;
import android.widget.ProgressBar;
import android.widget.RadioGroup;
import android.widget.SeekBar;
import android.widget.TextView;
import android.widget.Toast;

import androidx.activity.result.ActivityResultLauncher;
import androidx.activity.result.contract.ActivityResultContracts;
import androidx.appcompat.app.AppCompatActivity;
import androidx.media3.common.MediaItem;
import androidx.media3.common.PlaybackException;
import androidx.media3.common.Player;
import androidx.media3.exoplayer.ExoPlayer;
import androidx.media3.ui.PlayerView;

import com.arthenica.ffmpegkit.FFmpegKit;
import com.arthenica.ffmpegkit.ReturnCode;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;

/**
 * Editor Video — Phase 1 (fitur ala CapCut, ditambah pelan-pelan).
 * Potong (trim), bagi (split), gabung (merge), kecepatan 0.5x–2x,
 * dan filter warna. Render memakai FFmpeg lewat ffmpeg-kit.
 *
 * Alur: video yang dipilih disalin dulu ke cache (supaya FFmpeg bisa
 * membaca file path biasa), lalu diekspor ke file temp dan disimpan
 * ke galeri via MediaStore (Movies/ArkaelManager).
 *
 * Preview memakai ExoPlayer (bukan VideoView): VideoView/MediaPlayer
 * bisa force-close di sebagian HP saat memutar video tertentu, sedangkan
 * ExoPlayer melaporkan error lewat listener sehingga aplikasi tetap hidup.
 */
public class EditorActivity extends AppCompatActivity {

    private static final int REQ_VIDEO_PERMISSION = 4401;

    private static final String[] FILTER_NAMES = {"Normal", "Hangat", "Dingin", "Hitam-Putih", "Vivid"};
    /** Rantai filter video FFmpeg untuk tiap preset ("" = tanpa filter). */
    private static final String[] FILTER_CHAINS = {
            "",
            "eq=saturation=1.18:contrast=1.05:brightness=0.02,colorbalance=rs=0.10:gs=0.03:bs=-0.10",
            "eq=saturation=1.10:contrast=1.05:brightness=0.02,colorbalance=rs=-0.08:gs=0.01:bs=0.10",
            "hue=s=0",
            "eq=saturation=1.55:contrast=1.12:brightness=0.01"
    };
    private static final double[] SPEEDS = {0.5, 0.75, 1.0, 1.25, 1.5, 2.0};

    /** Satu klip sumber (file sudah disalin ke cache). */
    private static class Clip {
        final File file;
        final String name;
        final long durationMs;
        final boolean hasAudio;
        Clip(File file, String name, long durationMs, boolean hasAudio) {
            this.file = file;
            this.name = name;
            this.durationMs = durationMs;
            this.hasAudio = hasAudio;
        }
    }

    /** Satu pekerjaan export (argumen FFmpeg + info progress + nama hasil). */
    private static class ExportJob {
        final String[] args;
        final long totalMs;
        final File outFile;
        final String displayName;
        ExportJob(String[] args, long totalMs, File outFile, String displayName) {
            this.args = args;
            this.totalMs = totalMs;
            this.outFile = outFile;
            this.displayName = displayName;
        }
    }

    private interface FileCallback {
        void onFile(File file);
    }

    private PlayerView playerView;
    private ExoPlayer player;
    private boolean playerReady = false;
    private boolean needInitialSeek = false;
    private TextView tvPosition, tvVideoInfo, tvStartLabel, tvEndLabel, tvClipList, tvProgress, tvStatus;
    private SeekBar sbStart, sbEnd;
    private Button btnPlayPause, btnPickVideo, btnSplit, btnAddClip, btnRemoveClip, btnExport;
    private Button[] filterButtons;
    private ProgressBar progressBar;
    private RadioGroup rgSpeed;

    private ActivityResultLauncher<String> pickVideoLauncher;
    private ActivityResultLauncher<String> pickClipLauncher;

    private final List<Clip> clips = new ArrayList<>();
    private int trimStartSec = 0;
    private int trimEndSec = 0;
    private int durationSec = 0;
    private double speed = 1.0;
    private int filterIndex = 0;
    private boolean exporting = false;
    private boolean pendingMergePick = false;
    private int cacheCounter = 0;

    private final List<ExportJob> exportQueue = new ArrayList<>();
    /** Baris log FFmpeg terakhir, ditampilkan kalau export gagal (untuk diagnosa). */
    private String lastFfmpegLog = "";

    private final Handler uiHandler = new Handler(Looper.getMainLooper());
    private final Runnable positionUpdater = new Runnable() {
        @Override public void run() {
            updatePosition();
            if (player != null && player.isPlaying()) uiHandler.postDelayed(this, 500);
        }
    };

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        setContentView(R.layout.activity_editor);
        getWindow().setStatusBarColor(Color.parseColor("#0A0D12"));
        getWindow().setNavigationBarColor(Color.parseColor("#0A0D12"));

        playerView = findViewById(R.id.player_view);
        player = new ExoPlayer.Builder(this).build();
        playerView.setPlayer(player);
        player.addListener(new Player.Listener() {
            @Override public void onPlaybackStateChanged(int state) {
                if (state == Player.STATE_READY) {
                    playerReady = true;
                    if (needInitialSeek) {
                        needInitialSeek = false;
                        player.seekTo(trimStartSec * 1000L);
                    }
                    updatePosition();
                } else if (state == Player.STATE_ENDED) {
                    // Video habis: kembali ke awal area trim, jangan ngulang sendiri.
                    player.seekTo(trimStartSec * 1000L);
                    player.pause();
                    btnPlayPause.setText("▶ Putar");
                    updatePosition();
                }
            }
            @Override public void onPlayerError(PlaybackException error) {
                playerReady = false;
                btnPlayPause.setText("▶ Putar");
                uiHandler.removeCallbacks(positionUpdater);
                toast("Video tidak bisa diputar di HP ini (" + error.getErrorCodeName() + ")");
                tvStatus.setText("Video tidak bisa diputar di HP ini, coba video lain");
            }
        });
        tvPosition = findViewById(R.id.tv_position);
        tvVideoInfo = findViewById(R.id.tv_video_info);
        tvStartLabel = findViewById(R.id.tv_start_label);
        tvEndLabel = findViewById(R.id.tv_end_label);
        tvClipList = findViewById(R.id.tv_clip_list);
        tvProgress = findViewById(R.id.tv_progress);
        tvStatus = findViewById(R.id.tv_status);
        sbStart = findViewById(R.id.sb_start);
        sbEnd = findViewById(R.id.sb_end);
        btnPlayPause = findViewById(R.id.btn_play_pause);
        btnPickVideo = findViewById(R.id.btn_pick_video);
        btnSplit = findViewById(R.id.btn_split);
        btnAddClip = findViewById(R.id.btn_add_clip);
        btnRemoveClip = findViewById(R.id.btn_remove_clip);
        btnExport = findViewById(R.id.btn_export);
        progressBar = findViewById(R.id.progress_bar);
        rgSpeed = findViewById(R.id.rg_speed);
        filterButtons = new Button[]{
                findViewById(R.id.btn_filter_normal),
                findViewById(R.id.btn_filter_hangat),
                findViewById(R.id.btn_filter_dingin),
                findViewById(R.id.btn_filter_bw),
                findViewById(R.id.btn_filter_vivid)
        };

        pickVideoLauncher = registerForActivityResult(
                new ActivityResultContracts.GetContent(),
                uri -> { if (uri != null) onVideoPicked(uri, false); });
        pickClipLauncher = registerForActivityResult(
                new ActivityResultContracts.GetContent(),
                uri -> { if (uri != null) onVideoPicked(uri, true); });

        findViewById(R.id.btn_back).setOnClickListener(v -> finish());
        btnPickVideo.setOnClickListener(v -> pickVideo(false));
        btnAddClip.setOnClickListener(v -> pickVideo(true));
        btnRemoveClip.setOnClickListener(v -> removeLastClip());
        btnPlayPause.setOnClickListener(v -> togglePlayPause());
        btnSplit.setOnClickListener(v -> onSplitClicked());
        btnExport.setOnClickListener(v -> {
            if (exporting) cancelExport();
            else onExportClicked();
        });

        sbStart.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override public void onProgressChanged(SeekBar s, int p, boolean fromUser) {
                if (!fromUser) return;
                trimStartSec = p;
                if (trimStartSec >= trimEndSec) {
                    trimEndSec = Math.min(durationSec, trimStartSec + 1);
                    sbEnd.setProgress(trimEndSec);
                }
                updateTrimLabels();
                if (player != null && playerReady) player.seekTo(trimStartSec * 1000L);
            }
            @Override public void onStartTrackingTouch(SeekBar s) {}
            @Override public void onStopTrackingTouch(SeekBar s) {}
        });
        sbEnd.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override public void onProgressChanged(SeekBar s, int p, boolean fromUser) {
                if (!fromUser) return;
                trimEndSec = p;
                if (trimEndSec <= trimStartSec) {
                    trimStartSec = Math.max(0, trimEndSec - 1);
                    sbStart.setProgress(trimStartSec);
                }
                updateTrimLabels();
            }
            @Override public void onStartTrackingTouch(SeekBar s) {}
            @Override public void onStopTrackingTouch(SeekBar s) {}
        });

        rgSpeed.setOnCheckedChangeListener((group, checkedId) -> {
            if (checkedId == R.id.rb_speed_05) speed = SPEEDS[0];
            else if (checkedId == R.id.rb_speed_075) speed = SPEEDS[1];
            else if (checkedId == R.id.rb_speed_10) speed = SPEEDS[2];
            else if (checkedId == R.id.rb_speed_125) speed = SPEEDS[3];
            else if (checkedId == R.id.rb_speed_15) speed = SPEEDS[4];
            else if (checkedId == R.id.rb_speed_20) speed = SPEEDS[5];
        });

        for (int i = 0; i < filterButtons.length; i++) {
            final int idx = i;
            filterButtons[i].setOnClickListener(v -> selectFilter(idx));
        }

        refreshControls();
    }

    @Override
    protected void onPause() {
        super.onPause();
        if (player != null && player.isPlaying()) {
            player.pause();
            btnPlayPause.setText("▶ Putar");
        }
        uiHandler.removeCallbacks(positionUpdater);
    }

    @Override
    protected void onDestroy() {
        try { FFmpegKit.cancel(); } catch (Throwable ignored) {}
        uiHandler.removeCallbacks(positionUpdater);
        if (player != null) {
            player.release();
            player = null;
        }
        super.onDestroy();
    }

    // ------------------------- Pilih video -------------------------

    private void pickVideo(boolean forMerge) {
        String perm = Build.VERSION.SDK_INT >= 33
                ? Manifest.permission.READ_MEDIA_VIDEO
                : Manifest.permission.READ_EXTERNAL_STORAGE;
        if (checkSelfPermission(perm) == PackageManager.PERMISSION_GRANTED) {
            openPicker(forMerge);
            return;
        }
        // GetContent memberi akses baca sekali pakai walau izin ditolak,
        // jadi picker tetap dibuka setelah permintaan izin.
        pendingMergePick = forMerge;
        requestPermissions(new String[]{perm}, REQ_VIDEO_PERMISSION);
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode == REQ_VIDEO_PERMISSION) openPicker(pendingMergePick);
    }

    private void openPicker(boolean forMerge) {
        if (forMerge) pickClipLauncher.launch("video/*");
        else pickVideoLauncher.launch("video/*");
    }

    private void onVideoPicked(Uri uri, boolean forMerge) {
        tvStatus.setText("Menyalin video...");
        copyUriToCache(uri, new FileCallback() {
            @Override public void onFile(File file) {
                if (file == null) {
                    toast("Gagal membaca video");
                    tvStatus.setText("Gagal membaca video");
                    return;
                }
                String name = uri.getLastPathSegment();
                if (name == null || name.length() > 40) name = "video." + extOf(file);
                long dur = probeDurationMs(file);
                boolean audio = probeHasAudio(file);
                Clip clip = new Clip(file, name, dur, audio);
                if (dur <= 0) {
                    toast("Video tidak bisa dibaca");
                    tvStatus.setText("Video tidak bisa dibaca");
                    return;
                }
                if (forMerge) {
                    clips.add(clip);
                    refreshClipList();
                    refreshControls();
                    tvStatus.setText("Klip ditambahkan (" + clips.size() + " klip)");
                } else {
                    setMainClip(clip);
                }
            }
        });
    }

    private void setMainClip(Clip clip) {
        clips.clear();
        clips.add(clip);
        durationSec = (int) (clip.durationMs / 1000);
        trimStartSec = 0;
        trimEndSec = durationSec;
        sbStart.setMax(Math.max(1, durationSec));
        sbEnd.setMax(Math.max(1, durationSec));
        sbStart.setProgress(0);
        sbEnd.setProgress(durationSec);
        updateTrimLabels();
        playerReady = false;
        needInitialSeek = true;
        player.setMediaItem(MediaItem.fromUri(Uri.fromFile(clip.file)));
        player.prepare();
        tvVideoInfo.setText(clip.name + " • " + fmtTime(durationSec)
                + (clip.hasAudio ? "" : " • tanpa audio"));
        refreshClipList();
        refreshControls();
        tvStatus.setText("Video siap diedit");
    }

    private void removeLastClip() {
        if (clips.size() <= 1) return;
        Clip removed = clips.remove(clips.size() - 1);
        try { removed.file.delete(); } catch (Exception ignored) {}
        refreshClipList();
        refreshControls();
        tvStatus.setText("Klip dihapus (" + clips.size() + " klip)");
    }

    private void refreshClipList() {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < clips.size(); i++) {
            Clip c = clips.get(i);
            sb.append(i + 1).append(". ").append(c.name)
                    .append(" (").append(fmtTime((int) (c.durationMs / 1000))).append(")");
            if (i == 0) sb.append(" — utama");
            if (i < clips.size() - 1) sb.append("\n");
        }
        tvClipList.setText(sb.toString());
    }

    private void refreshControls() {
        boolean hasVideo = !clips.isEmpty();
        sbStart.setEnabled(hasVideo && !exporting);
        sbEnd.setEnabled(hasVideo && !exporting);
        btnSplit.setEnabled(hasVideo && !exporting);
        btnAddClip.setEnabled(hasVideo && !exporting);
        btnRemoveClip.setEnabled(hasVideo && clips.size() > 1 && !exporting);
        btnPlayPause.setEnabled(hasVideo);
        btnExport.setEnabled(hasVideo);
        rgSpeed.setEnabled(hasVideo && !exporting);
        for (int i = 0; i < rgSpeed.getChildCount(); i++) {
            rgSpeed.getChildAt(i).setEnabled(hasVideo && !exporting);
        }
        for (Button b : filterButtons) b.setEnabled(hasVideo && !exporting);
        btnPickVideo.setEnabled(!exporting);
    }

    // ------------------------- Preview -------------------------

    private void togglePlayPause() {
        if (clips.isEmpty() || player == null) return;
        if (!playerReady) {
            toast("Video masih dimuat, tunggu sebentar");
            return;
        }
        if (player.isPlaying()) {
            player.pause();
            btnPlayPause.setText("▶ Putar");
            uiHandler.removeCallbacks(positionUpdater);
        } else {
            long pos = player.getCurrentPosition();
            if (pos < trimStartSec * 1000L || pos >= trimEndSec * 1000L) {
                player.seekTo(trimStartSec * 1000L);
            }
            player.play();
            btnPlayPause.setText("⏸ Jeda");
            uiHandler.post(positionUpdater);
        }
        updatePosition();
    }

    private void updatePosition() {
        if (player == null || clips.isEmpty()) return;
        int posSec = (int) (player.getCurrentPosition() / 1000);
        // Preview berputar di dalam area trim.
        if (player.isPlaying() && posSec >= trimEndSec) {
            player.seekTo(trimStartSec * 1000L);
            posSec = trimStartSec;
        }
        tvPosition.setText(fmtTime(posSec) + " / " + fmtTime(durationSec));
    }

    private void updateTrimLabels() {
        tvStartLabel.setText("Awal: " + fmtTime(trimStartSec));
        tvEndLabel.setText("Akhir: " + fmtTime(trimEndSec));
    }

    private void selectFilter(int idx) {
        filterIndex = idx;
        for (int i = 0; i < filterButtons.length; i++) {
            filterButtons[i].setBackgroundTintList(
                    android.content.res.ColorStateList.valueOf(
                            Color.parseColor(i == idx ? "#FF6B35" : "#1A212B")));
        }
        tvStatus.setText("Filter: " + FILTER_NAMES[idx]);
    }

    // ------------------------- Export -------------------------

    private void onExportClicked() {
        if (clips.isEmpty() || exporting) return;
        String stamp = new SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(new Date());
        if (clips.size() == 1) {
            Clip c = clips.get(0);
            File out = tempOutFile();
            String[] args = buildSingleCommand(c, trimStartSec, trimEndSec, out);
            long totalMs = (long) ((trimEndSec - trimStartSec) * 1000L / speed);
            exportQueue.add(new ExportJob(args, totalMs, out, "arkael_edit_" + stamp + ".mp4"));
        } else {
            File out = tempOutFile();
            ExportJob job = buildMergeJob(stamp, out);
            if (job == null) return;
            exportQueue.add(job);
        }
        runExportQueue();
    }

    private void onSplitClicked() {
        if (clips.isEmpty() || exporting) return;
        int posSec = player == null ? 0 : (int) (player.getCurrentPosition() / 1000);
        if (posSec <= trimStartSec || posSec >= trimEndSec) {
            toast("Putar dulu ke titik potong di dalam area trim");
            return;
        }
        Clip c = clips.get(0);
        String stamp = new SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(new Date());
        File out1 = tempOutFile();
        File out2 = tempOutFile();
        long total1 = (long) ((posSec - trimStartSec) * 1000L / speed);
        long total2 = (long) ((trimEndSec - posSec) * 1000L / speed);
        exportQueue.add(new ExportJob(
                buildSingleCommand(c, trimStartSec, posSec, out1), total1, out1,
                "arkael_edit_" + stamp + "_part1.mp4"));
        exportQueue.add(new ExportJob(
                buildSingleCommand(c, posSec, trimEndSec, out2), total2, out2,
                "arkael_edit_" + stamp + "_part2.mp4"));
        runExportQueue();
    }

    private void cancelExport() {
        exportQueue.clear();
        try { FFmpegKit.cancel(); } catch (Throwable ignored) {}
        tvStatus.setText("Export dibatalkan");
    }

    private void runExportQueue() {
        if (exportQueue.isEmpty()) {
            setExporting(false);
            return;
        }
        final ExportJob job = exportQueue.remove(0);
        setExporting(true);
        progressBar.setProgress(0);
        tvProgress.setText("Mengekspor: " + job.displayName + " (0%)");
        tvStatus.setText("Mengekspor " + job.displayName + "...");
        lastFfmpegLog = "";
        try {
            FFmpegKit.executeWithArgumentsAsync(job.args,
                    session -> {
                        if (ReturnCode.isSuccess(session.getReturnCode())) {
                            saveToGalleryAsync(job);
                        } else if (ReturnCode.isCancel(session.getReturnCode())) {
                            runOnUiThread(() -> {
                                exportQueue.clear();
                                setExporting(false);
                                progressBar.setProgress(0);
                                tvProgress.setText("Dibatalkan");
                                tvStatus.setText("Export dibatalkan");
                            });
                        } else {
                            runOnUiThread(() -> {
                                exportQueue.clear();
                                setExporting(false);
                                progressBar.setProgress(0);
                                tvProgress.setText("Gagal");
                                tvStatus.setText("Export gagal (kode " + session.getReturnCode() + "). "
                                        + shortLog(lastFfmpegLog));
                                toast("Export gagal");
                            });
                        }
                    },
                    log -> { lastFfmpegLog = log.getMessage(); },
                    statistics -> {
                        final int pct = (int) Math.min(100,
                                statistics.getTime() * 100L / Math.max(1, job.totalMs));
                        runOnUiThread(() -> {
                            progressBar.setProgress(pct);
                            tvProgress.setText("Mengekspor: " + job.displayName + " (" + pct + "%)");
                        });
                    });
        } catch (Throwable t) {
            // FFmpeg gagal jalan (mis. library native tidak bisa dimuat):
            // jangan sampai aplikasi ketutup, tampilkan saja penyebabnya.
            exportQueue.clear();
            setExporting(false);
            progressBar.setProgress(0);
            tvProgress.setText("Gagal");
            String why = t.getClass().getSimpleName()
                    + (t.getMessage() != null ? ": " + t.getMessage() : "");
            tvStatus.setText("Export tidak bisa jalan: " + why);
            toast("Export tidak bisa jalan");
        }
    }

    /** Potong baris log FFmpeg supaya muat ditampilkan di layar. */
    private static String shortLog(String s) {
        if (s == null) return "";
        s = s.trim();
        if (s.length() > 160) s = s.substring(s.length() - 160);
        return s;
    }

    private void setExporting(boolean on) {
        exporting = on;
        btnExport.setText(on ? "Batalkan Export" : "⬇ Export Video");
        refreshControls();
    }

    // ------------------------- Perintah FFmpeg -------------------------

    /** Argumen FFmpeg untuk 1 klip: trim + kecepatan + filter.
     *  Dikirim sebagai array (bukan satu string) supaya tidak ada risiko
     *  salah parsing tanda kutip di nama file. */
    private String[] buildSingleCommand(Clip clip, int startSec, int endSec, File out) {
        List<String> a = new ArrayList<>();
        a.add("-i");
        a.add(clip.file.getAbsolutePath());
        a.add("-ss");
        a.add(String.valueOf(startSec));
        a.add("-to");
        a.add(String.valueOf(endSec));
        String vf = videoFilter(false);
        if (!vf.isEmpty()) {
            a.add("-vf");
            a.add(vf);
        }
        if (clip.hasAudio) {
            if (speed != 1.0) {
                a.add("-af");
                a.add("atempo=" + speedStr());
            }
            a.add("-c:a");
            a.add("aac");
            a.add("-b:a");
            a.add("128k");
        } else {
            a.add("-an");
        }
        a.add("-c:v");
        a.add("libx264");
        a.add("-preset");
        a.add("veryfast");
        a.add("-crf");
        a.add("23");
        a.add("-pix_fmt");
        a.add("yuv420p");
        a.add("-movflags");
        a.add("+faststart");
        a.add("-y");
        a.add(out.getAbsolutePath());
        return a.toArray(new String[0]);
    }

    /** Pekerjaan merge: daftar concat + trim klip pertama + kecepatan + filter. */
    private ExportJob buildMergeJob(String stamp, File out) {
        try {
            File listFile = new File(getCacheDir(), "arkael_editor_concat_" + stamp + ".txt");
            StringBuilder list = new StringBuilder();
            for (int i = 0; i < clips.size(); i++) {
                Clip c = clips.get(i);
                list.append("file '").append(c.file.getAbsolutePath()).append("'\n");
                if (i == 0) {
                    list.append("inpoint ").append(trimStartSec).append("\n");
                    list.append("outpoint ").append(trimEndSec).append("\n");
                }
            }
            try (OutputStream o = new FileOutputStream(listFile)) {
                o.write(list.toString().getBytes("UTF-8"));
            }

            boolean allHaveAudio = true;
            long totalMs = 0;
            for (int i = 0; i < clips.size(); i++) {
                Clip c = clips.get(i);
                if (!c.hasAudio) allHaveAudio = false;
                long d = (i == 0) ? (trimEndSec - trimStartSec) * 1000L : c.durationMs;
                totalMs += d;
            }
            totalMs = (long) (totalMs / speed);

            List<String> a = new ArrayList<>();
            a.add("-f");
            a.add("concat");
            a.add("-safe");
            a.add("0");
            a.add("-i");
            a.add(listFile.getAbsolutePath());
            a.add("-vf");
            a.add(videoFilter(true));
            if (allHaveAudio) {
                if (speed != 1.0) {
                    a.add("-af");
                    a.add("atempo=" + speedStr());
                }
                a.add("-c:a");
                a.add("aac");
                a.add("-b:a");
                a.add("128k");
            } else {
                // Salah satu klip tanpa audio: hasil merge tanpa audio supaya concat tetap jalan.
                a.add("-an");
            }
            a.add("-c:v");
            a.add("libx264");
            a.add("-preset");
            a.add("veryfast");
            a.add("-crf");
            a.add("23");
            a.add("-pix_fmt");
            a.add("yuv420p");
            a.add("-movflags");
            a.add("+faststart");
            a.add("-y");
            a.add(out.getAbsolutePath());
            return new ExportJob(a.toArray(new String[0]), totalMs, out, "arkael_edit_" + stamp + "_merge.mp4");
        } catch (Exception e) {
            toast("Gagal menyiapkan merge: " + e.getMessage());
            return null;
        }
    }

    /** Rantai -vf. forMerge=true menormalisasi ukuran & fps dulu supaya concat stabil. */
    private String videoFilter(boolean forMerge) {
        StringBuilder vf = new StringBuilder();
        if (forMerge) vf.append("scale='min(1280,iw)':-2,fps=30");
        if (speed != 1.0) {
            if (vf.length() > 0) vf.append(",");
            vf.append("setpts=PTS/").append(speedStr());
        }
        if (!FILTER_CHAINS[filterIndex].isEmpty()) {
            if (vf.length() > 0) vf.append(",");
            vf.append(FILTER_CHAINS[filterIndex]);
        }
        return vf.toString();
    }

    private String speedStr() {
        if (speed == 0.5) return "0.5";
        if (speed == 0.75) return "0.75";
        if (speed == 1.25) return "1.25";
        if (speed == 1.5) return "1.5";
        if (speed == 2.0) return "2.0";
        return "1.0";
    }

    // ------------------------- Simpan ke galeri -------------------------

    private void saveToGalleryAsync(final ExportJob job) {
        new Thread(() -> {
            boolean ok = saveToGallery(job.outFile, job.displayName);
            try { job.outFile.delete(); } catch (Exception ignored) {}
            final boolean saved = ok;
            runOnUiThread(() -> {
                progressBar.setProgress(100);
                if (saved) {
                    tvProgress.setText("Selesai: " + job.displayName);
                    tvStatus.setText("Tersimpan di Movies/ArkaelManager: " + job.displayName);
                    toast("Video tersimpan di Movies/ArkaelManager");
                } else {
                    tvProgress.setText("Gagal menyimpan");
                    tvStatus.setText("Export selesai tapi gagal menyimpan ke galeri");
                    toast("Gagal menyimpan ke galeri");
                }
                runExportQueue();
            });
        }).start();
    }

    private boolean saveToGallery(File tmpFile, String displayName) {
        try {
            ContentValues v = new ContentValues();
            v.put(MediaStore.Video.Media.DISPLAY_NAME, displayName);
            v.put(MediaStore.Video.Media.MIME_TYPE, "video/mp4");
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                v.put(MediaStore.Video.Media.RELATIVE_PATH,
                        Environment.DIRECTORY_MOVIES + "/ArkaelManager");
                v.put(MediaStore.Video.Media.IS_PENDING, 1);
            } else {
                File dir = new File(Environment.getExternalStoragePublicDirectory(
                        Environment.DIRECTORY_MOVIES), "ArkaelManager");
                if (!dir.exists()) dir.mkdirs();
                v.put(MediaStore.Video.Media.DATA,
                        new File(dir, displayName).getAbsolutePath());
            }
            Uri uri = getContentResolver().insert(
                    MediaStore.Video.Media.EXTERNAL_CONTENT_URI, v);
            if (uri == null) return false;
            try (InputStream in = new FileInputStream(tmpFile);
                 OutputStream out = getContentResolver().openOutputStream(uri)) {
                if (out == null) return false;
                byte[] buf = new byte[8192];
                int n;
                while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                ContentValues done = new ContentValues();
                done.put(MediaStore.Video.Media.IS_PENDING, 0);
                getContentResolver().update(uri, done, null, null);
            }
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    // ------------------------- Helper -------------------------

    private File tempOutFile() {
        return new File(getCacheDir(),
                "arkael_editor_out_" + System.currentTimeMillis() + "_" + (cacheCounter++) + ".mp4");
    }

    private void copyUriToCache(Uri uri, final FileCallback done) {
        new Thread(() -> {
            try {
                String ext = "mp4";
                String mime = getContentResolver().getType(uri);
                if (mime != null) {
                    String e = MimeTypeMap.getSingleton().getExtensionFromMimeType(mime);
                    if (e != null && !e.isEmpty()) ext = e;
                }
                File out = new File(getCacheDir(),
                        "arkael_editor_in_" + System.currentTimeMillis() + "_" + (cacheCounter++) + "." + ext);
                try (InputStream in = getContentResolver().openInputStream(uri);
                     OutputStream o = new FileOutputStream(out)) {
                    if (in == null) throw new IllegalStateException("tidak bisa dibuka");
                    byte[] buf = new byte[8192];
                    int n;
                    while ((n = in.read(buf)) > 0) o.write(buf, 0, n);
                }
                final File result = out;
                runOnUiThread(() -> done.onFile(result));
            } catch (Exception e) {
                runOnUiThread(() -> done.onFile(null));
            }
        }).start();
    }

    private long probeDurationMs(File f) {
        MediaMetadataRetriever r = new MediaMetadataRetriever();
        try {
            r.setDataSource(f.getAbsolutePath());
            String d = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION);
            return d != null ? Long.parseLong(d) : 0;
        } catch (Exception e) {
            return 0;
        } finally {
            try { r.release(); } catch (Exception ignored) {}
        }
    }

    private boolean probeHasAudio(File f) {
        MediaMetadataRetriever r = new MediaMetadataRetriever();
        try {
            r.setDataSource(f.getAbsolutePath());
            String a = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_HAS_AUDIO);
            return "yes".equals(a);
        } catch (Exception e) {
            return true;
        } finally {
            try { r.release(); } catch (Exception ignored) {}
        }
    }

    private static String extOf(File f) {
        String n = f.getName();
        int dot = n.lastIndexOf('.');
        return dot >= 0 ? n.substring(dot + 1) : "mp4";
    }

    private static String fmtTime(int sec) {
        return String.format(Locale.US, "%d:%02d", sec / 60, sec % 60);
    }

    private void toast(String msg) {
        Toast.makeText(this, msg, Toast.LENGTH_SHORT).show();
    }
}
