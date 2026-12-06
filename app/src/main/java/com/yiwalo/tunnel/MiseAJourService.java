package com.yiwalo.tunnel;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.graphics.drawable.Icon;
import android.os.Build;
import android.os.IBinder;

/** Télécharge la mise à jour en arrière-plan, avec une notification de progression. */
public class MiseAJourService extends Service {
    static final String ACTION_ANNULER = "com.yiwalo.tunnel.MAJ_ANNULER";
    static final int ID_PROGRES = 4200;
    static final int ID_FIN = 4201;
    private static final String CANAL = "maj";

    private static volatile boolean actif = false;

    @Override public IBinder onBind(Intent i) {
        return null;
    }

    @Override public int onStartCommand(Intent i, int flags, int startId) {
        if (i != null && ACTION_ANNULER.equals(i.getAction())) {
            if (actif) {
                TelechargementMaj.annuler();
            } else {
                TelechargementMaj.abandonner(this);
                stopSelf();
            }
            return START_NOT_STICKY;
        }
        if (i == null) {
            stopSelf();
            return START_NOT_STICKY;
        }
        creerCanal();
        TelechargementMaj.nomVersion = i.getStringExtra("nom") == null ? "" : i.getStringExtra("nom");
        Notification n = notificationProgres();
        if (Build.VERSION.SDK_INT >= 29) {
            startForeground(ID_PROGRES, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC);
        } else {
            startForeground(ID_PROGRES, n);
        }
        if (actif) return START_NOT_STICKY; // déjà en cours : on ne relance pas

        final String url = i.getStringExtra("url");
        final String sha = i.getStringExtra("sha");
        final long vc = i.getLongExtra("vc", 0);
        final String nom = TelechargementMaj.nomVersion;
        actif = true;
        new Thread(() -> {
            try {
                TelechargementMaj.executer(getApplicationContext(), url, sha, vc, nom,
                        this::mettreAJourNotification);
            } finally {
                actif = false;
                terminer();
            }
        }, "maj-telechargement").start();
        return START_NOT_STICKY;
    }

    private void creerCanal() {
        if (Build.VERSION.SDK_INT >= 26) {
            NotificationManager nm = getSystemService(NotificationManager.class);
            if (nm != null) {
                nm.createNotificationChannel(new NotificationChannel(CANAL,
                        "Mises à jour", NotificationManager.IMPORTANCE_LOW));
            }
        }
    }

    private PendingIntent ouvrirApp() {
        Intent o = getPackageManager().getLaunchIntentForPackage(getPackageName());
        if (o == null) o = new Intent();
        return PendingIntent.getActivity(this, 0, o,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
    }

    private Notification.Builder base() {
        Notification.Builder b = Build.VERSION.SDK_INT >= 26
                ? new Notification.Builder(this, CANAL) : new Notification.Builder(this);
        return b.setContentIntent(ouvrirApp());
    }

    private Notification notificationProgres() {
        long d = TelechargementMaj.deja;
        long t = TelechargementMaj.total;
        String titre = "Mise à jour YIWALO TUNNEL"
                + (TelechargementMaj.nomVersion.isEmpty() ? "" : " v" + TelechargementMaj.nomVersion);
        String texte;
        if (TelechargementMaj.etat == TelechargementMaj.ATTENTE) {
            texte = "Connexion instable, reprise automatique…";
        } else if (t > 0) {
            texte = (d * 100 / t) + " %  ·  " + ConsommationView.taille(d) + " / "
                    + ConsommationView.taille(t)
                    + (TelechargementMaj.vitesse > 0
                    ? "  ·  " + ConsommationView.debit(TelechargementMaj.vitesse) : "");
        } else {
            texte = "Téléchargement en cours…";
        }
        Notification.Builder b = base()
                .setSmallIcon(android.R.drawable.stat_sys_download)
                .setContentTitle(titre)
                .setContentText(texte)
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .setProgress(1000, t > 0 ? (int) (d * 1000 / t) : 0, t <= 0);
        Intent a = new Intent(this, MiseAJourService.class).setAction(ACTION_ANNULER);
        PendingIntent pa = PendingIntent.getService(this, 1, a,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        b.addAction(new Notification.Action.Builder(
                Icon.createWithResource(this, android.R.drawable.ic_menu_close_clear_cancel),
                "Annuler", pa).build());
        return b.build();
    }

    private void mettreAJourNotification() {
        try {
            NotificationManager nm = getSystemService(NotificationManager.class);
            if (nm != null && TelechargementMaj.enCours()) {
                nm.notify(ID_PROGRES, notificationProgres());
            }
        } catch (RuntimeException ignore) {
            // notification refusée : le téléchargement continue quand même
        }
    }

    private void terminer() {
        try {
            stopForeground(Service.STOP_FOREGROUND_REMOVE);
            NotificationManager nm = getSystemService(NotificationManager.class);
            if (nm != null) {
                nm.cancel(ID_PROGRES);
                if (TelechargementMaj.etat == TelechargementMaj.TERMINE) {
                    nm.notify(ID_FIN, base()
                            .setSmallIcon(android.R.drawable.stat_sys_download_done)
                            .setContentTitle("Mise à jour prête")
                            .setContentText("Touche pour installer YIWALO TUNNEL v"
                                    + TelechargementMaj.nomVersion)
                            .setAutoCancel(true).build());
                } else if (TelechargementMaj.etat == TelechargementMaj.ERREUR) {
                    nm.notify(ID_FIN, base()
                            .setSmallIcon(android.R.drawable.stat_notify_error)
                            .setContentTitle("Téléchargement interrompu")
                            .setContentText("Touche pour reprendre là où il s'est arrêté")
                            .setAutoCancel(true).build());
                }
            }
        } catch (RuntimeException ignore) {
            // pas de notification possible
        }
        stopSelf();
    }
}
