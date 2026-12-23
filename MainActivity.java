package it.sbixify.app;

import android.content.Intent;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.View;
import android.view.WindowManager;
import android.graphics.Color;
import androidx.core.view.WindowCompat;
import android.webkit.ValueCallback;
import android.webkit.WebView;

import androidx.activity.OnBackPressedCallback;

import com.getcapacitor.BridgeActivity;

public class MainActivity extends BridgeActivity {

    private final Handler handler = new Handler(Looper.getMainLooper());
    private boolean inBackground = false;
    private boolean keepAliveRunning = false;

    /**
     * Mentre l'app e' in background e sta suonando, tiene il WebView "vivo": Android lo dichiara non
     * visibile (schermo spento / app in secondo piano) e la pagina rischia di essere sospesa, con l'audio
     * che si ferma o che non passa al brano successivo. Lo ripetiamo ogni secondo e mezzo solo se il
     * servizio di riproduzione e' attivo.
     */
    private final Runnable keepAlive = new Runnable() {
        @Override
        public void run() {
            if (!inBackground) {
                keepAliveRunning = false;
                return;
            }
            try {
                WebView wv = getBridge() != null ? getBridge().getWebView() : null;
                if (wv != null && (NativeHttpPlugin.MediaService.instance != null
                        || NativeHttpPlugin.DownloadService.active)) {
                    wv.dispatchWindowVisibilityChanged(View.VISIBLE);
                    wv.onResume();
                    wv.resumeTimers();
                }
            } catch (Exception ignored) {
            }
            handler.postDelayed(this, 1500);
        }
    };

    @Override
    public void onCreate(Bundle savedInstanceState) {
        registerPlugin(NativeHttpPlugin.class);
        super.onCreate(savedInstanceState);
        // Barra di stato trasparente: la cover della Now Playing arriva fino in cima.
        try {
            WindowCompat.setDecorFitsSystemWindows(getWindow(), false);
            getWindow().setStatusBarColor(Color.TRANSPARENT);
        } catch (Exception ignored) {}
        applyShowOverLock();

        // Il processo che disegna la pagina (e riproduce l'audio) resta ad alta priorita' anche quando
        // l'app non e' visibile: meno rischio che Android lo fermi o lo "congeli" a schermo spento.
        try {
            WebView wv = getBridge() != null ? getBridge().getWebView() : null;
            if (wv != null) {
                // La pressione prolungata e' gestita dalla pagina (timer JS): Android/WebView
                // non deve aggiungere la sua vibrazione nativa quasi immediata. Le vibrazioni
                // volute restano quelle esplicite tramite NativeHttpPlugin.vibrate().
                wv.setHapticFeedbackEnabled(false);
                wv.setLongClickable(false);
                wv.setOnLongClickListener(v -> true);
                if (Build.VERSION.SDK_INT >= 26) {
                    wv.setRendererPriorityPolicy(WebView.RENDERER_PRIORITY_IMPORTANT, false);
                }
            }
        } catch (Exception ignored) {
        }

        // Tasto / gesto "indietro": la logica (chiudere testi, player, liste... fino alla home, poi il
        // popup "Tocca di nuovo per uscire" e alla seconda volta l'uscita) vive nella pagina, che la
        // espone come window.__sbxBackPressed. Qui la richiamiamo direttamente: niente dipendenza dalla
        // cronologia del WebView. Se la pagina non e' ancora pronta, si esce.
        getOnBackPressedDispatcher().addCallback(this, new OnBackPressedCallback(true) {
            @Override
            public void handleOnBackPressed() {
                WebView wv = getBridge() != null ? getBridge().getWebView() : null;
                if (wv == null) {
                    finishAndRemoveTask();
                    return;
                }
                wv.evaluateJavascript(
                        "(function(){return window.__sbxBackPressed ? window.__sbxBackPressed() : 'none';})()",
                        new ValueCallback<String>() {
                            @Override
                            public void onReceiveValue(String value) {
                                if (value != null && value.contains("none")) {
                                    finishAndRemoveTask();
                                }
                            }
                        });
            }
        });
    }

    /**
     * Riaperta dal tasto play dell'auto a telefono bloccato: si mostra sopra il blocco schermo (senza
     * accendere lo schermo) per far partire la musica. Dopo 30 secondi, o quando l'app va in secondo piano,
     * il blocco schermo torna a coprirla.
     */
    private void applyShowOverLock() {
        if (!NativeHttpPlugin.MediaService.showOverLock) {
            return;
        }
        try {
            if (Build.VERSION.SDK_INT >= 27) {
                setShowWhenLocked(true);
            } else {
                getWindow().addFlags(WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED);
            }
            handler.postDelayed(new Runnable() {
                @Override
                public void run() {
                    clearShowOverLock();
                }
            }, 30000);
        } catch (Exception ignored) {
        }
    }

    private void clearShowOverLock() {
        NativeHttpPlugin.MediaService.showOverLock = false;
        try {
            if (Build.VERSION.SDK_INT >= 27) {
                setShowWhenLocked(false);
            } else {
                getWindow().clearFlags(WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED);
            }
        } catch (Exception ignored) {
        }
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        applyShowOverLock();
    }

    @Override
    public void onStop() {
        super.onStop();
        clearShowOverLock();
    }

    @Override
    public void onPause() {
        super.onPause();
        inBackground = true;
        if (!keepAliveRunning) {
            keepAliveRunning = true;
            handler.postDelayed(keepAlive, 300);
        }
    }

    @Override
    public void onResume() {
        super.onResume();
        inBackground = false;
    }

    @Override
    public void onDestroy() {
        inBackground = false;
        handler.removeCallbacks(keepAlive);
        try {
            // Se l'attivita' viene distrutta l'audio si ferma: la notifica non deve restare
            stopService(new Intent(this, NativeHttpPlugin.MediaService.class));
            // senza la pagina il download non puo' proseguire
            stopService(new Intent(this, NativeHttpPlugin.DownloadService.class));
            ((android.app.NotificationManager) getSystemService(NOTIFICATION_SERVICE)).cancel(90210);
        } catch (Exception ignored) {
        }
        super.onDestroy();
    }
}
