package com.yiwalo.tunnel;

import android.content.Context;
import android.os.Handler;
import android.os.HandlerThread;

/** Vérifie les quotas toutes les 30 secondes tant que le service VPN tourne (écran fermé aussi). */
public final class SurveillanceQuota {
    private static final long PERIODE_MS = 30_000L;
    private static HandlerThread fil;
    private static Handler h;
    private static Runnable boucle;

    private SurveillanceQuota() { }

    public static synchronized void demarrer(Context contexte) {
        if (fil != null) return;
        final Context c = contexte.getApplicationContext();
        fil = new HandlerThread("yiwalo-quota");
        fil.start();
        h = new Handler(fil.getLooper());
        boucle = new Runnable() {
            @Override public void run() {
                try {
                    if ((ConsommationStore.limiteOctets(c, "alerte") > 0
                            || ConsommationStore.limiteOctets(c, "coupure") > 0)
                            && ConsoSysteme.permis(c)) {
                        long[][] r = ConsoSysteme.releve(c, ConsoSysteme.MOBILE);
                        ConsommationStore.verifierCycle(c, r[0][0] + r[0][1], r[3][0] + r[3][1]);
                    }
                } catch (RuntimeException ignore) {
                    // statistiques indisponibles : nouvel essai au prochain passage
                }
                Handler cible = h;
                if (cible != null) cible.postDelayed(this, PERIODE_MS);
            }
        };
        h.post(boucle);
    }

    public static synchronized void arreter() {
        if (h != null && boucle != null) h.removeCallbacks(boucle);
        if (fil != null) fil.quitSafely();
        fil = null;
        h = null;
        boucle = null;
    }
}
