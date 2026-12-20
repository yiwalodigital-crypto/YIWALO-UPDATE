package com.yiwalo.tunnel;

import com.yiwalo.tunnel.config.Configuration;
import android.Manifest;
import android.app.Activity;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.drawable.GradientDrawable;
import android.net.VpnService;
import android.os.Build;
import android.os.Bundle;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import com.yiwalo.tunnel.config.ConfigStore;
import com.yiwalo.tunnel.vpn.YiwaloVpnService;

import java.util.ArrayList;
import java.util.List;

public class MainActivity extends Activity implements AccueilView.Actions {

    private static final String CLE_ONGLET = "onglet";
    private static final int DEMANDE_VPN = 100;
    private static final int DEMANDE_NOTIFICATIONS = 101;

    private static final int[] ICONES = {
            R.drawable.ic_accueil,
            R.drawable.ic_configurations,
            R.drawable.ic_abonnements,
            R.drawable.ic_journaux,
            R.drawable.ic_parametres
    };

    private static final int[] TITRES = {
            R.string.onglet_accueil,
            R.string.onglet_configurations,
            R.string.onglet_abonnements,
            R.string.onglet_journaux,
            R.string.onglet_plus
    };

    private final List<ImageView> onglets = new ArrayList<>();
    private FrameLayout contenu;
    private ImageView plus;
    private ImageView menuBtn;
    private int selection = -1;
    private ConfigStore store;
    private boolean notificationsDemandees = false;

    @Override
    protected void onStart() {
        super.onStart();
        visible = true;
        MiseAJour.verifier(this);
        etaitConnecte = SuiviVpn.etat() == EtatVpn.CONNECTE;
        SuiviVpn.ajouterEcouteur(ecouteurVibration);
        SuiviVpn.ajouterEcouteur(ecouteurMaj);
        VerrouApp.verifier(this);
    }

    /** Vrai tant que l'appli est à l'écran (le service ne vibre alors pas lui-même). */
    public static volatile boolean visible = false;
    private boolean etaitConnecte = false;

    /** Vibre au même instant que l'écran passe à « CONNECTÉ ». */
    private final Runnable ecouteurVibration = () -> {
        boolean connecte = SuiviVpn.etat() == EtatVpn.CONNECTE;
        if (connecte && !etaitConnecte) {
            Vibration.fort(MainActivity.this);
        }
        etaitConnecte = connecte;
    };

    /** Relance la vérification de mise à jour dès que le VPN est connecté (accès par le tunnel). */
    private final Runnable ecouteurMaj = () -> {
        if (SuiviVpn.etat() == EtatVpn.CONNECTE) {
            MiseAJour.actualiser(MainActivity.this);
        }
    };

    @Override
    protected void onStop() {
        visible = false;
        SuiviVpn.retirerEcouteur(ecouteurVibration);
        SuiviVpn.retirerEcouteur(ecouteurMaj);
        VerrouApp.noterSortie();
        super.onStop();
    }

    @Override
    protected void attachBaseContext(android.content.Context base) {
        android.content.SharedPreferences p = base.getSharedPreferences(
                "yiwalo_apparence", android.content.Context.MODE_PRIVATE);
        boolean sombre = p.getBoolean("sombre", true);
        java.util.Locale loc = new java.util.Locale(p.getString("langue", "fr"));
        java.util.Locale.setDefault(loc);
        android.content.res.Configuration cfg =
                new android.content.res.Configuration(base.getResources().getConfiguration());
        cfg.uiMode = (cfg.uiMode & ~android.content.res.Configuration.UI_MODE_NIGHT_MASK)
                | (sombre ? android.content.res.Configuration.UI_MODE_NIGHT_YES
                : android.content.res.Configuration.UI_MODE_NIGHT_NO);
        cfg.setLocale(loc);
        Ui.appliquerTheme(sombre);
        T.en = "en".equals(p.getString("langue", "fr"));
        super.attachBaseContext(base.createConfigurationContext(cfg));
    }

    @Override
    @SuppressWarnings("deprecation")
    protected void onCreate(Bundle etat) {
        super.onCreate(etat);
        setContentView(R.layout.activity_main);
        if (android.os.Build.VERSION.SDK_INT >= 33) {
            getOnBackInvokedDispatcher().registerOnBackInvokedCallback(
                    android.window.OnBackInvokedDispatcher.PRIORITY_DEFAULT,
                    () -> gererRetour());
        }
        if (!getSharedPreferences("yiwalo_apparence", MODE_PRIVATE).getBoolean("sombre", true)
                && android.os.Build.VERSION.SDK_INT >= 26) {
            getWindow().getDecorView().setSystemUiVisibility(
                    View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR
                            | View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR);
        }
        store = new ConfigStore(this);
        if (store.purgerExpirees() > 0) {
            android.widget.Toast.makeText(this, "Abonnement expiré : configuration supprimée.", android.widget.Toast.LENGTH_LONG).show();
        }

        View racine = findViewById(R.id.racine);
        racine.setOnApplyWindowInsetsListener((vue, insets) -> {
            vue.setPadding(
                    insets.getSystemWindowInsetLeft(),
                    insets.getSystemWindowInsetTop(),
                    insets.getSystemWindowInsetRight(),
                    insets.getSystemWindowInsetBottom());
            return insets;
        });

        menuBtn = findViewById(R.id.menu);
        menuBtn.setContentDescription(getString(TITRES[4]));
        menuBtn.setOnClickListener(v -> afficher(4));
        plus = findViewById(R.id.plus);
        GradientDrawable fondPlus = new GradientDrawable();
        fondPlus.setShape(GradientDrawable.OVAL);
        fondPlus.setColor(getColor(R.color.bleu));
        plus.setBackground(fondPlus);
        plus.setOnClickListener(v -> afficherMenuPlus());

        contenu = findViewById(R.id.contenu);
        LinearLayout barre = findViewById(R.id.barre);
        for (int i = 0; i < TITRES.length - 1; i++) {
            ImageView onglet = creerOnglet(i);
            onglets.add(onglet);
            barre.addView(onglet);
        }

        int depart = etat == null ? 0 : etat.getInt(CLE_ONGLET, 0);
        afficher(depart);
        T.demarrer(contenu);
        if (etat == null) {
            gererFichierRecu(getIntent());
        }
    }


    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        gererFichierRecu(intent);
    }

    @SuppressWarnings("deprecation")
    private void gererFichierRecu(Intent intent) {
        if (intent == null) {
            return;
        }
        String action = intent.getAction();
        android.net.Uri uri = null;
        String texte = null;
        if (Intent.ACTION_VIEW.equals(action)) {
            uri = intent.getData();
        } else if (Intent.ACTION_SEND.equals(action)) {
            uri = (android.net.Uri) intent.getParcelableExtra(Intent.EXTRA_STREAM);
            CharSequence t = intent.getCharSequenceExtra(Intent.EXTRA_TEXT);
            if (uri == null && t != null) {
                texte = t.toString();
            }
        } else {
            return;
        }
        intent.setAction(null);
        if (uri != null) {
            try (java.io.InputStream in = getContentResolver().openInputStream(uri)) {
                if (in == null) {
                    throw new java.io.IOException("flux vide");
                }
                java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
                byte[] tampon = new byte[4096];
                int n;
                while ((n = in.read(tampon)) > 0 && out.size() < 65536) {
                    out.write(tampon, 0, n);
                }
                texte = out.toString("UTF-8");
            } catch (java.io.IOException | RuntimeException e) {
                T.toast(this, "Impossible de lire le fichier", Toast.LENGTH_LONG).show();
                return;
            }
        }
        texte = texte == null ? "" : texte.trim();
        if (!PartageConfig.commenceParCode(texte) || !PartageConfig.estCode(texte)) {
            T.toast(this, "Fichier non reconnu", Toast.LENGTH_LONG).show();
            return;
        }
        EtatVpn e = SuiviVpn.etat();
        if (e != EtatVpn.DECONNECTE && e != EtatVpn.ERREUR) {
            T.toast(this, R.string.acc_deconnecter_d_abord, Toast.LENGTH_SHORT).show();
            return;
        }
        new ConfigurationsView(this, store).traiter(texte);
    }

    public void allerAccueil() {
        actualiserAccueil();
    }

    public void actualiserAccueil() {
        selection = -1;
        afficher(0);
    }

    @Override
    protected void onSaveInstanceState(Bundle etat) {
        super.onSaveInstanceState(etat);
        etat.putInt(CLE_ONGLET, selection);
    }


    private boolean pretAModifier() {
        EtatVpn e = SuiviVpn.etat();
        if (e != EtatVpn.DECONNECTE && e != EtatVpn.ERREUR) {
            T.toast(this, R.string.acc_deconnecter_d_abord, Toast.LENGTH_SHORT).show();
            return false;
        }
        return true;
    }

    private void afficherMenuPlus() {
        final android.app.Dialog dlg = new android.app.Dialog(this);
        dlg.requestWindowFeature(android.view.Window.FEATURE_NO_TITLE);
        final LinearLayout feuille = new LinearLayout(this);
        feuille.setOrientation(LinearLayout.VERTICAL);
        feuille.setPadding(dp(8), dp(8), dp(8), dp(4));
        GradientDrawable fond = new GradientDrawable();
        fond.setColor(0xFF111827);
        fond.setCornerRadius(dp(16));
        fond.setStroke(dp(1), 0xFF263046);
        feuille.setBackground(fond);
        pagePlus(dlg, feuille, 0);
        dlg.setContentView(feuille);
        android.view.Window w = dlg.getWindow();
        if (w != null) {
            w.setBackgroundDrawable(new android.graphics.drawable.ColorDrawable(0));
            w.setLayout(dp(210), ViewGroup.LayoutParams.WRAP_CONTENT);
            w.setGravity(Gravity.TOP | Gravity.END);
            android.view.WindowManager.LayoutParams p = w.getAttributes();
            p.x = dp(12);
            p.y = dp(96);
            p.dimAmount = 0.25f;
            w.setAttributes(p);
            w.addFlags(android.view.WindowManager.LayoutParams.FLAG_DIM_BEHIND);
        }
        dlg.show();
    }

    private void pagePlus(final android.app.Dialog dlg, final LinearLayout f, int page) {
        f.removeAllViews();
        if (page == 0) {
            f.addView(ligneMini("Configuration", "›", 0xFF4ADE80, () -> pagePlus(dlg, f, 1)));
            f.addView(ligneMini("Importer", "›", 0xFF22D3EE, () -> pagePlus(dlg, f, 2)));
            f.addView(ligneMini("Exporter", "", 0xFFFF9F43, () -> {
                dlg.dismiss();
                Configuration a = store.active();
                if (a == null) {
                    T.toast(this, R.string.msg_aucune_config, Toast.LENGTH_LONG).show();
                } else {
                    PartageDialogue.ouvrir(this, a);
                }
            }));
        } else if (page == 1) {
            f.addView(ligneMini("‹  Retour", "", 0xFF64748B, () -> pagePlus(dlg, f, 0)));
            f.addView(ligneMini("V2Ray", "", 0xFF4ADE80, () -> {
                dlg.dismiss();
                afficherSaisieV2ray();
            }));
            f.addView(ligneMini("Hysteria2", "", 0xFFFF9F43, () -> {
                dlg.dismiss();
                FormulaireQuic.ouvrir(this, store, null, com.yiwalo.tunnel.config.TypeConnexion.HYSTERIA2, this::actualiserAccueil);
            }));
            f.addView(ligneMini("Slow DNS", "", 0xFF4ADE80, () -> {
                dlg.dismiss();
                FormulaireSlowDns.ouvrir(this, store, null, this::actualiserAccueil);
            }));
f.addView(ligneMini("SSH", "", 0xFF4ADE80, () -> {
                dlg.dismiss();
                FormulaireSsh.ouvrir(this, store, null, this::actualiserAccueil);
            }));
        } else {
            f.addView(ligneMini("‹  Retour", "", 0xFF64748B, () -> pagePlus(dlg, f, 0)));
            f.addView(ligneMini("Fichier", "", 0xFF22D3EE, () -> {
                dlg.dismiss();
                importerFichier();
            }));
            f.addView(ligneMini("Presse-papiers", "", 0xFF22D3EE, () -> {
                dlg.dismiss();
                Importation.depuisPressePapiers(this, store, this::actualiserAccueil);
            }));
        }
    }

    private View ligneMini(String titre, String fleche, int couleur, final Runnable action) {
        LinearLayout l = new LinearLayout(this);
        l.setOrientation(LinearLayout.HORIZONTAL);
        l.setGravity(Gravity.CENTER_VERTICAL);
        l.setPadding(dp(10), dp(10), dp(12), dp(10));
        GradientDrawable g = new GradientDrawable();
        g.setCornerRadius(dp(10));
        g.setColor(0xFF1B2436);
        l.setBackground(g);
        View barre = new View(this);
        GradientDrawable gb = new GradientDrawable();
        gb.setCornerRadius(dp(2));
        gb.setColor(couleur);
        barre.setBackground(gb);
        l.addView(barre, new LinearLayout.LayoutParams(dp(4), dp(20)));
        TextView t = new TextView(this);
        t.setText(titre);
        t.setTextSize(14f);
        t.setTextColor(0xFFFFFFFF);
        t.setPadding(dp(10), 0, 0, 0);
        l.addView(t, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        TextView fl = new TextView(this);
        fl.setText(fleche);
        fl.setTextSize(18f);
        fl.setTextColor(couleur);
        l.addView(fl);
        l.setOnClickListener(v -> action.run());
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.bottomMargin = dp(4);
        l.setLayoutParams(lp);
        return l;
    }

    private TextView sectionMenu(String t) {
        TextView v = new TextView(this);
        v.setText(t);
        v.setTextSize(12f);
        v.setTypeface(v.getTypeface(), android.graphics.Typeface.BOLD);
        v.setTextColor(0xFF64748B);
        v.setPadding(dp(4), dp(14), 0, dp(6));
        return v;
    }

    private View ligneMenu(String titre, String sous, int couleur,
                           final android.app.Dialog dlg, final Runnable action) {
        LinearLayout l = new LinearLayout(this);
        l.setOrientation(LinearLayout.HORIZONTAL);
        l.setGravity(Gravity.CENTER_VERTICAL);
        l.setPadding(dp(14), dp(12), dp(14), dp(12));
        GradientDrawable g = new GradientDrawable();
        g.setCornerRadius(dp(14));
        g.setColor(0xFF1B2436);
        l.setBackground(g);
        View barre = new View(this);
        GradientDrawable gb = new GradientDrawable();
        gb.setCornerRadius(dp(3));
        gb.setColor(couleur);
        barre.setBackground(gb);
        l.addView(barre, new LinearLayout.LayoutParams(dp(5), dp(38)));
        LinearLayout txt = new LinearLayout(this);
        txt.setOrientation(LinearLayout.VERTICAL);
        txt.setPadding(dp(14), 0, 0, 0);
        TextView a = new TextView(this);
        a.setText(titre);
        a.setTextSize(16f);
        a.setTextColor(0xFFFFFFFF);
        a.setTypeface(a.getTypeface(), android.graphics.Typeface.BOLD);
        TextView b = new TextView(this);
        b.setText(sous);
        b.setTextSize(12f);
        b.setTextColor(0xFF94A3B8);
        txt.addView(a);
        txt.addView(b);
        l.addView(txt);
        l.setOnClickListener(v -> {
            dlg.dismiss();
            action.run();
        });
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.bottomMargin = dp(8);
        l.setLayoutParams(lp);
        return l;
    }

    private void importerFichier() {
        if (!true) {
            return;
        }
        SelecteurFichier.ouvrir(this, uri -> {
            try (java.io.InputStream in = getContentResolver().openInputStream(uri)) {
                if (in == null) {
                    throw new java.io.IOException("flux vide");
                }
                java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
                byte[] tampon = new byte[4096];
                int n;
                while ((n = in.read(tampon)) > 0 && out.size() < 65536) {
                    out.write(tampon, 0, n);
                }
                String texte = out.toString("UTF-8").trim();
                if (texte.isEmpty()) {
                    T.toast(this, "Fichier vide", Toast.LENGTH_LONG).show();
                    return;
                }
                new ConfigurationsView(this, store).traiter(texte);
                actualiserAccueil();
            } catch (java.io.IOException | RuntimeException e) {
                T.toast(this, "Impossible de lire le fichier", Toast.LENGTH_LONG).show();
            }
        });
    }


    private void afficherSaisieV2ray() {
        if (!true) {
            return;
        }
        new ConfigurationsView(this, store).afficherSaisie();
    }

    private void ajouterV2ray() {
        if (!true) {
            return;
        }
        try {
            Configuration modele = com.yiwalo.tunnel.config.ImportateurLiens.analyser(
                    "vless://00000000-0000-0000-0000-000000000000@exemple.com:443"
                            + "?type=tcp&security=tls#Nouvelle configuration");
            store.ajouter(modele);
            EditeurConfig.ouvrir(this, store, modele, this::actualiserAccueil);
        } catch (Exception e) {
            T.toast(this, "Création impossible : " + e.getMessage(), Toast.LENGTH_LONG).show();
        }
    }

    private void importerDepuisPressePapiers() {
        EtatVpn e = SuiviVpn.etat();
        if (e != EtatVpn.DECONNECTE && e != EtatVpn.ERREUR) {
            T.toast(this, R.string.acc_deconnecter_d_abord, Toast.LENGTH_SHORT).show();
            return;
        }
        Importation.depuisPressePapiers(this, store, this::actualiserAccueil);
    }

    @Override
    public void connecter() {
        if (store.active() == null) {
            T.toast(this, R.string.msg_aucune_config, Toast.LENGTH_LONG).show();
            return;
        }
        if (Build.VERSION.SDK_INT >= 33
                && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS)
                != PackageManager.PERMISSION_GRANTED
                && !notificationsDemandees) {
            notificationsDemandees = true;
            requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS},
                    DEMANDE_NOTIFICATIONS);
            return;
        }
        demanderVpn();
    }

    @Override
    public void deconnecter() {
        try {
            startService(new Intent(this, YiwaloVpnService.class)
                    .setAction(YiwaloVpnService.ACTION_DECONNECTER));
        } catch (RuntimeException e) {
            Journal.erreur("Impossible de demander la déconnexion : " + e);
        }
    }

    @Override
    public void onRequestPermissionsResult(int code, String[] permissions, int[] resultats) {
        super.onRequestPermissionsResult(code, permissions, resultats);
        if (code == DEMANDE_NOTIFICATIONS) {
            demanderVpn();
        }
    }

    private void demanderVpn() {
        Intent preparation = VpnService.prepare(this);
        if (preparation != null) {
            Journal.info("Demande d'autorisation VPN à Android.");
            startActivityForResult(preparation, DEMANDE_VPN);
        } else {
            demarrerService();
        }
    }

    @Override
    @SuppressWarnings("deprecation")
    protected void onActivityResult(int code, int resultat, Intent donnees) {
        super.onActivityResult(code, resultat, donnees);
        if (code == DEMANDE_VPN) {
            if (resultat == RESULT_OK) {
                demarrerService();
            } else {
                Journal.avertissement("Autorisation VPN refusée par l'utilisateur.");
                SuiviVpn.changer(EtatVpn.ERREUR, getString(R.string.vpn_autorisation_refusee));
            }
        }
    }

    private void demarrerService() {
        try {
            startForegroundService(new Intent(this, YiwaloVpnService.class)
                    .setAction(YiwaloVpnService.ACTION_CONNECTER));
        } catch (RuntimeException e) {
            Journal.erreur("Impossible de démarrer le service VPN : " + e);
            SuiviVpn.changer(EtatVpn.ERREUR, "Impossible de démarrer le service VPN.");
        }
        demanderOptimisationBatterie();
    }

    private void demanderOptimisationBatterie() {
        try {
            android.os.PowerManager pm = (android.os.PowerManager) getSystemService(POWER_SERVICE);
            android.content.SharedPreferences sp =
                    getSharedPreferences("yiwalo_reglages", MODE_PRIVATE);
            if (pm != null && !pm.isIgnoringBatteryOptimizations(getPackageName())
                    && !sp.getBoolean("batterie_demandee", false)) {
                sp.edit().putBoolean("batterie_demandee", true).apply();
                startActivity(new Intent(
                        android.provider.Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                        android.net.Uri.parse("package:" + getPackageName())));
            }
        } catch (RuntimeException ignore) {
            // réglage indisponible sur ce téléphone
        }
    }

    private ImageView creerOnglet(int index) {
        ImageView icone = new ImageView(this);
        icone.setImageResource(ICONES[index]);
        icone.setPadding(dp(14), dp(14), dp(14), dp(14));
        icone.setContentDescription(getString(TITRES[index]));
        icone.setLayoutParams(new LinearLayout.LayoutParams(0, dp(56), 1f));
        icone.setOnClickListener(v -> afficher(index));
        return icone;
    }

    private int ecranCourant = 0;
    private int ecranPrecedent = 0;

    @Override
    public void onBackPressed() {
        gererRetour();
    }

    private void gererRetour() {
        if (ecranCourant == 4 && contenu.getChildCount() > 0
                && contenu.getChildAt(0) instanceof PlusView
                && ((PlusView) contenu.getChildAt(0)).fermerSousPage()) {
            return;
        }
        if (ecranCourant == 4 && ecranPrecedent != 4) {
            afficher(ecranPrecedent);
        } else if (ecranCourant != 0) {
            afficher(0);
        } else {
            moveTaskToBack(true); // le VPN reste actif
        }
    }

    public void afficher(int index) {
        if (index != ecranCourant) { ecranPrecedent = ecranCourant; }
        ecranCourant = index;
        if (index == selection) {
            return;
        }
        selection = index;

        for (int i = 0; i < onglets.size(); i++) {
            onglets.get(i).setColorFilter(
                    getColor(i == index ? R.color.bleu_clair : R.color.texte_discret));
        }
        plus.setVisibility(index == 0 ? View.VISIBLE : View.INVISIBLE);
        menuBtn.setColorFilter(getColor(index == 4 ? R.color.bleu_clair : R.color.texte));

        View affiche;
        if (index == 0) {
            affiche = new AccueilView(this, store.active(), this);
        } else if (index == 1) {
            affiche = new ConfigsAvecTest(this, store);
        } else if (index == 3) {
            affiche = new JournauxView(this);
        } else if (index == 2) {
            affiche = new AbonnementsView(this);
        } else if (index == 4) {
            affiche = new PlusView(this);
        } else {
            TextView ecran = new TextView(this);
            ecran.setText(getString(TITRES[index]) + "\n\n" + getString(R.string.section_en_cours));
            ecran.setTextColor(getColor(R.color.texte));
            ecran.setTextSize(18f);
            ecran.setGravity(Gravity.CENTER);
            affiche = ecran;
        }
        contenu.removeAllViews();
        contenu.addView(affiche, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
    }


    @Override
    public void choisirConfiguration() {
        final List<com.yiwalo.tunnel.config.Configuration> liste = store.lister();
        if (liste == null || liste.isEmpty()) {
            T.toast(this,
                    "Aucune configuration. Importez-en une avec le bouton +.",
                    android.widget.Toast.LENGTH_SHORT).show();
            return;
        }
        com.yiwalo.tunnel.config.Configuration act = store.active();
        String[] noms = new String[liste.size()];
        int coche = -1;
        for (int i = 0; i < liste.size(); i++) {
            com.yiwalo.tunnel.config.Configuration c = liste.get(i);
            String nom = (c.nom == null || c.nom.trim().isEmpty()) ? "Sans nom" : c.nom.trim();
            String type = c.type == null ? "" : "   \u00b7   " + c.type.name().replace('_', ' ');
            noms[i] = nom + type;
            if (act != null && c.id != null && c.id.equals(act.id)) {
                coche = i;
            }
        }
        new android.app.AlertDialog.Builder(this,
                android.R.style.Theme_DeviceDefault_Dialog_Alert)
                .setTitle(T.t("Choisir la configuration"))
                .setSingleChoiceItems(noms, coche, (d, which) -> {
                    if (!pretAModifier()) { d.dismiss(); return; }
                store.selectionner(liste.get(which).id);
                    d.dismiss();
                    contenu.removeAllViews();
                    contenu.addView(new AccueilView(this, store.active(), this),
                            new FrameLayout.LayoutParams(
                                    ViewGroup.LayoutParams.MATCH_PARENT,
                                    ViewGroup.LayoutParams.MATCH_PARENT));
                })
                .setNegativeButton(T.t("Annuler"), null)
                .show();
    }

    private int dp(int valeur) {
        return Math.round(valeur * getResources().getDisplayMetrics().density);
    }
}
