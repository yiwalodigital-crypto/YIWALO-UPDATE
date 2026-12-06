package com.yiwalo.tunnel;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Intent;
import android.content.res.ColorStateList;
import android.graphics.Typeface;
import android.view.Gravity;
import android.view.ViewGroup;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.TextView;
import android.widget.Toast;

/** Fenêtre de progression du téléchargement : pourcentage, taille, vitesse, temps restant. */
final class FenetreMaj {
    private static final int TEXTE = 0xFFE8ECF8;
    private static final int DISCRET = 0xFF9AA4BF;
    private static final int BLEU = 0xFF3D7BFF;
    private static final int ORANGE = 0xFFF59E0B;

    private static AlertDialog courante;
    private static Activity activite;

    private FenetreMaj() { }

    static void afficher(final Activity act, final String nom, final boolean force) {
        if (act.isFinishing() || act.isDestroyed()) return;
        if (courante != null && activite == act && courante.isShowing()) return;
        final float d = act.getResources().getDisplayMetrics().density;

        LinearLayout corps = new LinearLayout(act);
        corps.setOrientation(LinearLayout.VERTICAL);
        corps.setPadding((int) (24 * d), (int) (8 * d), (int) (24 * d), 0);

        final TextView statut = texte(act, 14f, DISCRET, false);
        corps.addView(statut);

        final ProgressBar barre = new ProgressBar(act, null, android.R.attr.progressBarStyleHorizontal);
        barre.setMax(1000);
        barre.setProgressTintList(ColorStateList.valueOf(BLEU));
        barre.setIndeterminateTintList(ColorStateList.valueOf(BLEU));
        LinearLayout.LayoutParams pb = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, (int) (10 * d));
        pb.topMargin = (int) (14 * d);
        corps.addView(barre, pb);

        LinearLayout ligne = new LinearLayout(act);
        ligne.setOrientation(LinearLayout.HORIZONTAL);
        ligne.setGravity(Gravity.CENTER_VERTICAL);
        final TextView pct = texte(act, 24f, TEXTE, true);
        final TextView tailles = texte(act, 14f, TEXTE, false);
        tailles.setGravity(Gravity.END);
        ligne.addView(pct, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        ligne.addView(tailles, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1.4f));
        LinearLayout.LayoutParams pl = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        pl.topMargin = (int) (10 * d);
        corps.addView(ligne, pl);

        final TextView vitesse = texte(act, 13f, DISCRET, false);
        LinearLayout.LayoutParams pv = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        pv.topMargin = (int) (4 * d);
        corps.addView(vitesse, pv);

        corps.setPadding((int) (24 * d), (int) (8 * d), (int) (24 * d), (int) (6 * d));

        final AlertDialog dlg = new AlertDialog.Builder(act,
                android.R.style.Theme_DeviceDefault_Dialog_Alert)
                .setTitle(T.t("Mise à jour") + (nom == null || nom.isEmpty() ? "" : " v" + nom))
                .setView(corps)
                .setCancelable(true)
                .setNegativeButton(T.t("ANNULER"), (x, w) -> {
                    act.startService(new Intent(act, MiseAJourService.class)
                            .setAction(MiseAJourService.ACTION_ANNULER));
                    T.toast(act, "Téléchargement annulé", Toast.LENGTH_SHORT).show();
                })
                .create();

        final Runnable maj = new Runnable() {
            @Override public void run() {
                if (!dlg.isShowing()) return;
                int e = TelechargementMaj.etat;
                if (e == TelechargementMaj.TERMINE) {
                    dlg.dismiss();
                    MiseAJour.installer(act);
                    return;
                }
                if (e == TelechargementMaj.ERREUR) {
                    dlg.dismiss();
                    T.toast(act, TelechargementMaj.message, Toast.LENGTH_LONG).show();
                    return;
                }
                if (e == TelechargementMaj.INACTIF) {
                    dlg.dismiss();
                    return;
                }
                long dj = TelechargementMaj.deja;
                long t = TelechargementMaj.total;
                if (e == TelechargementMaj.ATTENTE) {
                    statut.setTextColor(ORANGE);
                    statut.setText(T.t(TelechargementMaj.message));
                } else {
                    statut.setTextColor(DISCRET);
                    statut.setText(T.t(dj > 0 ? "Téléchargement en cours…" : "Connexion au serveur…"));
                }
                if (t > 0) {
                    barre.setIndeterminate(false);
                    barre.setProgress((int) (dj * 1000 / t));
                    pct.setText((dj * 100 / t) + " %");
                    tailles.setText(ConsommationView.taille(dj) + " / " + ConsommationView.taille(t));
                } else {
                    barre.setIndeterminate(true);
                    pct.setText("");
                    tailles.setText(dj > 0 ? ConsommationView.taille(dj) : "");
                }
                double v = TelechargementMaj.vitesse;
                if (v > 0 && e == TelechargementMaj.EN_COURS) {
                    String s = ConsommationView.debit(v);
                    if (t > dj) s += "  ·  " + restant((long) ((t - dj) / v));
                    vitesse.setText(s);
                } else {
                    vitesse.setText("");
                }
            }
        };
        dlg.setOnDismissListener(x -> {
            TelechargementMaj.retirerEcouteur(maj);
            if (courante == dlg) courante = null;
        });
        TelechargementMaj.ajouterEcouteur(maj);
        courante = dlg;
        activite = act;
        dlg.show();
        maj.run();
    }

    private static String restant(long s) {
        if (s < 60) return "~" + Math.max(1, s) + " s";
        if (s < 3600) return "~" + (s / 60) + " min";
        return "~" + (s / 3600) + " h " + ((s % 3600) / 60) + " min";
    }

    private static TextView texte(Activity a, float taille, int couleur, boolean gras) {
        TextView t = new TextView(a);
        t.setTextSize(taille);
        t.setTextColor(couleur);
        if (gras) t.setTypeface(t.getTypeface(), Typeface.BOLD);
        return t;
    }
}
