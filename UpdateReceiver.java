package it.sbixify.app;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageInstaller;
import android.os.Build;
import android.widget.Toast;

/** Esito installazione aggiornamento, come Live-City-Wallpaper: se serve conferma apre la schermata di sistema. */
public class UpdateReceiver extends BroadcastReceiver {
    public static final String ACTION = "it.sbixify.app.UPDATE_RESULT";

    @Override
    public void onReceive(Context ctx, Intent intent) {
        int status = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, -1);
        if (status == PackageInstaller.STATUS_PENDING_USER_ACTION) {
            Intent confirm;
            if (Build.VERSION.SDK_INT >= 33) {
                confirm = intent.getParcelableExtra(Intent.EXTRA_INTENT, Intent.class);
            } else {
                confirm = intent.getParcelableExtra(Intent.EXTRA_INTENT);
            }
            if (confirm != null) {
                confirm.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                try {
                    ctx.startActivity(confirm);
                } catch (Exception e) {
                    Toast.makeText(ctx, "Impossibile aprire l'installazione", Toast.LENGTH_LONG).show();
                }
            }
        } else if (status == PackageInstaller.STATUS_SUCCESS) {
            // L'app viene sostituita dal sistema.
        } else if (status == PackageInstaller.STATUS_FAILURE_ABORTED) {
            Toast.makeText(ctx, "Aggiornamento annullato", Toast.LENGTH_SHORT).show();
        } else {
            String msg = intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE);
            Toast.makeText(ctx, "Aggiornamento non riuscito" + (msg == null ? "" : ": " + msg), Toast.LENGTH_LONG).show();
        }
    }
}
