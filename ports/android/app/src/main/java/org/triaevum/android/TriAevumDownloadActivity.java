package org.triaevum.android;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.res.AssetFileDescriptor;
import android.graphics.Matrix;
import android.graphics.SurfaceTexture;
import android.media.AudioManager;
import android.media.MediaPlayer;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Log;
import android.view.Surface;
import android.view.TextureView;
import android.view.View;
import android.view.WindowManager;
import android.view.animation.AlphaAnimation;
import android.content.SharedPreferences;
import android.view.animation.Animation;
import android.widget.Button;
import android.widget.ImageView;
import android.widget.ProgressBar;
import android.widget.TextView;

import androidx.core.view.WindowCompat;
import androidx.core.view.WindowInsetsCompat;
import androidx.core.view.WindowInsetsControllerCompat;
import androidx.documentfile.provider.DocumentFile;

import java.io.BufferedInputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

/**
 * Seleciona e processa a pasta da ROM do jogo, copia os arquivos necessários
 * para o diretório de dados do app e inicia o jogo.
 */
public class TriAevumDownloadActivity extends Activity {

    private static final String TAG = "TriAevumDownloader";
    private static final int REQUEST_CODE_PICK_ROM_DIR = 1001;
    private static final int REQUEST_CODE_STORAGE_PERMISSION = 1002;
    private static final String PREFS_NAME = "org.triaevum.android_preferences";
    private static final String PREF_ROM_DIR_URI = "selected_rom_directory_uri";

    private TextureView mTextureTitleVideo;
    private MediaPlayer mMediaPlayer;
    private MediaPlayer mMusicPlayer;
    private Surface mVideoSurface;
    private int mVideoWidth = 0;
    private int mVideoHeight = 0;
    private boolean mIsVideoPrepared = false;

    private TextView mTvStatus;
    private TextView mTvPercent;
    private TextView mTvDetails;
    private TextView mTvTouchToStart;
    private ProgressBar mPbDownload;
    private Button mBtnAction;
    private Button mBtnChangeDirectory;
    private View mLayoutProgressDetails;
    private View mRootLayout;

    private final Handler mMainHandler = new Handler(Looper.getMainLooper());
    private final ExecutorService mExecutor = Executors.newSingleThreadExecutor();
    private volatile boolean mIsDownloading = false;
    private volatile boolean mReadyToStart = false;

    public static boolean isGameInstalled(Context context) {
        File root = context.getExternalFilesDir(null);
        if (root == null) return false;
        File romfs = new File(root, "romfs.bin");
        File code = new File(root, "code.bin");
        File manifest = new File(root, "process-manifest.json");
        return romfs.isFile() && romfs.length() > 100_000_000L
                && code.isFile() && code.length() > 0
                && manifest.isFile() && manifest.length() > 0;
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            getWindow().getAttributes().layoutInDisplayCutoutMode =
                WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES;
        }
        WindowCompat.setDecorFitsSystemWindows(getWindow(), false);
        hideSystemBars();

        setContentView(R.layout.activity_downloader);

        mRootLayout            = findViewById(R.id.layout_downloader_root);
        mTextureTitleVideo     = findViewById(R.id.texture_title_video);
        mTvStatus              = findViewById(R.id.tv_download_status);
        mTvPercent             = findViewById(R.id.tv_download_percent);
        mTvDetails             = findViewById(R.id.tv_download_details);
        mTvTouchToStart        = findViewById(R.id.tv_touch_to_start);
        mPbDownload            = findViewById(R.id.pb_download);
        mBtnAction             = findViewById(R.id.btn_download_action);
        mBtnChangeDirectory    = findViewById(R.id.btn_change_directory);
        mLayoutProgressDetails = findViewById(R.id.layout_progress_details);

        setupTitleVideo();
        initBackgroundMusic();

        mRootLayout.setOnClickListener(v -> {
            if (mReadyToStart) {
                launchGame();
            }
        });
        mRootLayout.setOnLongClickListener(v -> {
            pickRomDirectory();
            return true;
        });

        mLayoutProgressDetails.setVisibility(View.GONE);

        SharedPreferences prefs = getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
        String savedDirUri = prefs.getString(PREF_ROM_DIR_URI, null);

        if (isGameInstalled(this)) {
            mReadyToStart = true;
            mBtnAction.setVisibility(View.GONE);
            mBtnAction.setText("Iniciar Jogo");
            mBtnAction.setOnClickListener(v -> launchGame());
            mBtnChangeDirectory.setVisibility(View.GONE);
            mBtnChangeDirectory.setOnClickListener(v -> pickRomDirectory());
            mTvStatus.setText("ROM pronta para jogar!");
            mTvTouchToStart.setVisibility(View.VISIBLE);
            AlphaAnimation pulse = new AlphaAnimation(0.25f, 1.0f);
            pulse.setDuration(600);
            pulse.setRepeatMode(Animation.REVERSE);
            pulse.setRepeatCount(Animation.INFINITE);
            mTvTouchToStart.startAnimation(pulse);
        } else {
            mBtnAction.setVisibility(View.VISIBLE);
            mBtnAction.setText("Selecionar Pasta da ROM");
            mTvStatus.setText("Selecione o diretório onde estão os arquivos da ROM para começar");
            mBtnAction.setOnClickListener(v -> requestStoragePermissionAndPickRomDirectory());
            mBtnChangeDirectory.setVisibility(View.GONE);
            mTvTouchToStart.setVisibility(View.GONE);
        }
    }

    private void setupReadyToStart() {
        File targetDir = getExternalFilesDir(null);
        if (targetDir != null) {
            unpackBundledAssets(targetDir);
            new File(targetDir, "resources").mkdirs();
            new File(targetDir, "savedata").mkdirs();
            new File(targetDir, "shader_cache").mkdirs();

            File romfsActive = new File(targetDir, "romfs.bin");
            File romfsOrig = new File(targetDir, "romfs.original.bin");
            File romfsPt = new File(targetDir, "romfs.pt.bin");
            if (!romfsOrig.exists() && romfsActive.exists() && romfsActive.length() != PtBrRomFsPatcher.EXPECTED_PTBR_ROMFS_SIZE) {
                try {
                    Files.copy(romfsActive.toPath(), romfsOrig.toPath());
                } catch (Exception ignored) {}
            }
            if (!romfsPt.exists() && romfsOrig.exists()) {
                PtBrRomFsPatcher.applyTranslationPack(this, romfsOrig, romfsPt, null);
            }
            if (java.util.Locale.getDefault().getLanguage().equals("pt")) {
                TriAevumConfigManager cfg = new TriAevumConfigManager(this);
                if (!"pt".equalsIgnoreCase(cfg.getLanguageCode())) {
                    cfg.setLanguageCode("pt");
                }
            }
        }
        mReadyToStart = true;
        mIsDownloading = false;
        mTvStatus.setText("ROM pronta para jogar!");
        mPbDownload.setProgress(100);
        mTvPercent.setText("100%");
        mLayoutProgressDetails.setVisibility(View.GONE);
        mBtnAction.setVisibility(View.GONE);
        if (mBtnChangeDirectory != null) {
            mBtnChangeDirectory.setVisibility(View.GONE);
        }
        mTvTouchToStart.setVisibility(View.VISIBLE);
        AlphaAnimation pulse = new AlphaAnimation(0.25f, 1.0f);
        pulse.setDuration(600);
        pulse.setRepeatMode(Animation.REVERSE);
        pulse.setRepeatCount(Animation.INFINITE);
        mTvTouchToStart.startAnimation(pulse);
    }

    private void setupTitleVideo() {
        if (mTextureTitleVideo == null) return;

        mTextureTitleVideo.setSurfaceTextureListener(new TextureView.SurfaceTextureListener() {
            @Override
            public void onSurfaceTextureAvailable(SurfaceTexture surfaceTexture, int width, int height) {
                mVideoSurface = new Surface(surfaceTexture);
                initMediaPlayer();
            }

            @Override
            public void onSurfaceTextureSizeChanged(SurfaceTexture surfaceTexture, int width, int height) {
                adjustVideoAspectRatio(width, height);
            }

            @Override
            public boolean onSurfaceTextureDestroyed(SurfaceTexture surfaceTexture) {
                releaseMediaPlayer();
                if (mVideoSurface != null) {
                    mVideoSurface.release();
                    mVideoSurface = null;
                }
                return true;
            }

            @Override
            public void onSurfaceTextureUpdated(SurfaceTexture surfaceTexture) {
            }
        });

        mTextureTitleVideo.addOnLayoutChangeListener((v, left, top, right, bottom, oldLeft, oldTop, oldRight, oldBottom) -> {
            int width = right - left;
            int height = bottom - top;
            if (width > 0 && height > 0) {
                adjustVideoAspectRatio(width, height);
            }
        });
    }

    private synchronized void initMediaPlayer() {
        if (mVideoSurface == null || !mVideoSurface.isValid()) return;

        releaseMediaPlayer();

        try {
            mMediaPlayer = new MediaPlayer();
            mMediaPlayer.setSurface(mVideoSurface);

            boolean sourceSet = false;
            try {
                AssetFileDescriptor afd = getAssets().openFd("title.mp4");
                mMediaPlayer.setDataSource(afd.getFileDescriptor(), afd.getStartOffset(), afd.getLength());
                afd.close();
                sourceSet = true;
            } catch (Exception e) {
                Log.w(TAG, "Não foi possível abrir title.mp4 via openFd, tentando extração de fallback...", e);
            }

            if (!sourceSet) {
                File cacheFile = new File(getCacheDir(), "title.mp4");
                if (!cacheFile.exists() || cacheFile.length() == 0) {
                    try (InputStream in = getAssets().open("title.mp4");
                         OutputStream out = new FileOutputStream(cacheFile)) {
                        byte[] buffer = new byte[65536];
                        int bytesRead;
                        while ((bytesRead = in.read(buffer)) != -1) {
                            out.write(buffer, 0, bytesRead);
                        }
                    }
                }
                mMediaPlayer.setDataSource(cacheFile.getAbsolutePath());
            }

            mMediaPlayer.setAudioStreamType(AudioManager.STREAM_MUSIC);
            mMediaPlayer.setVolume(0.0f, 0.0f);
            mMediaPlayer.setLooping(true);

            mMediaPlayer.setOnPreparedListener(mp -> {
                mIsVideoPrepared = true;
                mVideoWidth = mp.getVideoWidth();
                mVideoHeight = mp.getVideoHeight();
                if (mTextureTitleVideo != null) {
                    adjustVideoAspectRatio(mTextureTitleVideo.getWidth(), mTextureTitleVideo.getHeight());
                }
                mp.start();
            });

            mMediaPlayer.setOnVideoSizeChangedListener((mp, width, height) -> {
                mVideoWidth = width;
                mVideoHeight = height;
                if (mTextureTitleVideo != null) {
                    adjustVideoAspectRatio(mTextureTitleVideo.getWidth(), mTextureTitleVideo.getHeight());
                }
            });

            mMediaPlayer.setOnCompletionListener(mp -> {
                try {
                    mp.seekTo(0);
                    mp.start();
                } catch (Exception ignored) {}
            });

            mMediaPlayer.setOnErrorListener((mp, what, extra) -> {
                Log.e(TAG, "Erro no MediaPlayer de title: what=" + what + ", extra=" + extra);
                releaseMediaPlayer();
                return true;
            });

            mMediaPlayer.prepareAsync();
        } catch (Exception e) {
            Log.e(TAG, "Falha ao inicializar reprodução do vídeo de title", e);
            releaseMediaPlayer();
        }
    }

    private synchronized void initBackgroundMusic() {
        releaseBackgroundMusic();
        try {
            mMusicPlayer = MediaPlayer.create(this, R.raw.song);
            if (mMusicPlayer != null) {
                mMusicPlayer.setAudioStreamType(AudioManager.STREAM_MUSIC);
                mMusicPlayer.setLooping(true);
                mMusicPlayer.setOnCompletionListener(mp -> {
                    try {
                        mp.seekTo(0);
                        mp.start();
                    } catch (Exception ignored) {}
                });
                mMusicPlayer.start();
            }
        } catch (Exception e) {
            Log.e(TAG, "Falha ao iniciar reprodução da música de title (song.mp3)", e);
        }
    }

    private synchronized void releaseBackgroundMusic() {
        if (mMusicPlayer != null) {
            try {
                if (mMusicPlayer.isPlaying()) {
                    mMusicPlayer.stop();
                }
            } catch (Exception ignored) {}
            try {
                mMusicPlayer.reset();
                mMusicPlayer.release();
            } catch (Exception ignored) {}
            mMusicPlayer = null;
        }
    }

    private void adjustVideoAspectRatio(int viewWidth, int viewHeight) {
        if (mTextureTitleVideo == null || mVideoWidth <= 0 || mVideoHeight <= 0 || viewWidth <= 0 || viewHeight <= 0) {
            return;
        }

        float viewRatio = (float) viewWidth / (float) viewHeight;
        float videoRatio = (float) mVideoWidth / (float) mVideoHeight;

        float scaleX = 1.0f;
        float scaleY = 1.0f;

        if (viewRatio > videoRatio) {
            scaleY = viewRatio / videoRatio;
        } else {
            scaleX = videoRatio / viewRatio;
        }

        Matrix matrix = new Matrix();
        matrix.setScale(scaleX, scaleY, viewWidth / 2.0f, viewHeight / 2.0f);
        mTextureTitleVideo.setTransform(matrix);
    }

    private synchronized void releaseMediaPlayer() {
        mIsVideoPrepared = false;
        if (mMediaPlayer != null) {
            try {
                if (mMediaPlayer.isPlaying()) {
                    mMediaPlayer.stop();
                }
            } catch (Exception ignored) {}
            try {
                mMediaPlayer.reset();
                mMediaPlayer.release();
            } catch (Exception ignored) {}
            mMediaPlayer = null;
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        hideSystemBars();
        if (mMediaPlayer != null && mIsVideoPrepared) {
            try {
                if (!mMediaPlayer.isPlaying()) {
                    mMediaPlayer.start();
                }
            } catch (Exception ignored) {}
        } else if (mVideoSurface != null && mVideoSurface.isValid() && mMediaPlayer == null) {
            initMediaPlayer();
        }

        if (mMusicPlayer != null) {
            try {
                if (!mMusicPlayer.isPlaying()) {
                    mMusicPlayer.start();
                }
            } catch (Exception ignored) {}
        } else {
            initBackgroundMusic();
        }
    }

    @Override
    protected void onPause() {
        super.onPause();
        if (mMediaPlayer != null && mIsVideoPrepared) {
            try {
                if (mMediaPlayer.isPlaying()) {
                    mMediaPlayer.pause();
                }
            } catch (Exception ignored) {}
        }
        if (mMusicPlayer != null) {
            try {
                if (mMusicPlayer.isPlaying()) {
                    mMusicPlayer.pause();
                }
            } catch (Exception ignored) {}
        }
    }

    @Override
    protected void onDestroy() {
        super.onDestroy();
        releaseMediaPlayer();
        releaseBackgroundMusic();
        if (mVideoSurface != null) {
            mVideoSurface.release();
            mVideoSurface = null;
        }
    }

    private void hideSystemBars() {
        try {
            WindowInsetsControllerCompat controller =
                WindowCompat.getInsetsController(getWindow(), getWindow().getDecorView());
            if (controller != null) {
                controller.hide(WindowInsetsCompat.Type.systemBars());
                controller.setSystemBarsBehavior(
                    WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE);
            }
        } catch (Exception ignored) {}
    }

    private synchronized void launchGame() {
        // Re-verificar se o jogo está instalado antes de iniciar
        if (!isGameInstalled(this)) {
            mReadyToStart = false;
            mMainHandler.post(() -> {
                mTvStatus.setText("Arquivos do jogo não encontrados. Selecione a pasta da ROM novamente.");
                mBtnAction.setVisibility(View.VISIBLE);
                mBtnAction.setText("Selecionar Pasta da ROM");
                mBtnAction.setOnClickListener(v -> requestStoragePermissionAndPickRomDirectory());
                if (mBtnChangeDirectory != null) mBtnChangeDirectory.setVisibility(View.GONE);
                mTvTouchToStart.setVisibility(View.GONE);
                mTvTouchToStart.clearAnimation();
            });
            return;
        }
        releaseMediaPlayer();
        releaseBackgroundMusic();
        Intent intent = new Intent(this, TriAevumActivity.class);
        intent.addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP | Intent.FLAG_ACTIVITY_SINGLE_TOP);
        startActivity(intent);
        finish();
    }

    private void checkAndRequestStoragePermission() {
        if (TriAevumStoragePermission.hasAccess(this)) return;
        if (!TriAevumStoragePermission.request(this, REQUEST_CODE_STORAGE_PERMISSION)) {
            showError("Não foi possível abrir a tela de permissão. Em Configurações > Apps > OOT3D > Permissões, ative 'Permitir gerenciar todos os arquivos'.");
        }
    }

    private void requestStoragePermissionAndPickRomDirectory() {
        if (TriAevumStoragePermission.hasAccess(this)) {
            pickRomDirectory();
        } else {
            checkAndRequestStoragePermission();
        }
    }

    private void pickRomDirectory() {
        Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT_TREE);
        intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION |
                        Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION |
                        Intent.FLAG_GRANT_PREFIX_URI_PERMISSION);
        startActivityForResult(intent, REQUEST_CODE_PICK_ROM_DIR);
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode == REQUEST_CODE_STORAGE_PERMISSION) {
            boolean allGranted = grantResults.length > 0;
            for (int r : grantResults) {
                if (r != PackageManager.PERMISSION_GRANTED) { allGranted = false; break; }
            }
            if (allGranted) {
                pickRomDirectory();
            } else {
                showError("Permissão de armazenamento necessária para acessar a pasta da ROM");
            }
        }
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode == REQUEST_CODE_STORAGE_PERMISSION) {
            // Voltou das configurações: só segue se a permissão foi realmente concedida
            if (TriAevumStoragePermission.hasAccess(this)) {
                pickRomDirectory();
            } else {
                showError("Permissão negada. Ative 'Permitir gerenciar todos os arquivos' para o app e toque em Selecionar Pasta da ROM de novo.");
            }
            return;
        }
        if (requestCode == REQUEST_CODE_PICK_ROM_DIR && resultCode == RESULT_OK && data != null) {
            Uri uri = data.getData();
            if (uri != null) {
                try {
                    getContentResolver().takePersistableUriPermission(uri,
                        Intent.FLAG_GRANT_READ_URI_PERMISSION);
                } catch (Exception e) {
                    Log.w(TAG, "Falha ao obter permissão persistente para a pasta", e);
                }

                // Salvar o diretório selecionado nas SharedPreferences
                getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                    .edit()
                    .putString(PREF_ROM_DIR_URI, uri.toString())
                    .apply();

                scanAndProcessRomDirectory(uri);
            }
        }
    }

    private static class RomDiscoveryResult {
        DocumentFile codeBin;
        DocumentFile romfsBin;
        DocumentFile exheaderBin;
        DocumentFile romContainerFile;

        boolean hasExtractedFiles() {
            return codeBin != null && romfsBin != null;
        }

        boolean hasAnyGameData() {
            return hasExtractedFiles() || romContainerFile != null;
        }
    }

    private RomDiscoveryResult discoverRomFiles(DocumentFile dir) {
        RomDiscoveryResult res = new RomDiscoveryResult();
        DocumentFile[] files = dir.listFiles();
        if (files == null) return res;

        for (DocumentFile f : files) {
            if (f.isFile()) {
                inspectFileForRom(f, res);
            }
        }

        // Se não achou no diretório raiz, verificar subpastas imediatas (1 nível)
        if (!res.hasAnyGameData()) {
            for (DocumentFile f : files) {
                if (f.isDirectory()) {
                    DocumentFile[] sub = f.listFiles();
                    if (sub != null) {
                        for (DocumentFile sf : sub) {
                            if (sf.isFile()) {
                                inspectFileForRom(sf, res);
                            }
                        }
                    }
                    if (res.hasAnyGameData()) {
                        break;
                    }
                }
            }
        }

        return res;
    }

    private void inspectFileForRom(DocumentFile f, RomDiscoveryResult res) {
        String name = f.getName();
        if (name == null) return;
        String lower = name.toLowerCase(Locale.ROOT);

        if ("code.bin".equals(lower)) {
            res.codeBin = f;
        } else if ("romfs.bin".equals(lower)) {
            res.romfsBin = f;
        } else if ("exheader.bin".equals(lower)) {
            res.exheaderBin = f;
        } else if (lower.endsWith(".3ds") || lower.endsWith(".cci")) {
            if (res.romContainerFile == null) {
                res.romContainerFile = f;
            }
        }
    }

    private void scanAndProcessRomDirectory(Uri treeUri) {
        if (mIsDownloading) return;
        mIsDownloading = true;

        mMainHandler.post(() -> {
            mBtnAction.setVisibility(View.GONE);
            mTvTouchToStart.setVisibility(View.GONE);
            mLayoutProgressDetails.setVisibility(View.VISIBLE);
            mTvStatus.setText("Procurando arquivos da ROM no diretório...");
            mPbDownload.setIndeterminate(true);
            mTvPercent.setText("");
            mTvDetails.setText("Examinando pasta selecionada...");
        });

        mExecutor.execute(() -> {
            File targetDir = getExternalFilesDir(null);
            if (targetDir == null) {
                showError("Armazenamento externo indisponível");
                return;
            }
            if (!targetDir.exists()) targetDir.mkdirs();

            try {
                DocumentFile pickedDir = DocumentFile.fromTreeUri(this, treeUri);
                if (pickedDir == null || !pickedDir.exists() || !pickedDir.isDirectory()) {
                    showError("Pasta selecionada não encontrada ou inacessível.");
                    return;
                }

                RomDiscoveryResult result = discoverRomFiles(pickedDir);

                if (!result.hasAnyGameData()) {
                    showError("Nenhum arquivo da ROM (.3ds, .cci ou code.bin/romfs.bin) encontrado no diretório selecionado.");
                    return;
                }

                if (result.hasExtractedFiles()) {
                    processExtractedRomFiles(result, targetDir);
                } else {
                    processRomContainerFile(result.romContainerFile, targetDir);
                }

            } catch (Exception e) {
                Log.e(TAG, "Erro ao processar diretório da ROM", e);
                showError("Erro ao processar ROM: " + e.getMessage());
            }
        });
    }

    private void processExtractedRomFiles(RomDiscoveryResult result, File targetDir) throws Exception {
        mMainHandler.post(() -> {
            mTvStatus.setText("Arquivos da ROM encontrados! Preparando jogo...");
            mPbDownload.setIndeterminate(false);
            mPbDownload.setProgress(0);
            mTvPercent.setText("0%");
            mTvDetails.setText("Copiando arquivos necessários...");
        });

        long totalBytes = result.codeBin.length() + result.romfsBin.length();
        if (result.exheaderBin != null) {
            totalBytes += result.exheaderBin.length();
        }
        if (totalBytes <= 0) totalBytes = 480_000_000L;

        long[] copiedBytes = new long[]{0};

        // 1. Copiar code.bin
        File destCode = new File(targetDir, "code.bin");
        copyDocumentToFile(result.codeBin, destCode, "Copiando code.bin", totalBytes, copiedBytes);

        // Adaptar USA code se necessário
        try {
            byte[] codeBytes = Files.readAllBytes(destCode.toPath());
            String codeSha = CtrRomExtractor.sha256Hex(codeBytes);
            if ("ef210566e1d9d16879a746dfb063fcbad232f0171d860de906531ecc526cc020".equalsIgnoreCase(codeSha)) {
                mMainHandler.post(() -> mTvDetails.setText("Adaptando executável regional..."));
                codeBytes = CtrRomExtractor.adaptUsaCodeToEur(this, codeBytes);
                try (FileOutputStream fos = new FileOutputStream(destCode)) {
                    fos.write(codeBytes);
                }
            }
        } catch (Exception e) {
            Log.w(TAG, "Aviso ao verificar hash do code.bin", e);
        }

        // 2. Copiar exheader.bin se presente
        if (result.exheaderBin != null) {
            File destExheader = new File(targetDir, "exheader.bin");
            copyDocumentToFile(result.exheaderBin, destExheader, "Copiando exheader.bin", totalBytes, copiedBytes);
        }

        // 3. Copiar romfs.bin
        File destRomfs = new File(targetDir, "romfs.bin");
        copyDocumentToFile(result.romfsBin, destRomfs, "Copiando romfs.bin", totalBytes, copiedBytes);

        // Normalizar romfs se necessário
        try {
            CtrRomExtractor.normalizeRomFsIfNeeded(destRomfs);
        } catch (Exception e) {
            Log.w(TAG, "Aviso ao normalizar RomFS", e);
        }

        // Criar romfs.original.bin como master original
        File romfsOrig = new File(targetDir, "romfs.original.bin");
        if (!romfsOrig.exists()) {
            try {
                Files.copy(destRomfs.toPath(), romfsOrig.toPath());
            } catch (Exception ignored) {}
        }

        // Aplicar tradução PT-BR embutida no romfs.pt.bin
        File romfsPt = new File(targetDir, "romfs.pt.bin");
        mMainHandler.post(() -> {
            mTvStatus.setText("Aplicando tradução PT-BR...");
            mTvDetails.setText("Modificando diálogos e texturas...");
        });
        PtBrRomFsPatcher.applyTranslationPack(this, romfsOrig.exists() ? romfsOrig : destRomfs, romfsPt, (msg, pct) -> {
            mMainHandler.post(() -> {
                mTvDetails.setText(msg);
                mPbDownload.setProgress(pct);
                mTvPercent.setText(pct + "%");
            });
        });

        // 4. Descompactar bundled assets (launch config, overrides, manifest)
        unpackBundledAssets(targetDir);

        if (java.util.Locale.getDefault().getLanguage().equals("pt")) {
            TriAevumConfigManager cfgMgr = new TriAevumConfigManager(this);
            cfgMgr.setLanguageCode("pt");
        }

        // 5. Criar diretórios obrigatórios
        new File(targetDir, "resources").mkdirs();
        new File(targetDir, "savedata").mkdirs();

        mMainHandler.post(this::setupReadyToStart);
    }

    private void processRomContainerFile(DocumentFile romContainerFile, File targetDir) throws Exception {
        mMainHandler.post(() -> {
            mTvStatus.setText("ROM encontrada: " + romContainerFile.getName());
            mPbDownload.setIndeterminate(false);
            mPbDownload.setProgress(0);
            mTvPercent.setText("0%");
            mTvDetails.setText("Copiando arquivo de ROM para processamento...");
        });

        long romLength = romContainerFile.length();
        long[] copied = new long[]{0};
        File tempRomFile = new File(targetDir, "temp_rom.3ds");
        copyDocumentToFile(romContainerFile, tempRomFile, "Copiando ROM", romLength, copied);

        CtrRomExtractor.extractRom(this, tempRomFile, targetDir, (stage, percent) -> {
            mMainHandler.post(() -> {
                mTvStatus.setText(stage);
                mPbDownload.setProgress(percent);
                mTvPercent.setText(percent + "%");
                mTvDetails.setText("Extraindo e convertendo ROM...");
            });
        });

        tempRomFile.delete();

        // Criar romfs.original.bin e romfs.pt.bin
        File destRomfs = new File(targetDir, "romfs.bin");
        File romfsOrig = new File(targetDir, "romfs.original.bin");
        if (!romfsOrig.exists() && destRomfs.exists()) {
            try {
                Files.copy(destRomfs.toPath(), romfsOrig.toPath());
            } catch (Exception ignored) {}
        }

        File romfsPt = new File(targetDir, "romfs.pt.bin");
        mMainHandler.post(() -> {
            mTvStatus.setText("Aplicando tradução PT-BR...");
            mTvDetails.setText("Modificando diálogos e texturas...");
        });
        PtBrRomFsPatcher.applyTranslationPack(this, romfsOrig.exists() ? romfsOrig : destRomfs, romfsPt, (msg, pct) -> {
            mMainHandler.post(() -> {
                mTvDetails.setText(msg);
                mPbDownload.setProgress(pct);
                mTvPercent.setText(pct + "%");
            });
        });

        unpackBundledAssets(targetDir);

        if (java.util.Locale.getDefault().getLanguage().equals("pt")) {
            TriAevumConfigManager cfgMgr = new TriAevumConfigManager(this);
            cfgMgr.setLanguageCode("pt");
        }

        new File(targetDir, "resources").mkdirs();
        new File(targetDir, "savedata").mkdirs();

        mMainHandler.post(this::setupReadyToStart);
    }

    private void copyDocumentToFile(DocumentFile source, File destination, String label, long totalExpectedBytes, long[] bytesOffsetSoFar) throws IOException {
        Uri uri = source.getUri();
        long lastUiUpdate = 0;
        try (InputStream in = getContentResolver().openInputStream(uri);
             OutputStream out = new FileOutputStream(destination)) {
            if (in == null) throw new IOException("Não foi possível ler " + source.getName());
            byte[] buffer = new byte[1024 * 1024]; // 1MB buffer
            int read;
            while ((read = in.read(buffer)) != -1) {
                out.write(buffer, 0, read);
                bytesOffsetSoFar[0] += read;
                long now = SystemClock.elapsedRealtime();
                if (now - lastUiUpdate > 100) {
                    lastUiUpdate = now;
                    final long current = bytesOffsetSoFar[0];
                    final int pct = totalExpectedBytes > 0 ? (int) Math.min(100, (current * 100) / totalExpectedBytes) : 0;
                    mMainHandler.post(() -> {
                        mPbDownload.setProgress(pct);
                        mTvPercent.setText(pct + "%");
                        double currentMB = current / (1024.0 * 1024.0);
                        double totalMB = totalExpectedBytes / (1024.0 * 1024.0);
                        mTvDetails.setText(String.format(Locale.US, "%s (%.1f MB / %.1f MB)", label, currentMB, totalMB));
                    });
                }
            }
            out.flush();
        }
    }

    private void showError(String msg) {
        mIsDownloading = false;
        mMainHandler.post(() -> {
            mTvStatus.setText(msg);
            mPbDownload.setIndeterminate(false);
            mPbDownload.setProgress(0);
            mTvPercent.setText("");
            mTvDetails.setText("Toque no botão abaixo para selecionar a pasta com os arquivos da ROM.");
            mBtnAction.setVisibility(View.VISIBLE);
            mBtnAction.setText("Selecionar Pasta da ROM");
            mBtnAction.setOnClickListener(v -> requestStoragePermissionAndPickRomDirectory());
            if (mBtnChangeDirectory != null) mBtnChangeDirectory.setVisibility(View.GONE);
        });
    }

    private static boolean isZipFile(File file) {
        try (InputStream is = new FileInputStream(file)) {
            byte[] header = new byte[4];
            int read = is.read(header);
            return read == 4 && header[0] == 0x50 && header[1] == 0x4B && header[2] == 0x03 && header[3] == 0x04;
        } catch (Exception e) {
            return false;
        }
    }

    private static void extractZip(File zipFile, File destDir) throws Exception {
        try (ZipInputStream zis = new ZipInputStream(new BufferedInputStream(new FileInputStream(zipFile)))) {
            ZipEntry entry;
            byte[] buffer = new byte[65536];
            while ((entry = zis.getNextEntry()) != null) {
                File target = new File(destDir, entry.getName());
                if (entry.isDirectory()) {
                    target.mkdirs();
                } else {
                    target.getParentFile().mkdirs();
                    try (OutputStream os = new FileOutputStream(target)) {
                        int len;
                        while ((len = zis.read(buffer)) > 0) {
                            os.write(buffer, 0, len);
                        }
                    }
                }
                zis.closeEntry();
            }
        }
    }

    private void unpackBundledAssets(File targetDir) {
        try {
            String[] files = getAssets().list("game");
            if (files != null) {
                for (String filename : files) {
                    File dest = new File(targetDir, filename);
                    // Sempre sobrescrever arquivos críticos de configuração
                    // para garantir que versões antigas sejam atualizadas
                    boolean alwaysOverwrite = filename.equals("process-manifest.json")
                            || filename.equals("TriAevum.android.launch.json")
                            || filename.equals("topscreen_ui.json")
                            || filename.equals("oot3d_pica_default.o3ps")
                            || filename.equals("oot3d_pica_default_manifest.json")
                            || filename.equals("atlas_overrides.original.o3tu")
                            || filename.equals("atlas_overrides.pt.o3tu");
                    if (!dest.exists() || alwaysOverwrite) {
                        try (InputStream in = getAssets().open("game/" + filename);
                             OutputStream out = new FileOutputStream(dest)) {
                            byte[] buf = new byte[16384];
                            int len;
                            while ((len = in.read(buf)) > 0) out.write(buf, 0, len);
                        }
                    }
                }
            }
        } catch (Exception e) {
            Log.w(TAG, "Could not unpack game assets", e);
        }
    }
}
