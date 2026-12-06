package com.yiwalo.tunnel;

import android.animation.ObjectAnimator;
import android.app.Activity;
import android.content.Intent;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.animation.DecelerateInterpolator;
import android.view.animation.OvershootInterpolator;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;

/**
 * Écran de démarrage : logo animé, nom de l'application et barre de chargement.
 * Affiché une seule fois à chaque démarrage de l'application (pas quand on revient dessus).
 */
public class SplashActivity extends Activity {
    private static final int FOND = 0xFF0B1020;
    private static final int BLEU = 0xFF3D7BFF;
    private static final int TEXTE = 0xFFE8ECF8;
    private static final int DISCRET = 0xFF8A93AD;
    private static final long DUREE_MS = 1900;

    /** Vrai une fois l'écran de démarrage passé dans ce processus. */
    private static boolean dejaMontre = false;

    private final Handler h = new Handler(Looper.getMainLooper());
    private boolean pret, lance, visible;

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        T.init(this);
        if (dejaMontre) {
            lancer();
            return;
        }
        setContentView(construire());
        h.postDelayed(() -> {
            pret = true;
            if (visible) lancer();
        }, DUREE_MS);
    }

    @Override protected void onStart() {
        super.onStart();
        visible = true;
        if (pret) lancer();
    }

    @Override protected void onStop() {
        visible = false;
        super.onStop();
    }

    @Override protected void onDestroy() {
        h.removeCallbacksAndMessages(null);
        super.onDestroy();
    }

    @Override public void onBackPressed() {
        // on laisse l'écran de démarrage se terminer
    }

    private void lancer() {
        if (lance) return;
        lance = true;
        dejaMontre = true;
        Intent i = new Intent(this, MainActivity.class);
        Intent recu = getIntent();
        if (recu != null && recu.getExtras() != null) i.putExtras(recu.getExtras());
        startActivity(i);
        overridePendingTransition(android.R.anim.fade_in, android.R.anim.fade_out);
        finish();
    }

    private int dp(int v) {
        return Math.round(v * getResources().getDisplayMetrics().density);
    }

    private View construire() {
        FrameLayout racine = new FrameLayout(this);
        racine.setBackgroundColor(FOND);
        racine.setFitsSystemWindows(true);

        // halo discret derrière le logo
        View halo = new View(this);
        GradientDrawable g = new GradientDrawable();
        g.setGradientType(GradientDrawable.RADIAL_GRADIENT);
        g.setGradientRadius(dp(150));
        g.setColors(new int[]{0x333D7BFF, 0x00000000});
        g.setShape(GradientDrawable.OVAL);
        halo.setBackground(g);
        FrameLayout.LayoutParams ph = new FrameLayout.LayoutParams(dp(300), dp(300),
                Gravity.CENTER);
        ph.bottomMargin = dp(60);
        racine.addView(halo, ph);

        LinearLayout centre = new LinearLayout(this);
        centre.setOrientation(LinearLayout.VERTICAL);
        centre.setGravity(Gravity.CENTER_HORIZONTAL);
        racine.addView(centre, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.CENTER));

        // logo
        ImageView logo = new ImageView(this);
        logo.setImageResource(R.drawable.ic_logo);
        GradientDrawable cadre = new GradientDrawable();
        cadre.setColor(0xFF111A33);
        cadre.setCornerRadius(dp(28));
        cadre.setStroke(dp(2), 0x883D7BFF);
        logo.setBackground(cadre);
        logo.setPadding(dp(4), dp(4), dp(4), dp(4));
        centre.addView(logo, new LinearLayout.LayoutParams(dp(116), dp(116)));

        // nom
        TextView nom = new TextView(this);
        nom.setText("YIWALO TUNNEL");
        nom.setTextColor(TEXTE);
        nom.setTextSize(24f);
        nom.setTypeface(Typeface.DEFAULT_BOLD);
        nom.setLetterSpacing(0.16f);
        nom.setGravity(Gravity.CENTER);
        LinearLayout.LayoutParams pn = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        pn.topMargin = dp(26);
        centre.addView(nom, pn);

        // barre de chargement
        FrameLayout piste = new FrameLayout(this);
        GradientDrawable fp = new GradientDrawable();
        fp.setColor(0xFF1B2440);
        fp.setCornerRadius(dp(2));
        piste.setBackground(fp);
        final View remplissage = new View(this);
        GradientDrawable fr = new GradientDrawable();
        fr.setColor(BLEU);
        fr.setCornerRadius(dp(2));
        remplissage.setBackground(fr);
        piste.addView(remplissage, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        LinearLayout.LayoutParams pp = new LinearLayout.LayoutParams(dp(150), dp(3));
        pp.topMargin = dp(34);
        centre.addView(piste, pp);

        // version en bas
        TextView version = new TextView(this);
        String v = "";
        try {
            v = getPackageManager().getPackageInfo(getPackageName(), 0).versionName;
        } catch (Exception ignore) { }
        version.setText(v == null || v.isEmpty() ? "" : "v" + v);
        version.setTextColor(DISCRET);
        version.setTextSize(11f);
        version.setGravity(Gravity.CENTER);
        FrameLayout.LayoutParams pv = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL);
        pv.bottomMargin = dp(28);
        racine.addView(version, pv);

        // animations d'entrée
        logo.setAlpha(0f);
        logo.setScaleX(0.78f);
        logo.setScaleY(0.78f);
        nom.setAlpha(0f);
        nom.setTranslationY(dp(10));
        piste.setAlpha(0f);
        version.setAlpha(0f);
        halo.setAlpha(0f);

        logo.animate().alpha(1f).scaleX(1f).scaleY(1f).setDuration(750)
                .setInterpolator(new OvershootInterpolator(1.1f)).start();
        halo.animate().alpha(1f).setDuration(1000).start();
        nom.animate().alpha(1f).translationY(0f).setStartDelay(350).setDuration(550)
                .setInterpolator(new DecelerateInterpolator()).start();
        piste.animate().alpha(1f).setStartDelay(800).setDuration(400).start();
        version.animate().alpha(1f).setStartDelay(900).setDuration(500).start();

        remplissage.setPivotX(0f);
        remplissage.setScaleX(0f);
        ObjectAnimator barre = ObjectAnimator.ofFloat(remplissage, View.SCALE_X, 0f, 1f);
        barre.setStartDelay(800);
        barre.setDuration(DUREE_MS - 850);
        barre.setInterpolator(new DecelerateInterpolator(1.3f));
        barre.start();

        return racine;
    }
}
