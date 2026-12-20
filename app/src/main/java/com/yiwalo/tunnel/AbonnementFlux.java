package com.yiwalo.tunnel;

import android.app.AlertDialog;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.graphics.Typeface;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.text.InputType;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import com.yiwalo.tunnel.config.ConfigStore;
import com.yiwalo.tunnel.config.Configuration;
import com.yiwalo.tunnel.config.ImportateurLiens;
import com.yiwalo.tunnel.config.TypeConnexion;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.security.SecureRandom;
import java.util.UUID;

/** Commande d'un abonnement via le VPS : paiement, attente de validation, import automatique. */
public final class AbonnementFlux {

    private static final String[] BASES = {"http://113.30.149.133:8088"};
    private static volatile int baseActive = 0;
    private static final Handler UI = new Handler(Looper.getMainLooper());
    private static final String ALPHA = "abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789";
    private static AbonnementFlux courant;

    private static final class ErreurServeur extends Exception {
        ErreurServeur(String m) { super(m); }
    }

    private final Context ctx;
    private final String did;
    private final SharedPreferences prefs;
    private AlertDialog fenetre;
    private volatile boolean actif = true;

    private AbonnementFlux(Context c, String did) {
        this.ctx = c;
        this.did = did;
        this.prefs = c.getSharedPreferences("abonnement", Context.MODE_PRIVATE);
        if (courant != null) courant.arreter();
        courant = this;
    }

    public static void demarrer(Context ctx, String reseau, int jours, String did) {
        new AbonnementFlux(ctx, did).commander(reseau, jours);
    }

    /** Essai gratuit : un seul par appareil, créé par le serveur (POST /app/test). */
    public static void essai(Context ctx, String reseau, String did) {
        new AbonnementFlux(ctx, did).demanderEssai(reseau);
    }

    /** À appeler à l'ouverture de l'écran : reprend une commande payée mais pas encore livrée. */
    public static void reprendre(Context ctx, String did) {
        if (courant != null && courant.actif) return;
        AbonnementFlux f = new AbonnementFlux(ctx, did);
        long oid = f.prefs.getLong("oid", 0);
        String tok = f.prefs.getString("tok", "");
        if (oid > 0 && !tok.isEmpty()) f.suivre(oid, tok, true);
    }

    private void arreter() {
        actif = false;
        fermer();
    }

    // ------------------------------------------------------------------ réseau

    /** Réseau mobile instable : on réessaie (3 fois) quand la connexion n'a pas pu s'établir. */
    private static String http(String methode, String chemin, JSONObject corps) throws Exception {
        Exception derniere = null;
        for (int essai = 0; essai < 3; essai++) {
            try {
                return httpUnique(methode, chemin, corps);
            } catch (java.net.ConnectException | java.net.NoRouteToHostException
                     | java.net.UnknownHostException e) {
                derniere = e;
            } catch (java.net.SocketTimeoutException e) {
                String m = String.valueOf(e.getMessage());
                boolean connexion = m.contains("failed to connect") || m.contains("connect timed out");
                if (!connexion && !"GET".equals(methode)) {
                    throw e;
                }
                derniere = e;
            }
            try {
                baseActive = (baseActive + 1) % BASES.length;
                Thread.sleep(1500L * (essai + 1));
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
                break;
            }
        }
        if (derniere == null) {
            derniere = new java.io.IOException("interrompu");
        }
        throw derniere;
    }

    private static String httpUnique(String methode, String chemin, JSONObject corps) throws Exception {
        HttpURLConnection c = (HttpURLConnection) new URL(BASES[baseActive] + chemin).openConnection();
        try {
            c.setConnectTimeout(7000);
            c.setReadTimeout(15000);
            c.setRequestMethod(methode);
            if (corps != null) {
                c.setDoOutput(true);
                c.setRequestProperty("Content-Type", "application/json");
                try (OutputStream o = c.getOutputStream()) {
                    o.write(corps.toString().getBytes("UTF-8"));
                }
            }
            int code = c.getResponseCode();
            InputStream in = code >= 400 ? c.getErrorStream() : c.getInputStream();
            if (in == null) return "{}";
            ByteArrayOutputStream b = new ByteArrayOutputStream();
            byte[] buf = new byte[4096];
            int n;
            while ((n = in.read(buf)) > 0) b.write(buf, 0, n);
            return b.toString("UTF-8");
        } finally {
            c.disconnect();
        }
    }

    private static JSONObject appel(String m, String chemin, JSONObject corps) throws Exception {
        return new JSONObject(http(m, chemin, corps));
    }

    private static String jeton() {
        SecureRandom r = new SecureRandom();
        StringBuilder s = new StringBuilder();
        for (int i = 0; i < 24; i++) s.append(ALPHA.charAt(r.nextInt(ALPHA.length())));
        return s.toString();
    }

    private static String messageErreur(Exception e) {
        if (e instanceof ErreurServeur) {
            if ("trop de commandes".equals(e.getMessage())) {
                return "Trop de commandes en attente. Réessaie demain ou contacte le vendeur.";
            }
            return "Commande refusée par le serveur (" + e.getMessage() + ").";
        }
        return "Impossible de joindre le serveur (" + e.getClass().getSimpleName() + " : " + e.getMessage() + "). Vérifie ta connexion Internet.";
    }

    // ------------------------------------------------------------------ étapes

    private void commander(String reseau, int jours) {
        if (!did.matches("[0-9a-fA-F]{8,32}")) {
            Toast.makeText(ctx, "ID appareil indisponible", Toast.LENGTH_LONG).show();
            return;
        }
        final String tok = jeton();
        chargement("Création de la commande…");
        new Thread(() -> {
            try {
                JSONObject q = new JSONObject().put("did", did).put("tok", tok)
                        .put("net", reseau).put("days", jours);
                JSONObject r = appel("POST", "/app/order", q);
                if (!r.optBoolean("ok")) throw new ErreurServeur(r.optString("err", "?"));
                long oid = r.getLong("oid");
                prefs.edit().putLong("oid", oid).putString("tok", tok).putInt("days", jours).apply();
                UI.post(() -> payer(oid, tok, r.optInt("amount"), r.optJSONArray("pay")));
            } catch (Exception e) {
                UI.post(() -> message("Erreur", messageErreur(e)));
            }
        }).start();
    }

    private boolean essaiEnCours = false;

    private void demanderEssai(String reseau) {
        if (!did.matches("[0-9a-fA-F]{8,32}")) {
            Toast.makeText(ctx, "ID appareil indisponible", Toast.LENGTH_LONG).show();
            return;
        }
        final SharedPreferences essais = ctx.getSharedPreferences("yiwalo_essais", Context.MODE_PRIVATE);
        if (essais.getBoolean("serveur_pris", false)) {
            message("Essai gratuit", "Cet appareil a déjà utilisé son essai gratuit.\n"
                    + "Commande un abonnement pour continuer.");
            return;
        }
        chargement("Création de ton essai gratuit…");
        new Thread(() -> {
            try {
                JSONObject q = new JSONObject().put("did", did).put("net", reseau);
                JSONObject r = appel("POST", "/app/test", q);
                if (!r.optBoolean("ok")) throw new ErreurServeur(r.optString("err", "?"));
                final JSONObject cfg = r.getJSONObject("config");
                UI.post(() -> terminerEssai(cfg, essais));
            } catch (ErreurServeur e) {
                String m = String.valueOf(e.getMessage()).toLowerCase();
                UI.post(() -> {
                    if (m.contains("deja") || m.contains("déjà") || m.contains("used")) {
                        essais.edit().putBoolean("serveur_pris", true).apply();
                        message("Essai gratuit", "Cet appareil a déjà utilisé son essai gratuit.\n"
                                + "Commande un abonnement pour continuer.");
                    } else {
                        message("Essai gratuit", "Essai refusé par le serveur (" + e.getMessage() + ").");
                    }
                });
            } catch (org.json.JSONException e) {
                UI.post(() -> message("Essai gratuit",
                        "L'essai gratuit n'est pas encore disponible sur le serveur."));
            } catch (Exception e) {
                UI.post(() -> message("Essai gratuit", messageErreur(e)));
            }
        }).start();
    }

    private void terminerEssai(JSONObject cfg, SharedPreferences essais) {
        actif = false;
        int n;
        essaiEnCours = true;
        try {
            n = importer(cfg);
        } catch (Exception e) {
            n = -1;
        } finally {
            essaiEnCours = false;
        }
        if (n >= 0) essais.edit().putBoolean("serveur_pris", true).apply();
        if (n > 0) {
            message("Essai gratuit activé ✅", "Ta configuration de test a été ajoutée. "
                    + "Ouvre l'onglet Configurations pour te connecter.");
        } else if (n == 0) {
            message("Essai gratuit", "Cette configuration existe déjà dans ta liste.");
        } else {
            message("Essai gratuit", "L'import automatique a échoué. Réessaie dans un instant.");
        }
    }

    private void payer(long oid, String tok, int montant, JSONArray pay) {
        fermer();
        LinearLayout l = new LinearLayout(ctx);
        l.setOrientation(LinearLayout.VERTICAL);
        l.setPadding(dp(20), dp(8), dp(20), 0);
        l.addView(txt("Montant à payer : " + montant + " F", 18f, 0xFFFFFFFF, true));
        l.addView(txt("1. Touche un code pour composer le paiement :", 14f, 0xFF94A3B8, false));
        for (int i = 0; pay != null && i < pay.length(); i++) {
            JSONObject p = pay.optJSONObject(i);
            if (p == null) continue;
            final String code = p.optString("code");
            TextView t = txt(p.optString("label") + " : " + code, 16f, 0xFF22D3EE, true);
            t.setPadding(0, dp(10), 0, dp(10));
            t.setOnClickListener(v -> {
                try {
                    ctx.startActivity(new Intent(Intent.ACTION_DIAL, Uri.parse("tel:" + Uri.encode(code))));
                } catch (RuntimeException e) {
                    Toast.makeText(ctx, "Impossible d'ouvrir le clavier", Toast.LENGTH_SHORT).show();
                }
            });
            l.addView(t);
        }
        l.addView(txt("2. Une fois payé, entre le numéro avec lequel tu as payé :", 14f, 0xFF94A3B8, false));
        EditText tel = new EditText(ctx);
        tel.setInputType(InputType.TYPE_CLASS_PHONE);
        tel.setHint("Numéro payeur");
        tel.setTextColor(0xFFFFFFFF);
        tel.setHintTextColor(0xFF64748B);
        l.addView(tel);

        AlertDialog d = constructeur().setTitle("Paiement").setView(l)
                .setPositiveButton("J'ai payé", null)
                .setNegativeButton("Annuler", (x, w) -> {
                    prefs.edit().clear().apply();
                    actif = false;
                })
                .show();
        fenetre = d;
        d.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(v -> {
            String num = tel.getText().toString().replaceAll("\\D", "");
            if (num.length() < 8) {
                Toast.makeText(ctx, "Numéro invalide", Toast.LENGTH_SHORT).show();
                return;
            }
            d.getButton(AlertDialog.BUTTON_POSITIVE).setEnabled(false);
            new Thread(() -> {
                try {
                    JSONObject q = new JSONObject().put("oid", oid).put("tok", tok).put("phone", num);
                    JSONObject r = appel("POST", "/app/paid", q);
                    if (!r.optBoolean("ok")) throw new ErreurServeur(r.optString("err", "?"));
                    UI.post(() -> suivre(oid, tok, false));
                } catch (Exception e) {
                    UI.post(() -> message("Erreur", messageErreur(e)));
                }
            }).start();
        });
    }

    private void attente() {
        fermer();
        try {
            fenetre = constructeur().setTitle("Paiement envoyé")
                    .setMessage("En attente de la validation du vendeur…\n\n"
                            + "Cette fenêtre se met à jour toute seule. Tu peux la fermer : "
                            + "ta configuration sera ajoutée dès la validation.")
                    .setPositiveButton("Fermer", null).show();
        } catch (RuntimeException ignore) { }
    }

    private void suivre(long oid, String tok, boolean reprise) {
        actif = true;
        if (!reprise) attente();
        new Thread(() -> {
            boolean affiche = !reprise;
            long fin = System.currentTimeMillis() + 30 * 60 * 1000L;
            while (actif && System.currentTimeMillis() < fin) {
                try {
                    JSONObject r = appel("GET", "/app/status?oid=" + oid + "&tok=" + tok, null);
                    if (!r.optBoolean("ok")) {
                        finir("Commande introuvable", "Cette commande n'existe plus sur le serveur.", affiche);
                        return;
                    }
                    String st = r.optString("status");
                    if ("done".equals(st)) {
                        final JSONObject cfg = r.optJSONObject("config");
                        UI.post(() -> terminer(cfg));
                        return;
                    }
                    if ("refused".equals(st)) {
                        finir("Paiement non validé",
                                "Ton paiement n'a pas été validé. Contacte le vendeur avec ton ID.", affiche);
                        return;
                    }
                    if ("error".equals(st)) {
                        finir("Erreur", "La création du compte a échoué. Contacte le vendeur avec ton ID.", affiche);
                        return;
                    }
                    if ("new".equals(st) && reprise) {
                        finir("", "", false);
                        return;
                    }
                    if (("review".equals(st) || "making".equals(st)) && !affiche) {
                        affiche = true;
                        UI.post(this::attente);
                    }
                } catch (Exception ignore) { }
                try {
                    Thread.sleep(4000);
                } catch (InterruptedException e) {
                    return;
                }
            }
        }).start();
    }

    private void finir(String titre, String texte, boolean afficher) {
        prefs.edit().clear().apply();
        actif = false;
        if (afficher) UI.post(() -> message(titre, texte));
    }

    private void terminer(JSONObject cfg) {
        actif = false;
        int n;
        try {
            n = importer(cfg);
        } catch (Exception e) {
            n = -1;
        }
        if (n >= 0) prefs.edit().clear().apply();   // en cas d'échec on garde la commande pour réessayer
        if (n > 0) {
            message("Abonnement activé ✅", "Ta configuration a été ajoutée. Ouvre l'onglet Configurations pour te connecter.");
        } else if (n == 0) {
            message("Abonnement activé", "Cette configuration existe déjà dans ta liste.");
        } else {
            message("Paiement validé", "Ton paiement est validé mais l'import automatique a échoué. Rouvre l'application pour réessayer, ou contacte le vendeur avec ton ID.");
        }
    }

    /** Config achetée : verrouillée (ni copie, ni partage, ni modification) + date d'expiration. */
    private void appliquer(Configuration c, JSONObject cfg) {
        c.verrouille = true;
        c.achetee = true;
        if (c.message == null || c.message.trim().isEmpty()) {
            c.message = essaiEnCours ? "Essai gratuit YIWALO TUNNEL : une seule fois par appareil."
                    : "Merci pour votre abonnement YIWALO TUNNEL.";
        }
        long exp = cfg.optLong("exp", 0);
        if (exp > 0 && exp < 100000000000L) exp *= 1000L;   // secondes -> ms
        if (exp <= 0) {
            exp = System.currentTimeMillis() + (essaiEnCours
                    ? cfg.optInt("minutes", 60) * 60000L
                    : prefs.getInt("days", 30) * 86400000L);
        }
        c.expireLe = exp;
        if (essaiEnCours) {
            // essai : compte à rebours « ESSAI GRATUIT », et refus si le même fichier revient après la fin
            c.test = true;
            c.testDureeMs = Math.max(60000L, exp - System.currentTimeMillis());
            PartageConfig.appliquerEssai(ctx, c);
        }
    }

    private int importer(JSONObject cfg) throws Exception {
        ConfigStore store = new ConfigStore(ctx);
        if ("slowdns".equals(cfg.optString("type"))) {
            String h = cfg.getString("host");
            int p = cfg.optInt("port", 22);
            String ns = cfg.getString("ns");
            String dns = cfg.optString("dns", "8.8.8.8");
            if (!dns.contains(":")) dns = dns + ":53";
            Configuration c = new Configuration(UUID.randomUUID().toString(),
                    "YIWALO " + cfg.getString("name"), TypeConnexion.SLOWDNS, h, p,
                    "slowdns://" + h + ":" + p + "?ns=" + ns, "");
            c.slowNs = ns;
            c.slowCle = cfg.getString("key");
            c.slowResolveur = dns;
            c.sshUser = cfg.getString("user");
            c.sshMdp = cfg.getString("pass");
            appliquer(c, cfg);
            return store.ajouter(c) ? 1 : 0;
        }
        JSONArray liens = cfg.getJSONArray("links");
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < liens.length(); i++) sb.append(liens.getString(i)).append('\n');
        ImportateurLiens.Resultat res = ImportateurLiens.importer(sb.toString());
        if (res.configurations.isEmpty()) throw new Exception("aucune configuration");
        int n = 0;
        for (Configuration c : res.configurations) {
            c.certNonVerifie = true;
            portPrefere(c);
            appliquer(c, cfg);   // certificat du VPS auto-signé, comme dans DarkTunnel
            if (store.ajouter(c)) n++;
        }
        return n;
    }

    // ------------------------------------------------------------------ interface

    private int dp(int v) {
        return Math.round(v * ctx.getResources().getDisplayMetrics().density);
    }

    private TextView txt(String t, float taille, int couleur, boolean gras) {
        TextView v = new TextView(ctx);
        v.setText(t);
        v.setTextSize(taille);
        v.setTextColor(couleur);
        v.setPadding(0, dp(6), 0, dp(6));
        if (gras) v.setTypeface(v.getTypeface(), Typeface.BOLD);
        return v;
    }

    private AlertDialog.Builder constructeur() {
        return new AlertDialog.Builder(ctx, android.R.style.Theme_DeviceDefault_Dialog_Alert);
    }

    private void fermer() {
        try {
            if (fenetre != null) fenetre.dismiss();
        } catch (RuntimeException ignore) { }
        fenetre = null;
    }

    private void chargement(String t) {
        fermer();
        try {
            fenetre = constructeur().setMessage(t).setCancelable(false).show();
        } catch (RuntimeException ignore) { }
    }

    private void message(String titre, String texte) {
        fermer();
        try {
            fenetre = constructeur().setTitle(titre).setMessage(texte)
                    .setPositiveButton("OK", null).show();
        } catch (RuntimeException ignore) { }
    }

    /** Si 443 sert bien ce serveur en TLS, on l'utilise (Orange BF bride 445). Sinon, port d'origine. */
    private static void portPrefere(Configuration c) {
        try {
            if (c.port == 443 || c.serveur == null) return;
            if (c.type != TypeConnexion.TROJAN) return;
            java.net.Socket brut = new java.net.Socket();
            brut.connect(new java.net.InetSocketAddress(c.serveur, 443), 3000);
            brut.setSoTimeout(3000);
            javax.net.ssl.SSLContext sc = javax.net.ssl.SSLContext.getInstance("TLS");
            sc.init(null, new javax.net.ssl.TrustManager[]{new javax.net.ssl.X509TrustManager() {
                public void checkClientTrusted(java.security.cert.X509Certificate[] a, String b) { }
                public void checkServerTrusted(java.security.cert.X509Certificate[] a, String b) { }
                public java.security.cert.X509Certificate[] getAcceptedIssuers() { return new java.security.cert.X509Certificate[0]; }
            }}, null);
            String sni = (c.sniManuel != null && !c.sniManuel.isEmpty()) ? c.sniManuel : c.serveur;
            try (javax.net.ssl.SSLSocket ss = (javax.net.ssl.SSLSocket) sc.getSocketFactory()
                    .createSocket(brut, sni, 443, true)) {
                ss.startHandshake();
                c.port = 443;
            }
        } catch (Throwable ignore) { }
    }

}
