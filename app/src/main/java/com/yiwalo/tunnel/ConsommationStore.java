package com.yiwalo.tunnel;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.net.TrafficStats;
import android.os.Build;
import com.yiwalo.tunnel.vpn.YiwaloVpnService;
import android.content.SharedPreferences;
import java.text.SimpleDateFormat;
import java.util.Calendar;
import java.util.Date;
import java.util.Locale;

/** Historique persistant de la consommation de données (jour par jour). */
final class ConsommationStore {
    private static final String PREFS = "conso_historique";
    private static final SimpleDateFormat FMT = new SimpleDateFormat("yyyy-MM-dd", Locale.US);

    private ConsommationStore() {}

    private static SharedPreferences prefs(Context c) {
        return c.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    private static String cle(String prefixe, String date) {
        return prefixe + "_" + date;
    }

    /** À appeler avec le delta d'octets reçu/envoyé depuis le dernier appel. */
    static synchronized void ajouter(Context c, long deltaRx, long deltaTx) {
        if (deltaRx < 0) deltaRx = 0;
        if (deltaTx < 0) deltaTx = 0;
        if (deltaRx == 0 && deltaTx == 0) return;
        SharedPreferences p = prefs(c);
        String aujourdhui = FMT.format(new Date());
        SharedPreferences.Editor e = p.edit();
        e.putLong(cle("rx", aujourdhui), p.getLong(cle("rx", aujourdhui), 0) + deltaRx);
        e.putLong(cle("tx", aujourdhui), p.getLong(cle("tx", aujourdhui), 0) + deltaTx);
        e.putLong("total_rx", p.getLong("total_rx", 0) + deltaRx);
        e.putLong("total_tx", p.getLong("total_tx", 0) + deltaTx);
        e.apply();
    }

    private static long dernierRx = -1, dernierTx = -1;

    /**
     * Lit les compteurs de l'application et enregistre la différence depuis le dernier appel.
     * À appeler régulièrement (écran de consommation ET service VPN) : un seul endroit compte.
     */
    static synchronized void echantillonner(Context c) {
        // compteurs des données mobiles de TOUT le téléphone (pas seulement de l'application)
        long rx = TrafficStats.getMobileRxBytes();
        long tx = TrafficStats.getMobileTxBytes();
        if (rx < 0 || tx < 0) return;
        if (dernierRx >= 0) ajouter(c, rx - dernierRx, tx - dernierTx);
        dernierRx = rx;
        dernierTx = tx;
    }

    // ---------------------------------------------------------------- Quotas

    private static final String PREFS_QUOTA = "conso_quota";
    private static final SimpleDateFormat FMT_MOIS = new SimpleDateFormat("yyyy-MM", Locale.US);

    private static SharedPreferences quota(Context c) {
        return c.getSharedPreferences(PREFS_QUOTA, Context.MODE_PRIVATE);
    }

    /** periode = "alerte" (sonnerie) ou "coupure" (alerte + déconnexion). unite = 0 pour Mo, 1 pour Go. texte vide = pas de limite. */
    static void definirLimite(Context c, String periode, String texte, int unite) {
        long avant = limiteOctets(c, periode);
        SharedPreferences.Editor e = quota(c).edit()
                .putString("val_" + periode, texte == null ? "" : texte.trim())
                .putInt("unite_" + periode, unite);
        e.commit();
        // les alertes déjà envoyées ne sont remises à zéro que si la limite change vraiment
        if (limiteOctets(c, periode) != avant) {
            quota(c).edit().remove("fait_" + periode).apply();
        }
    }

    /**
     * Lit un nombre saisi par l'utilisateur : 1, 2, 1,2, 1.5, 0,75 ... (virgule ou point).
     * Retourne 0 si vide, -1 si ce n'est pas un nombre.
     */
    static double lireNombre(String texte) {
        if (texte == null) return 0;
        String t = texte.trim().replace(" ", "").replace(',', '.');
        if (t.isEmpty() || t.equals(".")) return 0;
        int p = t.indexOf('.');
        if (p >= 0) t = t.substring(0, p + 1) + t.substring(p + 1).replace(".", "");
        try {
            double v = Double.parseDouble(t);
            return (Double.isNaN(v) || Double.isInfinite(v)) ? -1 : v;
        } catch (NumberFormatException e) {
            return -1;
        }
    }

    static String limiteTexte(Context c, String periode) {
        return quota(c).getString("val_" + periode, "");
    }

    static int limiteUnite(Context c, String periode) {
        return quota(c).getInt("unite_" + periode, 0);
    }

    static long limiteOctets(Context c, String periode) {
        double v = lireNombre(limiteTexte(c, periode));
        if (v <= 0) return 0;
        double mult = limiteUnite(c, periode) == 1 ? 1073741824d : 1048576d;
        return (long) (v * mult);
    }

    /**
     * Compare la consommation réelle (celle des paramètres Android) aux deux limites :
     * « alerte » : limite du JOUR, simple notification avec un son discret ;
     * « coupure » : limite du MOIS (cycle), notification avec une sirène puis déconnexion du VPN.
     * Chaque limite ne se déclenche qu'une fois par jour, respectivement par cycle.
     */
    static synchronized void verifierCycle(Context c, long utiliseJour, long utiliseCycle) {
        long lim = limiteOctets(c, "alerte");
        String jour = FMT.format(new Date());
        if (lim > 0 && utiliseJour >= lim && !dejaFait(c, "alerte", jour)) {
            marquerFait(c, "alerte", jour);
            notifier(c, true, utiliseJour, lim);
        }
        String cycle = ConsoSysteme.idCycle(c);
        lim = limiteOctets(c, "coupure");
        if (lim > 0 && utiliseCycle >= lim && !dejaFait(c, "coupure", cycle)) {
            marquerFait(c, "coupure", cycle);
            notifier(c, false, utiliseCycle, lim);
            if (SuiviVpn.etat() != EtatVpn.DECONNECTE) {
                try {
                    c.startService(new Intent(c, YiwaloVpnService.class)
                            .setAction(YiwaloVpnService.ACTION_DECONNECTER));
                } catch (RuntimeException ignore) {
                    // service non joignable : la notification a déjà prévenu l'utilisateur
                }
            }
        }
    }

    private static boolean dejaFait(Context c, String periode, String cycle) {
        return cycle.equals(quota(c).getString("fait_" + periode, ""));
    }

    private static void marquerFait(Context c, String periode, String cycle) {
        quota(c).edit().putString("fait_" + periode, cycle).commit();
    }

    private static void notifier(Context c, boolean sonnerie, long utilise, long lim) {
        try {
            NotificationManager nm =
                    (NotificationManager) c.getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm == null) return;
            String canal = sonnerie ? "quota_alerte_v2" : "quota_coupure_v2";
            nm.deleteNotificationChannel("quota_sonnerie");
            nm.deleteNotificationChannel("quota_coupure");
            if (nm.getNotificationChannel(canal) == null) {
                NotificationChannel ch = new NotificationChannel(canal,
                        sonnerie ? "Limite du jour" : "Limite du mois (coupure du VPN)",
                        NotificationManager.IMPORTANCE_HIGH);
                // sons propres à l'application, différents l'un de l'autre
                ch.setSound(android.net.Uri.parse("android.resource://" + c.getPackageName()
                                + "/raw/" + (sonnerie ? "quota_alerte" : "quota_coupure")),
                        new android.media.AudioAttributes.Builder()
                                .setUsage(android.media.AudioAttributes.USAGE_NOTIFICATION)
                                .setContentType(android.media.AudioAttributes.CONTENT_TYPE_SONIFICATION)
                                .build());
                ch.enableVibration(!sonnerie);
                nm.createNotificationChannel(ch);
            }
            String titre = sonnerie
                    ? "Limite du jour atteinte : " + ConsommationView.taille(lim)
                    : "Limite du mois atteinte : " + ConsommationView.taille(lim);
            String texte = sonnerie
                    ? "Consommation aujourd’hui : " + ConsommationView.taille(utilise)
                    : "Le VPN a été déconnecté. Consommation du mois : " + ConsommationView.taille(utilise);
            Notification.Builder b = new Notification.Builder(c, canal);
            b.setSmallIcon(android.R.drawable.stat_sys_warning)
                    .setContentTitle(titre)
                    .setContentText(texte)
                    .setAutoCancel(true);
            Intent ouvrir = c.getPackageManager().getLaunchIntentForPackage(c.getPackageName());
            if (ouvrir != null) {
                b.setContentIntent(PendingIntent.getActivity(c, 0, ouvrir,
                        PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE));
            }
            nm.notify(sonnerie ? 4101 : 4102, b.build());
        } catch (Exception ignore) {
            // pas de permission de notification : on ne plante pas
        }
    }

    /** decalage = 0 pour aujourd'hui, 1 pour hier, etc. */
    static long[] jour(Context c, int decalage) {
        Calendar cal = Calendar.getInstance();
        cal.add(Calendar.DAY_OF_YEAR, -decalage);
        String date = FMT.format(cal.getTime());
        SharedPreferences p = prefs(c);
        return new long[] { p.getLong(cle("rx", date), 0), p.getLong(cle("tx", date), 0) };
    }

    /** Depuis lundi (inclus) jusqu'à aujourd'hui. */
    static long[] semaine(Context c) {
        Calendar cal = Calendar.getInstance();
        int jourSemaine = cal.get(Calendar.DAY_OF_WEEK);
        int decalageLundi = (jourSemaine == Calendar.SUNDAY) ? 6 : jourSemaine - Calendar.MONDAY;
        long rx = 0, tx = 0;
        for (int i = 0; i <= decalageLundi; i++) {
            long[] j = jour(c, i);
            rx += j[0];
            tx += j[1];
        }
        return new long[] { rx, tx };
    }

    /** Depuis le 1er du mois jusqu'à aujourd'hui. */
    static long[] mois(Context c) {
        Calendar cal = Calendar.getInstance();
        int jourDuMois = cal.get(Calendar.DAY_OF_MONTH);
        long rx = 0, tx = 0;
        for (int i = 0; i < jourDuMois; i++) {
            long[] j = jour(c, i);
            rx += j[0];
            tx += j[1];
        }
        return new long[] { rx, tx };
    }

    static long[] total(Context c) {
        SharedPreferences p = prefs(c);
        return new long[] { p.getLong("total_rx", 0), p.getLong("total_tx", 0) };
    }
}
