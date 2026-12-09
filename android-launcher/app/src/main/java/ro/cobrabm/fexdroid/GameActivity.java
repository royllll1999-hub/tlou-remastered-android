package ro.cobrabm.fexdroid;

import android.app.Activity;
import android.app.ActivityManager;
import android.app.AlertDialog;
import android.content.pm.ActivityInfo;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import java.util.Locale;
import android.view.Gravity;
import android.view.InputDevice;
import android.hardware.input.InputManager;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.SurfaceView;
import android.view.View;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import android.view.WindowManager;
import android.widget.Button;
import android.content.SharedPreferences;
import android.graphics.Typeface;
import android.text.SpannableString;
import android.text.Spanned;
import android.text.TextUtils;
import android.text.style.ForegroundColorSpan;
import android.graphics.drawable.GradientDrawable;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;
import java.io.File;
import java.io.IOException;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;

/** Loads the real TLOU ARM64 runtime with mandatory AOT guest code. */
public final class GameActivity extends Activity {
    private final Handler handler=new Handler(Looper.getMainLooper());
    private final AtomicBoolean closing=new AtomicBoolean();
    private SurfaceView surface;
    private TouchControllerOverlay touch;
    private PadBridge pad;
    private MotionShake motion;
    private InputManager inputManager;
    private final InputManager.InputDeviceListener controllerListener=new InputManager.InputDeviceListener() {
        @Override public void onInputDeviceAdded(int deviceId) { updateControllerVisibility(); }
        @Override public void onInputDeviceRemoved(int deviceId) {
            if(pad!=null)pad.reset();
            updateControllerVisibility();
        }
        @Override public void onInputDeviceChanged(int deviceId) { updateControllerVisibility(); }
    };
    private AudioBridge audio;
    private volatile Process game;
    private File logFile;
    private TextView status;
    private boolean hudDragging;
    private FrameLayout gameLayout;
    private PortMenu playerMenu;
    private boolean editingControls;
    private EdgeMenuGesture edgeMenu;
    private File runtimePidFile;
    private volatile GameChoiceBridge gameChoices;
    private String prepared;
    private volatile boolean started;
    private boolean resumed;
    private final FpsMeter fpsMeter=new FpsMeter();
    private HudTelemetry hudTelemetry;
    private final GpuTurboSession gpuTurbo=new GpuTurboSession();
    private Boolean lastTurboChoice;

    private static FrameLayout.LayoutParams pos(int w,int h,int gravity) {
        return new FrameLayout.LayoutParams(w,h,gravity);
    }

    @Override public void onCreate(Bundle state) {
        super.onCreate(state);
        RunLog.write(this,"GameActivity.onCreate • início");
        try { initialize(); } catch(Throwable error) {
            RunLog.failure(this,"Falha antes do runtime",error);
            error("Falha na inicialização: "+error+"\nOs detalhes estão em Ver logs, no menu principal.");
        }
    }

    /** 40 FPS mode: ask for the screen's 120 Hz mode, where a 40 FPS frame is exactly three
     *  refreshes (at 60 Hz it would alternate one and two, which judders). */
    private void requestHighRefresh() {
        if(!"40".equals(PortSettings.fpsLimit(this)))return;
        android.view.Display display=getWindowManager().getDefaultDisplay();
        android.view.Display.Mode current=display.getMode(), best=null;
        for(android.view.Display.Mode mode:display.getSupportedModes()) {
            if(mode.getPhysicalWidth()!=current.getPhysicalWidth()||
               mode.getPhysicalHeight()!=current.getPhysicalHeight())continue;
            float hz=mode.getRefreshRate();
            if(Math.abs(hz-120f)<1f){best=mode;break;}
        }
        if(best==null) {
            RunLog.write(this,"40 FPS: a tela não oferece 120 Hz; ritmo de 60 Hz");
            return;
        }
        WindowManager.LayoutParams attrs=getWindow().getAttributes();
        attrs.preferredDisplayModeId=best.getModeId();
        attrs.preferredRefreshRate=best.getRefreshRate();
        getWindow().setAttributes(attrs);
        RunLog.write(this,"40 FPS: modo de tela "+best.getModeId()+" a "+Math.round(best.getRefreshRate())+" Hz");
    }

    private void initialize() throws Exception {
        File logDir=new File(getFilesDir(),"tlou");
        if(!logDir.isDirectory()&&!logDir.mkdirs())throw new java.io.IOException("Falha ao criar pasta dos logs");
        logFile=RunLog.runtime(this);
        if(logFile.exists()){ File previous=new File(logDir,"runtime-previous.log"); previous.delete(); logFile.renameTo(previous); }
        RunLog.rotateShaderCaptures(this);
        try(FileOutputStream out=new FileOutputStream(logFile)){out.write("TLOU runtime: aguardando inicialização do processo\n".getBytes(StandardCharsets.UTF_8));}
        applyScreenOrientation();
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        requestHighRefresh();
        prepared=getIntent().getStringExtra("prepared_path");
        if (prepared==null) throw new IllegalStateException("Caminho preparado não informado");
        RunLog.write(this,"Pasta preparada: "+prepared);
        File gamePath=new File(prepared);
        if (!new File(gamePath,"boot-linked.bin").isFile() ||
            !new File(gamePath,"content.bin").isFile()) throw new IllegalStateException("Imagem preparada ausente: "+gamePath);
        File stateDir=new File(getFilesDir(),"tlou");
        if (!stateDir.exists()) stateDir.mkdirs();
        File input=new File(stateDir,"controller.state");
        RunLog.write(this,"Inicializando controle e áudio");
        pad=new PadBridge(input);
        motion=new MotionShake(this,pad);
        RunLog.write(this,"Sensores de movimento: "+(MotionShake.available(this)?"acelerômetro disponível":"sem acelerômetro"));
        if(resumed)motion.resume();
        inputManager=(InputManager)getSystemService(INPUT_SERVICE);
        if(inputManager!=null)inputManager.registerInputDeviceListener(controllerListener,handler);
        runtimePidFile=new File(stateDir,"runtime.pid");
        hudTelemetry=new HudTelemetry(this,runtimePidFile);
        edgeMenu=new EdgeMenuGesture(getResources().getDisplayMetrics().density);
        audio=new AudioBridge(new File(stateDir,"audio.fifo"));
        logFile=new File(stateDir,"runtime.log");

        FrameLayout layout=new FrameLayout(this);
        layout.setBackgroundColor(0xff000000);
        surface=new SurfaceView(this);
        layout.addView(surface,pos(-1,-1,Gravity.CENTER));
        touch=new TouchControllerOverlay(this,pad,false);
        layout.addView(touch,pos(-1,-1,Gravity.CENTER));
        gameLayout=layout;
        layout.addOnLayoutChangeListener((v,l,t,r,b,ol,ot,or,ob)->{
            if(r-l!=or-ol || b-t!=ob-ot)placeHud();
        });
        status=new TextView(this);status.setGravity(Gravity.LEFT);
        HudPresentation.style(status,PortSettings.prefs(this));
        status.setText(HudPresentation.text("full",0,Double.NaN,Double.NaN,true,true));
        layout.addView(status,pos(-2,-2,Gravity.TOP|Gravity.LEFT));
        status.addOnLayoutChangeListener((v,l,t,r,b,ol,ot,or,ob)->{if(r-l!=or-ol || b-t!=ob-ot)placeHud();});
        final float[] drag=new float[2];
        status.setOnTouchListener((v,e)->{
            FrameLayout.LayoutParams lp=(FrameLayout.LayoutParams)status.getLayoutParams();
            if(e.getActionMasked()==MotionEvent.ACTION_DOWN){
                hudDragging=true;
                // Convert anchor-based placement to absolute TOP|LEFT before dragging.
                lp.gravity=Gravity.TOP|Gravity.LEFT;
                lp.leftMargin=status.getLeft();lp.topMargin=status.getTop();
                lp.rightMargin=0;lp.bottomMargin=0;status.setLayoutParams(lp);
                drag[0]=e.getRawX()-lp.leftMargin;drag[1]=e.getRawY()-lp.topMargin;
                return true;
            }
            if(e.getActionMasked()==MotionEvent.ACTION_MOVE){
                android.graphics.Insets safe=hudSafeInsets();
                lp.leftMargin=Math.max(safe.left,Math.min(layout.getWidth()-safe.right-status.getWidth(),(int)(e.getRawX()-drag[0])));
                lp.topMargin=Math.max(safe.top,Math.min(layout.getHeight()-safe.bottom-status.getHeight(),(int)(e.getRawY()-drag[1])));
                status.setLayoutParams(lp);return true;
            }
            if(e.getActionMasked()==MotionEvent.ACTION_UP){
                android.graphics.Insets safe=hudSafeInsets();
                PortSettings.prefs(this).edit().putString("hud_corner","-1")
                    .putFloat("hud_x",(lp.leftMargin-safe.left)/(float)Math.max(1,layout.getWidth()-safe.left-safe.right-status.getWidth()))
                    .putFloat("hud_y",(lp.topMargin-safe.top)/(float)Math.max(1,layout.getHeight()-safe.top-safe.bottom-status.getHeight())).apply();
                hudDragging=false;placeHud();v.performClick();return true;
            }
            if(e.getActionMasked()==MotionEvent.ACTION_CANCEL){hudDragging=false;placeHud();}
            return true;
        });
        setContentView(layout);
        // InsetsController is available only after a decor exists and is attached.
        layout.post(()->{immersive();applyLiveSettings();});

        try {
            RunLog.write(this,"Carregando JNI e iniciando apresentação AHardwareBuffer");
            String bridge=Gow3Present.start(surface.getHolder(),
                    new File(stateDir,"present.sock").getAbsolutePath(),PortSettings.prefs(this).getBoolean("fullscreen",false));
            if (!bridge.startsWith("bridge running")) throw new IllegalStateException(bridge);
            RunLog.write(this,"Apresentação: "+bridge);
            audio.start();
            started=true;
        } catch (Throwable err) {
            error("Não foi possível iniciar AHardwareBuffer: "+err);
            return;
        }
        Thread starter=new Thread(this::launch,"tlou-aot-native-launcher");
        starter.start();
        handler.postDelayed(this::refreshFps,500);
    }

    private void immersive() {
        if(isFinishing() || isDestroyed()) return;
        final View decor=getWindow().getDecorView();
        if (android.os.Build.VERSION.SDK_INT>=30) {
            final WindowInsetsController controller=decor.getWindowInsetsController();
            if(controller!=null) {
                controller.hide(WindowInsets.Type.statusBars() | WindowInsets.Type.navigationBars());
                controller.setSystemBarsBehavior(WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE);
            }
        } else {
            decor.setSystemUiVisibility(
                View.SYSTEM_UI_FLAG_FULLSCREEN | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION |
                View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY);
        }
    }

    private void update(String message) {
        handler.post(()->{
            if (status!=null && !closing.get()) status.setContentDescription(message);
        });
    }

    private final java.util.concurrent.atomic.AtomicBoolean crashArchived=new java.util.concurrent.atomic.AtomicBoolean();
    private void error(String message) {
        // Keep the technical reason in the local diagnostic archive. Never
        // display a stack trace, private storage path or the raw log in-game.
        RunLog.write(this,"ERRO: "+message);
        if(crashArchived.compareAndSet(false,true))RunLog.archiveCrash(this,message);
        handler.post(()->{
            if(isFinishing()||isDestroyed()||closing.get())return;
            GameFailureMessage reason=GameFailureMessage.classify(message,tailLog());
            GameFailureScreen.show(this,reason,this::stopAndExit);
        });
    }

    private void refreshFps() {
        if(!started || closing.get())return;
        try {
            if(resumed && game!=null && game.isAlive()) {
                long now=SystemClock.elapsedRealtimeNanos();
                double fps=fpsMeter.sample(Gow3Present.framesIfLoaded(),now);
                if(hudTelemetry!=null && PortSettings.prefs(this).getBoolean("hud_visible",true))hudTelemetry.requestSample(game,now);
                SharedPreferences p=PortSettings.prefs(this);
                String mode=p.getString("hud_mode","full");
                double cpu=hudTelemetry==null?Double.NaN:hudTelemetry.cpuPercent();
                double gpu=hudTelemetry==null?Double.NaN:hudTelemetry.gpuPercent();
                status.setText(HudPresentation.text(mode,fps,gpu,cpu,true,true));
            } else {
                fpsMeter.reset();
                if(hudTelemetry!=null)hudTelemetry.reset();
            }
        } catch(Throwable e) {android.util.Log.w("TLOU", "HUD sampling unavailable",e);}
        handler.postDelayed(this::refreshFps,500);
    }

    private File installBinary() throws Exception {
        File root=new File(getFilesDir(),"tlou/runtime");
        if (!root.exists() && !root.mkdirs()) throw new IllegalStateException("Diretório de runtime indisponível");
        File dst=new File(root,"tlou-probe");
        File tmp=new File(root,"tlou-probe.tmp");
        try(InputStream in=getAssets().open("runtime/gow3-probe");
            FileOutputStream out=new FileOutputStream(tmp)) {
            byte[] buf=new byte[128*1024];
            int n;
            while((n=in.read(buf))!=-1) out.write(buf,0,n);
        }
        if(tmp.length()<8192) throw new IllegalStateException("Runtime TLOU inválido no APK");
        if (!tmp.setExecutable(true,true)) throw new IllegalStateException("Falhou chmod do loader Bionic");
        if (dst.exists()&&!dst.delete()) throw new IllegalStateException("Falhou substituir runtime");
        if(!tmp.renameTo(dst)) throw new IllegalStateException("Falhou instalar loader");
        return dst;
    }

    private void launch() {
        SaveArchive.Guard saveGuard=null;
        try {
            RunLog.write(this,"Instalando executável Bionic do APK");
            File bin=installBinary();
            RunLog.write(this,"Loader: "+bin+" • "+bin.length()+" bytes • executável="+bin.canExecute());
            File base=new File(prepared);
            File app0=new File(base,"tlou-view");
            File state=new File(getFilesDir(),"tlou");
            File user=new File(state,"user");
            saveGuard=SaveArchive.lock(user);
            if(closing.get())return;
            gameChoices=new GameChoiceBridge(this,state,()->{if(playerMenu!=null)playerMenu.dismiss();if(editingControls)touch.finishEdit();touch.release();pad.reset();},pad::name);
            gameChoices.start();
            if(closing.get())return;
            if (!user.exists() && !user.mkdirs()) throw new IllegalStateException("Falha no usuário PS4");
            if (!app0.isDirectory()) throw new IllegalStateException("tlou-view ausente, rode o preparador TLOU");
            RunLog.write(this,TlouApp0Assets.ensure(app0));
            List<String> args=new ArrayList<>();
            args.add(bin.getAbsolutePath());
            args.add(new File(base,"boot-linked.bin").getAbsolutePath());
            args.add("--low-image");
            args.add("--no-game-hooks");
            // probe.c defaults to a 10-second research watchdog, unsuitable for gameplay.
            args.add("--timeout");
            args.add("0");
            args.add("--content-profile");
            args.add(new File(base,"content.bin").getAbsolutePath());
            args.add("--app0");
            args.add(app0.getAbsolutePath());
            args.add("--user");
            args.add(user.getAbsolutePath());
            // 0.2.1: strict native ARM64 AOT; never boot an x86-64 fallback.
            RuntimeAot.Ready nativeAot;
            // Defensive guard for old shortcuts/direct intents, not only the launcher.
            // A 1.00 base with an active 1.11 update is supported as effective 1.11.
            TsoProfile.requireSupported111(base);
            try {
                nativeAot=RuntimeAot.prepare(this,base);
                if(!nativeAot.pendingCodePatches.isEmpty())throw new java.io.IOException(
                    "Variantes ARM64 pendentes: "+nativeAot.pendingCodePatches);
                args.set(1,nativeAot.bootImage.getAbsolutePath());
                RunLog.write(this,"CPU backend: native ARM64 AOT; library="+nativeAot.library);
            } catch(Exception problem) {
                RunLog.failure(this,"AOT obrigatório ainda não compilado",problem);
                PortSettings.prefs(this).edit().putBoolean("launch_direct",false).apply();
                throw new java.io.IOException(
                    "CPU ARM64 não compilada. Compile em Ajustes antes de jogar.",problem);
            }
            File patches=new File(base,"patches.bin");
            // AOT now has one native function-variant library for ALL verified
            // effect/resolution options. Apply the selected G3PATCH2 writes
            // before the first guest call; native guest_cpu_aot.cpp classifies
            // changed function hashes and redirects directly to compiled
            // alternatives. Never patch the user's original SELF or JNI .so.
            if(patches.isFile() && patches.length()>0) {
                args.add("--patches");
                args.add(patches.getAbsolutePath());
                if(nativeAot!=null)RunLog.write(this,
                    "AOT: aplicando patches da sessão via variantes ARM64; "+
                    "resolução/efeitos alteráveis sem nova compilação.");
            } else if(nativeAot!=null) {
                throw new java.io.IOException(
                    "Patches 1.11 não preparados; não iniciar uma sessão ARM64 com opções incompletas.");
            }
            ProcessBuilder builder=new ProcessBuilder(RuntimeProcess.command(args,runtimePidFile));
            Map<String,String> env=builder.environment();
            File home=new File(state,"home"), temp=new File(state,"tmp");
            for(File directory:new File[]{home,temp})
                if(!directory.isDirectory()&&!directory.mkdirs())throw new java.io.IOException("Falha ao criar "+directory);
            env.put("HOME",home.getAbsolutePath()); env.put("TMPDIR",temp.getAbsolutePath()); env.put("XDG_RUNTIME_DIR",temp.getAbsolutePath());
            if(!audio.awaitReady(5000)) {
                env.put("GOW3_AUDIO","none");
                RunLog.write(this,"Áudio indisponível após 5 s: usando timer sem som nesta sessão");
            } else RunLog.write(this,"Áudio PCM pronto antes da execução");
            String cpuLibraryPath=getApplicationInfo().nativeLibraryDir;
            if(nativeAot!=null) {
                cpuLibraryPath=nativeAot.engineDirectory.getAbsolutePath()+":"+cpuLibraryPath;
                env.put("BB_AOT",nativeAot.library.getAbsolutePath());
                // Native AOT units use the host ARM64 C++ call stack. The
                // original 320 KiB pthreads are too small for nested calls;
                // preload our already-verified AOT CPU to enlarge ONLY the
                // 320 KiB worker stacks, leaving other system stacks untouched.
                String originalPreload=env.get("LD_PRELOAD");
                String aotPreload=new File(nativeAot.engineDirectory,"libgow3cpu.so").getAbsolutePath();
                env.put("LD_PRELOAD",aotPreload+(originalPreload==null||originalPreload.isEmpty()?"":" "+originalPreload));
                RunLog.write(this,"AOT pthread stack policy preload: "+aotPreload+" (320 KiB → 2 MiB)");
                // Keep the runtime and the on-device compiler on the SAME
                // per-game-version miss log. Previously the game wrote
                // tlou/aot-misses.log while 1.00/1.11 compilation read
                // aot-misses-100.log / aot-misses-111.log respectively,
                // silently discarding genuine CALL/JUMP entry diagnostics.
                File misses=TsoProfile.missesForPrepared(this,base);
                env.put("BB_AOT_MISS_LOG",misses.getAbsolutePath());
                RunLog.write(this,"AOT missing guest entries ("+
                    TsoProfile.gameCode(GameInstallState.marker(base))+"): "+misses);
                // The AOT backend counts EACH dispatched unit and samples
                // CNTVCT around EACH host callback when these are present.
                // The workers make millions of both calls per second. Do not
                // leave expensive full tracing on during benchmark gameplay.
                // A dedicated opt-in switch preserves crash investigations.
                boolean detailedAotStats=false;
                AotInstrumentation.configure(env,detailedAotStats);
                RunLog.write(this,"AOT native: strict unit execution; misses and fault-entry logging always on; "
                        +"full per-call stats/trace="+(detailedAotStats?"ON (diagnostic, slower)":"OFF (performance)"));
                RunLog.write(this,"TLOU AOT performance markers: expensive thread scans="+(detailedAotStats?"ON":"OFF")+"; raw AOT stats="+detailedAotStats);
                RunLog.write(this,"CPU ARM64 AOT obrigatório na versão 0.2.1");
            }
            env.put("LD_LIBRARY_PATH",cpuLibraryPath);
            env.put("GOW3_ANDROID_PORT","1");
            env.put("GOW3_ANDROID_INPUT","1");
            env.put("GOW3_PAD_FILE",new File(state,"controller.state").getAbsolutePath());
            // In-game menu > shadow diagnostics writes here; the GPU reads it every 0.5 s.
            File shadowTrigger=new File(state,"shadow.trigger");
            if(shadowTrigger.exists())shadowTrigger.delete();
            env.put("GOW3_DMA_TRIGGER",shadowTrigger.getAbsolutePath());
            // Hair/beard lighting fix (PortSettings "hair_dma"): its translated shaders differ, so
            // they get their own shader/pipeline cache instead of reusing the non-DMA ones.
            deleteTree(new File(state,"cache-dma")); // v0.1.7 all-DMA shader cache, never used again
            if(PortSettings.prefs(this).getBoolean("hair_dma",false))
                env.put("GOW3_GPU_CACHE_DIR",new File(state,"cache-dma64").getAbsolutePath());
            env.put("GOW3_AUDIO_FIFO",new File(state,"audio.fifo").getAbsolutePath());
            env.put("GOW3_PRESENT_SOCKET",new File(state,"present.sock").getAbsolutePath());
            env.put("GOW3_SCREEN_W",String.valueOf(getResources().getDisplayMetrics().widthPixels));
            env.put("GOW3_SCREEN_H",String.valueOf(getResources().getDisplayMetrics().heightPixels));
            env.put("GOW3_DISPLAY_HZ",String.valueOf(Math.round(getWindowManager().getDefaultDisplay().getRefreshRate())));
            env.put("GOW3_GPU_USER_DIR",state.getAbsolutePath());
            env.put("TLOU_FRAME_SUMMARY","1");
            env.put("GOW3_VSYNC","1");
            // Desktop temporal injections target updated game shaders. Keep the
            // original render path until those hashes are validated on Android.
            env.put("GOW3_UPSCALER","off");
            env.put("GOW3_JITTER","0");
            env.put("GOW3_OBJECT_MOTION","0");
            env.put("GOW3_FSR1","0");
            env.put("GOW3_RCAS","0");
            PortSettings.environment(this,env,nativeAot==null?null:nativeAot.compiledResolution);
            // Use the physical RAM class only for launch-time cache retention.
            // Never shrink the emulated PS4 direct-memory pool: it is sparsely
            // mapped, and changing its size breaks the guest memory contract.
            long totalRam=0;
            try {
                ActivityManager manager=(ActivityManager)getSystemService(ACTIVITY_SERVICE);
                if(manager!=null) {
                    ActivityManager.MemoryInfo info=new ActivityManager.MemoryInfo();
                    manager.getMemoryInfo(info);
                    totalRam=info.totalMem;
                }
            } catch(RuntimeException e) {
                RunLog.write(this,"RAM class unavailable: keeping the normal GPU budgets");
            }
            // Resolve the GPU independently of RAM, so Adreno 6xx correctness
            // fixes also apply to 12/16 GiB A6xx devices. No A6xx overrides
            // are allowed for A7xx/A8xx with >=12 GiB.
            String memoryRenderer="";
            try {memoryRenderer=BuiltinDrivers.renderer();}
            catch(Throwable detectionFailure) {
                RunLog.write(this,"GPU renderer detection failed: "+detectionFailure);
            }
            String memoryProfile=TlouDevicePolicy.configureMemory(env,totalRam,memoryRenderer);
            String compatibilityProfile=TlouDevicePolicy.configureA6xxCompatibility(env,memoryRenderer);
            RunLog.write(this,"GPU memory policy="+memoryProfile+
                " • A6xx crash compatibility="+compatibilityProfile+
                " • physical="+(totalRam/(1024L*1024L))+" MiB"+
                " • stream="+env.getOrDefault("GOW3_STREAM_MB","512")+" MiB"+
                " • staging-retain="+env.getOrDefault("GOW3_STAGING_KEEP_MB","512")+" MiB");
            if(nativeAot!=null && !nativeAot.pendingCodePatches.isEmpty())
                RunLog.write(this,"AOT: configurações pendentes="+nativeAot.pendingCodePatches+
                    "; renderizador sincronizado com o perfil ARM64 compilado.");
            // Repair Android 16 shell-wrapper PID publication failures without
            // polling /proc from the renderer or game workers.
            if (nativeAot!=null) {
                env.put("TLOU_NATIVE_PID_FILE",runtimePidFile.getAbsolutePath());
            }
            // The guest interprets 5056 MiB as a devkit (and requests an extra
            // 768 MiB "Game Debug" arena). This was correctly fixed for 01.11,
            // but 01.00 CUSA00557 still reported 5056 and hit AllocateMemory
            // assertion after 2713714688+2097152000 bytes reserved.
            // Report retail 4608 MiB for BOTH releases, without reducing the
            // actual backing pool or disabling any GPU correctness barriers.
            env.put("GOW3_DMEM_REPORT_MB","4608");
            RunLog.write(this,"TLOU retail direct memory reported=4608 MiB (pool unchanged)");
            File ready=new File(base,"device-ready.json");
            if(ready.isFile()) {
                org.json.JSONObject profile=new org.json.JSONObject(new String(
                    Files.readAllBytes(ready.toPath()),StandardCharsets.UTF_8));
                String gameVersion=profile.optString("update_version","");
                if(gameVersion.isEmpty()||"null".equals(gameVersion))
                    gameVersion=profile.optString("version","");
                if(("01.00".equals(gameVersion)||"01.11".equals(gameVersion)) &&
                        env.containsKey("GOW3_MOVIE_SIZE")) {
                    // Both versions can describe 16-row/native-size Y/UV textures
                    // after the decoder has written 64-row-aligned scaled NV12.
                    // The bridge remaps recorded movie buffers only, never game
                    // scene textures. This restores the 01.00 green-movie path.
                    env.put("TLOU_MOVIE_NV12_LAYOUT","1");
                    RunLog.write(this,"TLOU movie NV12 aligned-plane compatibility: "+gameVersion);
                }
            }
            // Light, per-driver comparison. No per-draw GPU profiler and no forced waits.
            env.put("TLOU_DRIVER_WAIT_PROFILE","1");
            RunLog.write(this,PortSettings.experimentReport(this,env));
            String driver=getSharedPreferences("tlou",MODE_PRIVATE).getString("driver_path", "");
            if(!driver.isEmpty()) {
                File custom=new File(driver);
                if(!custom.isFile()) throw new IllegalStateException("Driver selecionado ausente; selecione outro driver no menu");
                DriverArchive.validateLibrary(custom);
                env.put("GOW3_VULKAN_DRIVER",custom.getAbsolutePath());
                env.put("TLOU_ADRENOTOOLS_HOOK_DIR",getApplicationInfo().nativeLibraryDir);
                // Raw .so imports retain the original basename in driver_name.
                String importedName=PortSettings.prefs(this).getString("driver_name","").toLowerCase(java.util.Locale.ROOT);
                if(custom.getName().startsWith("vulkan.adr") || custom.getName().startsWith("vulkan.qcom") ||
                    (custom.getName().startsWith("driver-") &&
                    (importedName.startsWith("vulkan.adr") || importedName.startsWith("vulkan.qcom"))))
                    env.put("TLOU_EXTERNAL_QUALCOMM_DRIVER","1");
                String searchPath=DriverArchive.librarySearchPath(new File(getFilesDir(),"drivers"),custom);
                env.put("LD_LIBRARY_PATH",searchPath+":"+cpuLibraryPath);
                RunLog.write(this,"Vulkan external dependency path: "+searchPath);
            }
            String ubwcMode=PortSettings.prefs(this)
                .getString("turnip_ubwc_hint_mode","auto");
            // Keep the same detected GPU identity for the memory policy and
            // UBWC compatibility; do not silently disagree between probes.
            String eglRenderer=memoryRenderer;
            String displayBefore=env.get("GOW3_SCREEN_W")+"x"+env.get("GOW3_SCREEN_H");
            String cortexStatus=TlouDevicePolicy.configureCortexPerformance(env,eglRenderer);
            RunLog.write(this,"Cortex render performance="+cortexStatus);
            String compactStatus=TlouDevicePolicy.configureOutput(env,
                PortSettings.prefs(this).getString("output_mode","native"));
            RunLog.write(this,"Android Vulkan presentation="+compactStatus+
                " • output="+displayBefore+" -> "+
                env.get("GOW3_SCREEN_W")+"x"+env.get("GOW3_SCREEN_H")+
                " • SurfaceControl scales to physical screen");
            // A750 + imported Gen8 V39 repeatedly lost the device DURING concurrent
            // warm-up, even with only 16 admitted jobs. Compile on demand on this pair.
            String selectedDriverName=PortSettings.prefs(this).getString("driver_name","").toLowerCase(java.util.Locale.ROOT);
            if(eglRenderer!=null && (eglRenderer.contains("750")||eglRenderer.contains("840")) &&
                selectedDriverName.contains("turnip") && selectedDriverName.contains("v39")) {
                env.put("TLOU_NO_BACKGROUND_WARMUP","1");
                RunLog.write(this,"A750/A840 V39: on-demand pipelines (avoid simultaneous driver warm-up and submit)");
                if(eglRenderer.contains("840")) {
                    env.put("TLOU_NO_SAMPLER_PUSH","1");
                    RunLog.write(this,"A840 V39: pooled descriptor sets for sampler pipelines (driver fault 0x437104)");
                }
            }
            String ubwcStatus=TlouDevicePolicy.configureUbwcHint(
                env,ubwcMode,eglRenderer,env.get("GOW3_VULKAN_DRIVER"),
                PortSettings.prefs(this).getString("driver_name",""));
            RunLog.write(this,"Turnip UBWC compositor hint="+ubwcStatus+
                " • EGL="+eglRenderer+" • driver="+
                env.getOrDefault("GOW3_VULKAN_DRIVER","system"));
            builder.directory(app0);
            builder.redirectErrorStream(true);
            builder.redirectOutput(ProcessBuilder.Redirect.appendTo(logFile));
            RunLog.write(this,"Comando: "+args+"\nLD_LIBRARY_PATH="+env.get("LD_LIBRARY_PATH")+"\nDriver="+env.get("GOW3_VULKAN_DRIVER"));
            update("Iniciando TLOU em ARM64 recompilado (AOT)…");
            if(closing.get())return;
            RunLog.write(this,"ProcessBuilder.start • CPU=ARM64 AOT • watchdog desativado");
            gpuTurbo.start(this); // root is optional; if unavailable gameplay still runs
            game=builder.start();
            if(closing.get()){game.destroyForcibly();game.waitFor();return;}
            final String backend="ARM64 AOT";
            RunLog.write(this,"Processo "+backend+" criado");
            // Full /proc/PID/task scans are diagnostic, not part of the FPS HUD.
            // Avoid a second competing sampler during normal gameplay. The
            // do not enable the removed expensive AOT diagnostics.
            final boolean scanThreads=false;
            final TlouCpuThreads threadCpu=scanThreads
                    ?new TlouCpuThreads(runtimePidFile,RuntimeProcess.readPid(runtimePidFile),backend,
                            line->RunLog.write(this,line)):null;
            if(threadCpu!=null)threadCpu.start();
            final int result;
            try {result=game.waitFor();}
            finally {if(threadCpu!=null)threadCpu.close();}
            RunLog.write(this,"Processo "+backend+" finalizado: código "+result);
            if(RuntimeAotExitPolicy.shouldDisableDirectLaunch(
                    nativeAot!=null,result,closing.get())) {
                // Keep the explicitly selected native backend for debugging.
                // Avoid endless auto-launch crash loops. Compilation remains mandatory.
                PortSettings.prefs(this).edit().putBoolean("launch_direct",false).apply();
                RunLog.write(this,"AOT terminou sem sucesso: ARM64 nativo continua selecionado; inicialização direta desativada; aot-misses.log preservado.");
            }
            if(!closing.get()) {
                if(result==0)handler.post(this::stopAndExit);
                else error("Runtime encerrou com código "+result);
            }
        } catch (Throwable err) {
            RunLog.failure(this,"Falha ao executar runtime TLOU",err);
            if(!closing.get()) error("Falha ao iniciar runtime TLOU: "+err+"\n"+tailLog());
        } finally {
            // Never release the transfer lock while a surviving child could still write saves.
            Process child=game;
            if(child!=null&&child.isAlive()) {child.destroyForcibly();boolean interrupted=false;
                while(child.isAlive())try{child.waitFor();}catch(InterruptedException e){interrupted=true;}
                if(interrupted)Thread.currentThread().interrupt();
            }
            if(gameChoices!=null)gameChoices.close();
            gpuTurbo.stop(this);
            if(saveGuard!=null)try{saveGuard.close();}catch(IOException e){RunLog.failure(this,"Saves lock",e);}
        }
    }

    private int dp(int value){return Math.round(value*getResources().getDisplayMetrics().density);}
    private boolean hasHardwareController() {
        for(int id:InputDevice.getDeviceIds()) {
            InputDevice device=InputDevice.getDevice(id);
            if(device==null || device.isVirtual())continue;
            int sources=device.getSources();
            if((sources&InputDevice.SOURCE_GAMEPAD)==InputDevice.SOURCE_GAMEPAD ||
               (sources&InputDevice.SOURCE_JOYSTICK)==InputDevice.SOURCE_JOYSTICK)
                return true;
        }
        return false;
    }

    private void updateControllerVisibility() {
        if(touch!=null && !closing.get())applyLiveSettings();
    }

    private void applyScreenOrientation() {
        String orientation=PortSettings.prefs(this).getString("game_orientation_v3","landscape");
        int requested="reverse".equals(orientation)?ActivityInfo.SCREEN_ORIENTATION_REVERSE_LANDSCAPE:
            "sensor".equals(orientation)?ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE:
            ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE;
        if(getRequestedOrientation()!=requested) setRequestedOrientation(requested);
        RunLog.write(this,"Orientação da tela: "+orientation+" (Activity, imagem e controles)");
    }

    private void applyLiveSettings() {
        if(closing.get() || status==null || touch==null)return;
        SharedPreferences p=PortSettings.prefs(this);
        int requested="reverse".equals(p.getString("game_orientation_v3","landscape"))?
            ActivityInfo.SCREEN_ORIENTATION_REVERSE_LANDSCAPE:
            "sensor".equals(p.getString("game_orientation_v3","landscape"))?
            ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE:ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE;
        if(getRequestedOrientation()!=requested)applyScreenOrientation();
        status.setVisibility(p.getBoolean("hud_visible",true)?View.VISIBLE:View.GONE);
        HudPresentation.style(status,p);
        String controlMode=p.getString("touch_mode","auto");
        boolean show=editingControls || "on".equals(controlMode) ||
                ("auto".equals(controlMode) && !hasHardwareController());
        if(!show)touch.release();
        touch.setVisibility(show?View.VISIBLE:View.GONE);
        touch.setAlpha("classic".equals(p.getString("control_style","action"))?p.getInt("touch_opacity",55)/100f:Math.max(.75f,p.getInt("touch_opacity",55)/100f));
        touch.invalidate();
        if(started)Gow3Present.fullscreen(p.getBoolean("fullscreen",false));
        if(started) {
            boolean turbo=p.getBoolean("gpu_turbo",false);
            if(lastTurboChoice==null || lastTurboChoice.booleanValue()!=turbo) {
                lastTurboChoice=turbo;
                new Thread(()->{
                    if(turbo)gpuTurbo.start(this);
                    else gpuTurbo.stop(this);
                },"tlou-adreno-turbo-toggle").start();
            }
        }
        placeHud();
    }
    private android.graphics.Insets hudSafeInsets() {
        WindowInsets insets=gameLayout==null?null:gameLayout.getRootWindowInsets();
        return insets==null?android.graphics.Insets.NONE:
            insets.getInsets(WindowInsets.Type.displayCutout());
    }
    private void placeHud() {
        status.post(()->{
            if(gameLayout==null || closing.get() || hudDragging || gameLayout.getWidth()<1 ||
                gameLayout.getHeight()<1)return;
            SharedPreferences p=PortSettings.prefs(this);
            android.graphics.Insets safe=hudSafeInsets();
            int margin=dp(8);
            int availableWidth=Math.max(1,gameLayout.getWidth()-safe.left-safe.right);
            int availableHeight=Math.max(1,gameLayout.getHeight()-safe.top-safe.bottom);
            int allowedWidth=Math.max(1,availableWidth-2*margin);
            if(status.getMaxWidth()!=allowedWidth)status.setMaxWidth(allowedWidth);
            int[] anchor=HudPlacement.position(availableWidth,availableHeight,status.getWidth(),status.getHeight(),
                margin,0,p.getString("hud_corner","0"),p.getFloat("hud_x",0),p.getFloat("hud_y",0));
            int x=safe.left+anchor[0],y=safe.top+anchor[1];
            FrameLayout.LayoutParams lp=(FrameLayout.LayoutParams)status.getLayoutParams();
            if(lp.gravity== (Gravity.TOP|Gravity.LEFT) && lp.leftMargin==x &&
                lp.topMargin==y && lp.rightMargin==0 && lp.bottomMargin==0)return;
            lp.gravity=Gravity.TOP|Gravity.LEFT;
            lp.leftMargin=x;lp.topMargin=y;lp.rightMargin=0;lp.bottomMargin=0;
            status.setLayoutParams(lp);
        });
    }
    private void showMenu() {
        if(closing.get())return;
        if(!started || touch==null || pad==null){stopAndExit();return;}
        if(playerMenu!=null && playerMenu.isShowing())return;
        touch.release();pad.reset(); // release held inputs; keep the controller/provider connected
        playerMenu=new PortMenu(this,true,new PortMenu.Actions(){
            public void logs(){showLog();}public void exportLogs(){GameActivity.this.exportLogs();}public void chooseGame(){}public void installPkg(){}
            public void importDriver(){}public void selectDriver(){}
            public void editControls(){editingControls=true;touch.setVisibility(View.VISIBLE);touch.setAlpha(.9f);touch.edit(()->{editingControls=false;applyLiveSettings();});}
            public void resetControls(){touch.resetLayout();applyLiveSettings();}
            public void exitGame(){stopAndExit();}public void quitApp(){stopAndExit(true);}public void changed(){applyLiveSettings();}
        });
        playerMenu.open("home");
    }
    @Override public boolean dispatchTouchEvent(MotionEvent event) {
        if(edgeMenu==null || !started || closing.get() || editingControls)
            return super.dispatchTouchEvent(event);
        int result=edgeMenu.onEvent(event);
        if(result==EdgeMenuGesture.OPEN) {
            MotionEvent cancel=MotionEvent.obtain(event);
            cancel.setAction(MotionEvent.ACTION_CANCEL);
            super.dispatchTouchEvent(cancel);cancel.recycle();
            showMenu();return true;
        }
        if(result==EdgeMenuGesture.CONSUME)return true;
        return super.dispatchTouchEvent(event);
    }
    @Override public void onBackPressed(){
        if(editingControls && touch!=null)touch.finishEdit();else showMenu();
    }

    private String tailLog() { return RunLog.tail(RunLog.runtime(this),12000); }

    private static final int EXPORT_LOGS_REQUEST=811;
    private void showLog() {
        TlouDialogs.showLogs(this,RunLog.summary(this),this::exportLogs);
    }
    private void exportLogs() {
        android.content.Intent save=new android.content.Intent(android.content.Intent.ACTION_CREATE_DOCUMENT);
        save.setType("application/zip");
        save.addCategory(android.content.Intent.CATEGORY_OPENABLE);
        save.putExtra(android.content.Intent.EXTRA_TITLE,"TLOU-Android-Logs.zip");
        startActivityForResult(save,EXPORT_LOGS_REQUEST);
    }
    @Override protected void onActivityResult(int code,int resultCode,android.content.Intent data) {
        super.onActivityResult(code,resultCode,data);
        if(code!=EXPORT_LOGS_REQUEST || resultCode!=RESULT_OK || data==null || data.getData()==null)return;
        try(java.io.OutputStream output=getContentResolver().openOutputStream(data.getData())) {
            if(output==null)throw new IOException("Destino indisponível");
            RunLog.export(this,output);
        } catch(Exception error) {
            android.widget.Toast.makeText(this,"Falha ao exportar logs: "+error.getMessage(),android.widget.Toast.LENGTH_LONG).show();
        }
    }

    private void stopAndExit() { stopAndExit(false); }
    private void stopAndExit(boolean quitApp) {
        if (!closing.compareAndSet(false,true)) return;
        handler.removeCallbacksAndMessages(null);
        Process child=game;
        if (child!=null) {
            child.destroy();
            new Thread(()->{try{if(!child.waitFor(1,java.util.concurrent.TimeUnit.SECONDS))child.destroyForcibly();}catch(InterruptedException e){Thread.currentThread().interrupt();child.destroyForcibly();}},"tlou-process-stop").start();
        }
        try { if(touch!=null) touch.release(); } catch(Exception ignored) {}
        try { if(audio!=null) audio.stop(); } catch(Exception ignored) {}
        try { gpuTurbo.stop(this); } catch(Exception ignored) {}
        try { if(started) Gow3Present.stop(); } catch(Exception ignored) {}
        if(quitApp)finishAffinity(); else finish();
    }

    @Override public boolean dispatchKeyEvent(KeyEvent e) {
        if(pad!=null && pad.key(e)) return true;
        return super.dispatchKeyEvent(e);
    }

    @Override public boolean dispatchGenericMotionEvent(MotionEvent e) {
        if(pad!=null && pad.motion(e)) return true;
        return super.dispatchGenericMotionEvent(e);
    }

    @Override protected void onPause() {
        super.onPause();
        resumed=false;
        fpsMeter.reset();
        if(audio!=null) audio.pause();
        if(motion!=null) motion.pause();
    }

    @Override protected void onResume() {
        super.onResume();
        resumed=true;
        fpsMeter.reset();
        getWindow().getDecorView().post(this::immersive);
        if(audio!=null) audio.resume();
        if(motion!=null) motion.resume();
    }

    @Override public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        if(hasFocus) immersive();
    }

    @Override protected void onDestroy() {
        if(inputManager!=null)inputManager.unregisterInputDeviceListener(controllerListener);
        stopAndExit();
        if(playerMenu!=null)playerMenu.dismiss();
        if(gameChoices!=null)gameChoices.close();
        if(hudTelemetry!=null)hudTelemetry.close();
        if(motion!=null)motion.close();
        super.onDestroy();
    }
    /** Removes a folder and its contents; missing folders and errors are ignored. */
    private static void deleteTree(File file) {
        if(!file.exists())return;
        File[] children=file.listFiles();
        if(children!=null)for(File child:children)deleteTree(child);
        //noinspection ResultOfMethodCallIgnored
        file.delete();
    }
}
