package com.yiwalo.tunnel.vpn;

import com.yiwalo.tunnel.config.TypeConnexion;
import com.yiwalo.tunnel.PartageConfig;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.net.LocalServerSocket;
import android.net.LocalSocket;
import android.net.LocalSocketAddress;
import android.net.TrafficStats;
import android.net.VpnService;
import android.os.ParcelFileDescriptor;
import android.os.SystemClock;

import com.yiwalo.tunnel.EtatVpn;
import com.yiwalo.tunnel.Journal;
import com.yiwalo.tunnel.MainActivity;
import com.yiwalo.tunnel.R;
import com.yiwalo.tunnel.SuiviVpn;
import com.yiwalo.tunnel.config.ConfigStore;
import com.yiwalo.tunnel.config.Configuration;
import com.yiwalo.tunnel.config.EditeurLien;
import com.yiwalo.tunnel.config.ErreurImport;

import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileDescriptor;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.UnknownHostException;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;

public class YiwaloVpnService extends VpnService {

    @Override
    protected void attachBaseContext(android.content.Context base) {
        com.yiwalo.tunnel.T.init(base);
        super.attachBaseContext(com.yiwalo.tunnel.T.contexte(base));
    }

    public static final String ACTION_CONNECTER = "com.yiwalo.tunnel.action.CONNECTER";
    public static final String ACTION_DECONNECTER = "com.yiwalo.tunnel.action.DECONNECTER";

    private static final String CANAL = "yiwalo_vpn";
    private static final int ID_PRINCIPALE = 1;
    private static final int ID_INFO = 2;
    private static final Pattern IPV4 = Pattern.compile("^\\d{1,3}(\\.\\d{1,3}){3}$");

    private static final class ErreurVpn extends Exception {
        ErreurVpn(String message) {
            super(message);
        }
    }

    /** Journal épuré : passer à true pour revoir les messages techniques (diagnostic). */
    private static final boolean JOURNAL_DETAILLE = false;

    private static void detail(String message) {
        if (JOURNAL_DETAILLE) {
            Journal.info(message);
        }
    }

    private final Object verrou = new Object();
    private volatile Thread fil;
    private volatile boolean arret;
    private ParcelFileDescriptor tun;
    private Process processus;
    private LocalSocket ecoute;
    private LocalServerSocket serveur;
    private File fichierConfig;
    private File fichierSocket;

    @Override
    public void onCreate() {
        super.onCreate();
        NotificationChannel canal = new NotificationChannel(
                CANAL, getString(R.string.canal_nom), NotificationManager.IMPORTANCE_LOW);
        getSystemService(NotificationManager.class).createNotificationChannel(canal);
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        String action = intent == null ? null : intent.getAction();
        if (ACTION_DECONNECTER.equals(action)) {
            Journal.info("Déconnexion demandée.");
            memoriserVoulu(false);
            deconnecter();
        } else if (ACTION_CONNECTER.equals(action)) {
            memoriserVoulu(true);
            demarrer();
        } else if (intent == null) {
            if (voulu()) {
                detail("Service relancé par Android : reconnexion automatique.");
                demarrer();
            } else {
                stopSelf();
            }
        }
        return START_STICKY;
    }

    private void memoriserVoulu(boolean v) {
        getSharedPreferences("yiwalo_reglages", MODE_PRIVATE)
                .edit().putBoolean("tunnel_voulu", v).apply();
    }

    private boolean voulu() {
        return getSharedPreferences("yiwalo_reglages", MODE_PRIVATE)
                .getBoolean("tunnel_voulu", false);
    }

    @Override
    public void onRevoke() {
        memoriserVoulu(false);
        Journal.avertissement("Android a révoqué l'autorisation VPN.");
        deconnecter();
        super.onRevoke();
    }

    @Override
    public void onDestroy() {
        arret = true;
        com.yiwalo.tunnel.SurveillanceQuota.arreter();
        nettoyer();
        libererVerrouCpu();
        super.onDestroy();
    }

    // ------------------------------------------------------------------
    // Démarrage et arrêt
    // ------------------------------------------------------------------

    private void demarrer() {
        com.yiwalo.tunnel.SurveillanceQuota.demarrer(this);
        try {
            startForeground(ID_PRINCIPALE, notification(R.string.notif_connexion, true));
        } catch (RuntimeException e) {
            String raison = "Impossible de démarrer le service de premier plan : " + e;
            Journal.erreur(raison);
            SuiviVpn.changer(EtatVpn.ERREUR, raison);
            stopSelf();
            return;
        }
        synchronized (verrou) {
            if (fil != null) {
                detail("Une connexion est déjà en cours : demande ignorée.");
                return;
            }
            arret = false;
            debutTentative = SystemClock.elapsedRealtime();
            dernierMotif = "";
            configAffichee = "";
            fil = new Thread(this::connexion, "yiwalo-connexion");
            fil.start();
            demarrerPulsation(fil);
        }
    }

    /** Applique le choix « tunnel par application » ; renvoie true si seules les applications
     *  autorisées passent par le tunnel (l'exclusion de cette application est alors implicite). */
    private boolean appliquerTunnelApps(Builder b) {
        try {
            android.content.SharedPreferences p =
                    getSharedPreferences("yiwalo_tunnel_apps", MODE_PRIVATE);
            String mode = p.getString("mode", "aucun");
            java.util.Set<String> apps = p.getStringSet("apps", null);
            if ("aucun".equals(mode) || apps == null || apps.isEmpty()) {
                return false;
            }
            boolean inclure = "inclure".equals(mode);
            int ok = 0;
            for (String a : apps) {
                if (a == null || a.equals(getPackageName())) continue;
                try {
                    if (inclure) {
                        b.addAllowedApplication(a);
                    } else {
                        b.addDisallowedApplication(a);
                    }
                    ok++;
                } catch (android.content.pm.PackageManager.NameNotFoundException e) {
                    // application désinstallée : ignorée
                }
            }
            if (ok == 0) return false;
            detail("Tunnel par application : " + ok
                    + (inclure ? " application(s) dans le tunnel."
                    : " application(s) hors du tunnel."));
            return inclure;
        } catch (RuntimeException e) {
            Journal.avertissement("Tunnel par application ignoré : " + e.getMessage());
            return false;
        }
    }

    private void deconnecter() {
        arret = true;
        aEteConnecte = false;
        essaisReconnexion = 0;
        configAffichee = "";
        new Thread(() -> {
            Thread t;
            synchronized (verrou) {
                t = fil;
            }
            if (t != null) {
                t.interrupt();
            }
            nettoyer();
            etat(EtatVpn.DECONNECTE, "");
            notifierInfo(R.string.notif_deconnecte, "");
            arretService();
        }, "yiwalo-arret").start();
    }

    @SuppressWarnings("deprecation")
    private void arretService() {
        stopForeground(true);
        stopSelf();
    }

    private volatile String indice = "";

    private static String conseilPour(String ligne) {
        if (ligne.contains("REALITY: received real certificate")
                || ligne.contains("REALITY: processed invalid connection")) {
            return "Le serveur ne semble pas reconnaître cette configuration Reality. "
                    + "Vérifiez la clé publique, le Short ID et le SNI, "
                    + "ou demandez un nouveau lien (il est peut-être expiré).";
        }
        if (ligne.contains("x509: certificate is valid for")) {
            return "Le certificat du serveur ne correspond pas au nom TLS. "
                    + "Corrigez le champ SNI avec le nom valide indiqué par votre fournisseur.";
        }
        if (ligne.contains("handshake failure")) {
            return "Le serveur a refusé la connexion sécurisée. "
                    + "Vérifiez le SNI et le type de sécurité, ou demandez un nouveau lien.";
        }
        if (ligne.contains("vless without TLS")) {
            return "Cette configuration n'est pas chiffrée et utilise une adresse IP : "
                    + "le moteur la refuse. Demandez à votre fournisseur un lien avec "
                    + "un nom de domaine ou avec TLS / Reality.";
        }
        if (ligne.contains("i/o timeout")) {
            return "Le serveur ne répond pas dans le délai prévu. "
                    + "Vérifiez le port et votre connexion internet.";
        }
        if (ligne.contains("connection refused")) {
            return "Le serveur refuse la connexion. Vérifiez l'adresse et le port.";
        }
        return null;
    }

    private final java.util.LinkedList<String> diagnostic = new java.util.LinkedList<>();

    private void garderDiagnostic(String corps) {
        synchronized (diagnostic) {
            diagnostic.remove(corps);
            diagnostic.addLast(corps);
            while (diagnostic.size() > 8) {
                diagnostic.removeFirst();
            }
        }
    }


    private static volatile boolean aEteConnecte = false;
    private static volatile int essaisReconnexion = 0;
    private static volatile int echecsVerification = 0;

    private void planifierReconnexion() {
        if (arret || !aEteConnecte) {
            return;
        }
        if (!getSharedPreferences("yiwalo_reglages", MODE_PRIVATE)
                .getBoolean("reconnexion_auto", true)) {
            return;
        }
        final int[] delais = {3, 8, 20, 30, 45, 60, 60, 60};
        if (essaisReconnexion >= delais.length) {
            detail("Reconnexion automatique abandonnée après "
                    + delais.length + " essais.");
            aEteConnecte = false;
            essaisReconnexion = 0;
            return;
        }
        final int d = delais[essaisReconnexion++];
        detail("Reconnexion automatique dans " + d + " s (essai "
                + essaisReconnexion + "/" + delais.length + ").");
        final android.content.Context app = getApplicationContext();
        new android.os.Handler(android.os.Looper.getMainLooper()).postDelayed(() -> {
            if (!aEteConnecte) {
                return;
            }
            try {
                app.startForegroundService(new Intent(app, YiwaloVpnService.class)
                        .setAction(ACTION_CONNECTER));
            } catch (RuntimeException e) {
                detail("Reconnexion automatique impossible : " + e.getMessage());
            }
        }, d * 1000L);
    }

    private void echec(String raisonBrute) {
        marquerEchecAdresse();
        String raison = indice.isEmpty()
                ? raisonBrute : raisonBrute + " Conseil : " + indice;
        synchronized (diagnostic) {
            diagnostic.clear();
        }
        Journal.erreur(raison);
        nettoyer();
        etat(EtatVpn.ERREUR, raison);
        notifierInfo(R.string.notif_erreur, raison);
        arretService();
        planifierReconnexion();
    }

    // ------------------------------------------------------------------
    // Séquence de connexion
    // ------------------------------------------------------------------

    private volatile boolean definitif = false;
    private volatile boolean reseauChange = false;
    private volatile boolean reconnexionRapide = false;
    private volatile long debutConnecte = 0;
    private static final java.util.Set<String> CONFIGS_VALIDEES =
            java.util.Collections.newSetFromMap(new java.util.concurrent.ConcurrentHashMap<String, Boolean>());
    private static volatile String muxExclu = "";
    private static final java.util.Set<String> MUX_OK =
            java.util.Collections.newSetFromMap(new java.util.concurrent.ConcurrentHashMap<String, Boolean>());
    private static volatile String idCourant = "";
    private volatile boolean muxUtilise = false;
    private static final int NB_VARIANTES = 4;
    private static final java.util.concurrent.ConcurrentHashMap<String, Integer> VARIANTES =
            new java.util.concurrent.ConcurrentHashMap<>();
    private static final java.util.Set<String> ADAPTATION_FINIE =
            java.util.Collections.newSetFromMap(new java.util.concurrent.ConcurrentHashMap<String, Boolean>());
    private volatile int nbAvertissementsMoteur = 0;
    private static final java.util.concurrent.ConcurrentHashMap<String, String> CACHE_IP =
            new java.util.concurrent.ConcurrentHashMap<>();

    private boolean connexionUnique() {
        final long t0 = SystemClock.elapsedRealtime();
        definitif = false;
        muxUtilise = false;
        nbAvertissementsMoteur = 0;
        try {
            synchronized (diagnostic) {
                diagnostic.clear();
            }
            indice = "";
            etat(EtatVpn.PREPARATION, "Vérification de la configuration");
            Configuration c = new ConfigStore(this).active();
            if (c == null) {
                definitif = true;
                throw new ErreurVpn("Aucune configuration sélectionnée.");
            }
        expireLeActif = c.expireLe;
        String refusAcces = PartageConfig.verifierAcces(this, c);
        if (refusAcces != null) {
            definitif = true;
            throw new ErreurVpn(refusAcces);
        }
        if (c.type == TypeConnexion.SSH) {
            demarrerSsh(c);
        }
        if (c.type == TypeConnexion.HYSTERIA2 || c.type == TypeConnexion.TUIC) {
            demarrerQuic(c);
        }
        if (c.type == TypeConnexion.SLOWDNS) {
            demarrerSlowDns(c);
        }
            String sniLien = "";
            String hoteLien = "";
            try {
                EditeurLien.Champs champs = EditeurLien.lire(c);
                sniLien = champs.sni;
                hoteLien = champs.hostEntete;
            } catch (ErreurImport ignore) {
                // type non modifiable : pas de terme supplémentaire à masquer
            }
            Journal.definirTermes(c.serveur, c.sniManuel, sniLien, hoteLien);
            // messages de connexion : affichés quand tu appuies sur connecter, pas lors des reprises
            if (!aEteConnecte && !c.nom.equals(configAffichee)) {
                configAffichee = c.nom;
                Journal.info("Configuration : " + c.nom + " (" + c.type.libelle + ")");
            }

            final String cleConfig = c.id + "|" + c.lienOriginal + "|" + c.sniManuel + "|" + c.pinCert;
            final boolean dejaValide = CONFIGS_VALIDEES.contains(cleConfig);
            String adresse = resoudre(c.serveur, c.port);
            derniereAdresse = adresse;
            // test du port en parallèle : il ne retarde jamais la connexion
            final long[] msPort = {-1};
            final String adressePort = adresse;
            final int portServeur = c.port;
            final Thread filPort = new Thread(() -> msPort[0] = joindre(adressePort, portServeur),
                    "yiwalo-port");
            filPort.setDaemon(true);
            filPort.start();
            GenerateurXray.Resultat r;
            idCourant = String.valueOf(c.id);
            // CORRECTIF COUPURES (v3) : le journal montre qu'après ~5 min, les NOUVELLES
            // connexions TCP vers le serveur n'aboutissent plus (« failed to connect … after
            // 8000ms ») alors que les connexions déjà ouvertes marchent : un pare-feu (serveur ou
            // opérateur) limite le nombre de connexions ouvertes. Sans mux, chaque site / chaque
            // requête d'une application ouvre une nouvelle connexion vers le serveur.
            // Avec le mux, tout passe par quelques connexions gardées ouvertes : plus de blocage.
            // Activé par défaut en Trojan ; désactivé seulement si le serveur ne le supporte pas.
            boolean muxReglage = getSharedPreferences("yiwalo_reglages", MODE_PRIVATE)
                    .getBoolean("mux", false);
            boolean muxTrojan = c.type == TypeConnexion.TROJAN && !idCourant.equals(muxExclu);
            GenerateurXray.muxActif = muxReglage || muxTrojan;
            PartageConnexion.appliquer(getApplicationContext());
            Integer varMemo = VARIANTES.get(idCourant);
            int variante = varMemo == null ? 0 : varMemo;
            GenerateurXray.variante = variante;
            {
                GenerateurXray.arreterRelais();
                // la vérification du certificat coûte une poignée de main TLS : faite une seule fois
                final String cleCert = cleConfig + "|" + adresse;
                String etatCert = CACHE_CERT.get(cleCert);
                if (etatCert == null) {
                    etatCert = GenerateurXray.empreinteServeur(c, adresse);
                    if (etatCert != null) {
                        CACHE_CERT.put(cleCert, etatCert);
                    }
                }
                if ("VALIDE".equals(etatCert)) {
                    detail("Certificat du serveur reconnu : vérification normale.");
                } else if (etatCert != null) {
                    if (GenerateurXray.demarrerRelais(c, adresse)) {
                        // relais local actif
                    } else {
                        c.pinCert = etatCert;
                        detail("Certificat du serveur non reconnu : empreinte apprise "
                                + etatCert.substring(0, 16) + "…");
                    }
                }
            }
            try {
                r = GenerateurXray.generer(c, adresse);
                if (variante == 2 && !GenerateurXray.fpApplique) {
                    // pas de TLS : l'empreinte ne change rien, on passe au réglage suivant
                    variante = 3;
                    VARIANTES.put(idCourant, 3);
                    GenerateurXray.variante = 3;
                    r = GenerateurXray.generer(c, adresse);
                }
                if (variante > 0) {
                    detail("Réglage réseau adapté au serveur : " + variante + "/"
                            + (NB_VARIANTES - 1));
                }
                muxUtilise = r.json.contains("\"mux\"");
            } catch (ErreurImport e) {
                throw new ErreurVpn(e.getMessage());
            }
            if (!dejaValide) {
                r = epinglageAuto(c, adresse, r);
            }
            GenerateurXray.partagePort = 0; // le partage ne concerne que cette connexion

            String dossier = getApplicationInfo().nativeLibraryDir;
            File xray = new File(dossier, "libxray.so");
            File lanceur = new File(dossier, "libfdexec.so");
            if (!xray.exists() || !lanceur.exists()) {
                definitif = true;
                throw new ErreurVpn("Les moteurs sont absents de l'application.");
            }

            try {
                org.json.JSONObject ss = new org.json.JSONObject(r.json)
                        .getJSONArray("outbounds").getJSONObject(0)
                        .getJSONObject("streamSettings");
                detail("Transport : " + ss.optString("network")
                        + ", sécurité : " + ss.optString("security")
                        + ", nom TLS : " + (ss.optJSONObject("tlsSettings") == null
                        ? "—" : ss.optJSONObject("tlsSettings").optString("serverName", "—")));
            } catch (org.json.JSONException ignore) {
                // résumé facultatif
            }
            fichierConfig = new File(getFilesDir(), "xray-config.json");
            // DIAG-ADRESSE
            try {
                org.json.JSONObject ob = new org.json.JSONObject(r.json)
                        .getJSONArray("outbounds").getJSONObject(0);
                org.json.JSONObject st = ob.optJSONObject("streamSettings");
                org.json.JSONObject se = ob.optJSONObject("settings");
                String ad = "?";
                if (se != null && se.optJSONArray("vnext") != null) {
                    ad = se.getJSONArray("vnext").getJSONObject(0).optString("address", "?");
                } else if (se != null && se.optJSONArray("servers") != null) {
                    ad = se.getJSONArray("servers").getJSONObject(0).optString("address", "?");
                }
                detail("DIAG adresse envoyée au moteur : "
                        + (IPV4.matcher(ad).matches() ? "IP (" + ad + ")" : "nom de domaine")
                        + " | sécurité : " + (st == null ? "-" : st.optString("security", "-"))
                        + " | épinglage : " + (st != null && st.optJSONObject("tlsSettings") != null
                        && st.getJSONObject("tlsSettings").has("pinnedPeerCertSha256") ? "oui" : "non"));
            } catch (org.json.JSONException ignore) {
                // diagnostic facultatif
            }
            ecrire(fichierConfig, r.json);

            // pas de contrôle séparé « xray -test » : le démarrage du moteur le fait déjà
            // (un refus est détecté juste après), et on gagne le temps d'un processus
            CONFIGS_VALIDEES.add(cleConfig);
            verifierArret();
            filPort.join(1500);
            if (!aEteConnecte) {
                if (msPort[0] >= 0) {
                    Journal.info("Test du port : joignable (" + msPort[0] + " ms)");
                } else {
                    Journal.avertissement("Test du port : sans réponse, le moteur donnera le résultat réel.");
                }
            }

            if (tun == null) {
                etat(EtatVpn.CONNEXION, "Création de l'interface VPN");
                Builder b = new Builder();
                b.setSession(getString(R.string.app_name));
                b.setMtu(1400);
                b.addAddress("172.19.0.1", 30);
                b.addRoute("0.0.0.0", 0);
                b.addDnsServer("1.1.1.1");
                b.addDnsServer("8.8.8.8");
                try {
                    if (!appliquerTunnelApps(b)) {
                        b.addDisallowedApplication(getPackageName());
                        for (String appExclue__ : new String[]{"com.server.auditor.ssh.client"}) {
                            try { b.addDisallowedApplication(appExclue__); } catch (Exception ignore) { }
                        }
                    }
                } catch (PackageManager.NameNotFoundException e) {
                    throw new ErreurVpn("Exclusion de l'application impossible.");
                }
                synchronized (verrou) {
                    verifierArret();
                    tun = b.establish();
                }
                if (tun == null) {
                    definitif = true;
                    throw new ErreurVpn("Android a refusé de créer l'interface VPN "
                            + "(autorisation absente ou révoquée).");
                }
                if (!aEteConnecte) {
                    Journal.info("Interface VPN créée.");
                }
            } else {
                detail("Interface VPN conservée : les applications ne voient aucune coupure.");
            }

            fichierSocket = new File(getCacheDir(), "fd.sock");
            fichierSocket.delete();
            ecoute = new LocalSocket(LocalSocket.SOCKET_STREAM);
            ecoute.bind(new LocalSocketAddress(
                    fichierSocket.getPath(), LocalSocketAddress.Namespace.FILESYSTEM));
            serveur = new LocalServerSocket(ecoute.getFileDescriptor());

            etat(EtatVpn.CONNEXION, "Démarrage du moteur");
            ProcessBuilder pb = new ProcessBuilder(Arrays.asList(
                    lanceur.getPath(), fichierSocket.getPath(), "XRAY_TUN_FD",
                    xray.getPath(), "run", "-c", fichierConfig.getPath()));
            pb.environment().put("XRAY_LOCATION_ASSET", getFilesDir().getPath());
            pb.redirectErrorStream(true);
            final Process p = pb.start();
            processus = p;
            lireSortie(p);
            if (!aEteConnecte) {
                Journal.info("Moteur lancé, transmission de l'interface VPN.");
            }
            envoyerTun();

            etat(EtatVpn.CONNEXION, "Vérification du tunnel");
            long latence = -1;
            final boolean slowLong = attenteLongue;
            attenteLongue = false;
            final int nbEssais = slowLong ? 8 : 2;
            for (int i = 0; i < nbEssais && latence < 0; i++) {
                verifierArret();
                if (!p.isAlive()) {
                    throw new ErreurVpn("Le moteur s'est arrêté pendant le démarrage (code "
                            + p.exitValue() + "). Consultez les journaux.");
                }
                Thread.sleep(i == 0 ? 120 : (slowLong ? 2500 : 700));
                latence = tester(r, SONDES[i % SONDES.length], i == 0 ? 6000 : 12000, false);
            }
            if (latence < 0 && !reseauDisponible()) {
                // pas de réseau : ce n'est pas la faute du réglage, on attend simplement son retour
                throw new ErreurVpn("Aucun réseau disponible.");
            }
            if (latence < 0 && slowLong) {
                slowEchecs++;
                throw new ErreurVpn("Slow DNS : le tunnel ne répond pas après 25 s. "
                        + "Vérifie que le compte SSH n'a pas expiré.");
            }
            if (latence >= 0) {
                if (slowLong && !resolveurUtilise.isEmpty()) {
                    getSharedPreferences("yiwalo_reglages", MODE_PRIVATE).edit()
                            .putString("slow_ok_" + idCourant, resolveurUtilise).apply();
                }
                slowEchecs = 0;
                ADAPTATION_FINIE.add(idCourant);
            } else if (!ADAPTATION_FINIE.contains(idCourant)) {
                reconnexionRapide = true;
                if (variante < NB_VARIANTES - 1) {
                    VARIANTES.put(idCourant, variante + 1);
                    throw new ErreurVpn("Le serveur ne répond pas avec le réglage " + variante
                            + " : essai d'un autre réglage réseau.");
                }
                VARIANTES.put(idCourant, 0);
                ADAPTATION_FINIE.add(idCourant);
                throw new ErreurVpn("Aucun réglage n'a donné de réponse rapide : "
                        + "retour au réglage par défaut.");
            }
            if (latence < 0) {
                // Jamais « connecté » tant que le tunnel n'a pas répondu : on reste sur
                // « CONNEXION » et on réessaie sans fin, jusqu'à ce que l'utilisateur se déconnecte.
                echecsVerification++;
                throw new ErreurVpn("Le tunnel ne répond pas.");
            }
            echecsVerification = 0;
            if (muxUtilise) {
                MUX_OK.add(idCourant);
                if (!aEteConnecte) {
                    Journal.info("Mux actif : connexions regroupées vers le serveur.");
                }
            }

            int uid = android.os.Process.myUid();
            SuiviVpn.definirBase(TrafficStats.getUidRxBytes(uid), TrafficStats.getUidTxBytes(uid));
            SuiviVpn.definirLatence(latence);
            Journal.definirLatence(latence);
            indice = "";
            IPS_ECHEC.clear();
            etat(EtatVpn.CONNECTE, "");
            final boolean premiereConnexion = !aEteConnecte;
            if (premiereConnexion) {
                vibrer();
            }
            aEteConnecte = true;
            essaisReconnexion = 0;
            debutConnecte = SystemClock.elapsedRealtime();
            getSystemService(NotificationManager.class)
                    .notify(ID_PRINCIPALE, notification(R.string.notif_connecte, true));
            if (premiereConnexion) {
                Journal.info("Connexion établie (" + (SystemClock.elapsedRealtime() - t0) + " ms)");
                Journal.info("Connecté");
            }

            surveiller(p, r);
            return false;
        } catch (InterruptedException e) {
            // Arrêt demandé par l'utilisateur : le nettoyage est fait par deconnecter().
            return false;
        } catch (ErreurVpn | IOException | RuntimeException e) {
            if (arret) {
                return false;
            }
            String raison = e.getMessage() == null ? e.toString() : e.getMessage();
            if (muxUtilise && !definitif && !idCourant.isEmpty()
                    && !MUX_OK.contains(idCourant)) {
                // le mux n'a jamais marché avec ce serveur : on s'en passe (une simple coupure
                // réseau après un succès ne doit pas le désactiver)
                muxExclu = idCourant;
                detail("Mux désactivé pour cette configuration après un échec : "
                        + "nouvel essai sans mux.");
            }
            if (definitif) {
                aEteConnecte = false;
                essaisReconnexion = 0;
                echec(raison);
                return false;
            }
            reessayer(raison);
            return true;
        }
    }

    /** Relance la connexion tant que l'utilisateur ne demande pas la deconnexion. */
    private void connexion() {
        int essai = 0;
        prendreVerrouCpu();
        try {
            while (!arret) {
                boolean relancer = connexionUnique();
                if (!relancer || arret) {
                    break;
                }
                if (debutConnecte > 0
                        && SystemClock.elapsedRealtime() - debutConnecte > 60000L) {
                    essai = 0;
                }
                debutConnecte = 0;
                essai++;
                long pause = reconnexionRapide ? 500L : Math.min(800L + essai * 700L, 5000L);
                reconnexionRapide = false;
                Thread.sleep(pause);
            }
        } catch (InterruptedException e) {
            // Arrêt demandé par l'utilisateur
        } finally {
            libererVerrouCpu();
            synchronized (verrou) {
                if (fil == Thread.currentThread()) {
                    fil = null;
                }
            }
        }
    }

    private android.os.PowerManager.WakeLock verrouCpu;
    private android.net.wifi.WifiManager.WifiLock verrouWifi;

    private void prendreVerrouCpu() {
        try {
            if (verrouCpu == null) {
                android.os.PowerManager pm = (android.os.PowerManager) getSystemService(POWER_SERVICE);
                verrouCpu = pm.newWakeLock(android.os.PowerManager.PARTIAL_WAKE_LOCK, "yiwalo:tunnel");
                verrouCpu.setReferenceCounted(false);
            }
            if (!verrouCpu.isHeld()) {
                verrouCpu.acquire();
            }
        } catch (RuntimeException ignore) {
            // verrou indisponible : la connexion continue sans lui
        }
        try {
            if (verrouWifi == null) {
                android.net.wifi.WifiManager wm = (android.net.wifi.WifiManager)
                        getApplicationContext().getSystemService(WIFI_SERVICE);
                if (wm != null) {
                    verrouWifi = wm.createWifiLock(
                            android.os.Build.VERSION.SDK_INT >= 29
                                    ? android.net.wifi.WifiManager.WIFI_MODE_FULL_LOW_LATENCY
                                    : android.net.wifi.WifiManager.WIFI_MODE_FULL_HIGH_PERF,
                            "yiwalo:wifi");
                    verrouWifi.setReferenceCounted(false);
                }
            }
            if (verrouWifi != null && !verrouWifi.isHeld()) {
                verrouWifi.acquire();
            }
        } catch (RuntimeException ignore) {
            // verrou Wi-Fi indisponible : sans conséquence
        }
    }

    private void libererVerrouCpu() {
        try {
            if (verrouCpu != null && verrouCpu.isHeld()) {
                verrouCpu.release();
            }
        } catch (RuntimeException ignore) {
            // deja libere
        }
        try {
            if (verrouWifi != null && verrouWifi.isHeld()) {
                verrouWifi.release();
            }
        } catch (RuntimeException ignore) {
            // deja libere
        }
    }

    private volatile long debutTentative = 0;
    private static volatile long derniereRelance = 0;
    private static final java.util.concurrent.ConcurrentHashMap<String, String> CACHE_CERT =
            new java.util.concurrent.ConcurrentHashMap<>();
    private volatile long dernierMotifLe = 0;
    private volatile String causeSonde = "";
    private volatile String configAffichee = "";
    private volatile String dernierMotif = "";

    /**
     * Nouvelle tentative : la raison réelle de la coupure est toujours écrite dans le journal
     * (une seule fois si elle se répète à moins de 10 s d'intervalle), puis le moteur est relancé
     * sans bruit : l'interface VPN reste ouverte.
     */
    private void reessayer(String raison) {
        marquerEchecAdresse();
        synchronized (diagnostic) {
            diagnostic.clear();
        }
        long maintenant = SystemClock.elapsedRealtime();
        if (!estProblemeReseau(raison)
                && (!raison.equals(dernierMotif) || maintenant - dernierMotifLe > 10000L)) {
            dernierMotif = raison;
            dernierMotifLe = maintenant;
            Journal.avertissement((aEteConnecte ? "Connexion perdue : " : "") + raison
                    + (indice.isEmpty() ? "" : " Conseil : " + indice) + " Reconnexion…");
        }
        nettoyer(aEteConnecte);
        etat(EtatVpn.CONNEXION, "Nouvelle tentative de connexion…");
    }

    /**
     * Pendant les coupures (réseau absent, moteur en cours de relance), la surveillance du tunnel
     * ne tourne pas : ce fil continue d'écrire « Ping timeout » toutes les 5 s dans le journal.
     */
    private void demarrerPulsation(final Thread cible) {
        Thread t = new Thread(() -> {
            try {
                while (!arret && fil == cible) {
                    Thread.sleep(5000);
                    if (arret || fil != cible) {
                        break;
                    }
                    boolean assezLong = aEteConnecte
                            || SystemClock.elapsedRealtime() - debutTentative > 8000L;
                    if (assezLong && SuiviVpn.etat() != EtatVpn.CONNECTE) {
                        Journal.pingTimeout();
                    }
                }
            } catch (InterruptedException ignore) {
                // arrêt demandé
            }
        }, "yiwalo-pulsation");
        t.setDaemon(true);
        t.start();
    }

    /** Problème de réseau ou de réponse : le journal montre « Ping timeout », pas de message. */
    private static boolean estProblemeReseau(String raison) {
        String m = raison.toLowerCase(java.util.Locale.ROOT);
        if (m.startsWith("slow dns")) {
            return false;
        }
        return m.contains("réseau") || m.contains("ne répond") || m.contains("résoudre")
                || m.contains("relance silencieuse") || m.contains("aucun réglage")
                || m.contains("autre réglage");
    }

    private boolean reseauDisponible() {
        try {
            android.net.ConnectivityManager cm =
                    getSystemService(android.net.ConnectivityManager.class);
            if (cm == null) {
                return true;
            }
            for (android.net.Network n : cm.getAllNetworks()) {
                android.net.NetworkCapabilities nc = cm.getNetworkCapabilities(n);
                if (nc != null && !nc.hasTransport(android.net.NetworkCapabilities.TRANSPORT_VPN)
                        && nc.hasCapability(
                                android.net.NetworkCapabilities.NET_CAPABILITY_INTERNET)) {
                    return true;
                }
            }
            return false;
        } catch (RuntimeException e) {
            return true;
        }
    }

    private volatile long expireLeActif = 0;

    private static final int SEUIL_ECHECS = 8;
    /** Un tunnel n'est coupé que s'il reste sans réponse au moins ce délai. */
    private static final long DELAI_MIN_ECHEC_MS = 35000L;
    private static final String[] SONDES = {"connectivitycheck.gstatic.com", "cp.cloudflare.com"};

    private android.net.ConnectivityManager.NetworkCallback rappelReseau;
    private volatile android.net.Network reseauActuel;
    private volatile boolean reseauPerdu;

    private void surveillerReseau() {
        try {
            final android.net.ConnectivityManager cm =
                    getSystemService(android.net.ConnectivityManager.class);
            if (cm == null) {
                return;
            }
            reseauActuel = null;
            reseauPerdu = false;
            rappelReseau = new android.net.ConnectivityManager.NetworkCallback() {
                @Override
                public void onAvailable(android.net.Network n) {
                    android.net.Network avant = reseauActuel;
                    reseauActuel = n;
                    if (reseauPerdu || (avant != null && !avant.equals(n))) {
                        reseauChange = true;
                    }
                    reseauPerdu = false;
                }

                @Override
                public void onLost(android.net.Network n) {
                    if (n.equals(reseauActuel)) {
                        reseauActuel = null;
                        reseauPerdu = true;
                    }
                }
            };
            cm.registerDefaultNetworkCallback(rappelReseau);
        } catch (RuntimeException e) {
            rappelReseau = null;
            detail("Surveillance du réseau indisponible : " + e.getMessage());
        }
    }

    private void arreterSurveillanceReseau() {
        try {
            android.net.ConnectivityManager cm =
                    getSystemService(android.net.ConnectivityManager.class);
            if (cm != null && rappelReseau != null) {
                cm.unregisterNetworkCallback(rappelReseau);
            }
        } catch (RuntimeException ignore) {
            // déjà retiré
        }
        rappelReseau = null;
    }

    /**
     * Surveille le tunnel : un ping toutes les 5 s, écrit dans le journal.
     *
     * CORRECTIF COUPURES (v2) : le ping passe par UNE connexion gardée ouverte dans le tunnel
     * (HTTP keep-alive). Avant, chaque ping ouvrait une nouvelle connexion Trojan, donc une
     * nouvelle poignée de main TLS vers le serveur toutes les 5 s, en plus de celles des
     * applications. Maintenant le ping toutes les 5 s ne coûte plus aucune connexion neuve.
     * Une connexion neuve n'est testée que toutes les 30 s (ou si la connexion gardée tombe),
     * pour détecter le cas « le serveur refuse les nouvelles connexions ».
     * Chaque « Ping timeout » affiche maintenant sa vraie cause dans le journal.
     */
    private void surveiller(Process p, GenerateurXray.Resultat r)
            throws InterruptedException, ErreurVpn {
        final int uid = android.os.Process.myUid();
        // Slow DNS (dnstt) : tunnel naturellement lent, on attend plus longtemps chaque réponse.
        final boolean slowMode = procDnstt != null;
        final long intervalle = slowMode ? 10000L : 5000L;
        final int delaiSonde = slowMode ? 40000 : 20000;
        final int echecsAvantRelance = slowMode ? 4 : 5;
        final long patience = slowMode ? 90000L : 90000L;
        final long patienceChangement = slowMode ? 60000L : 45000L;
        reseauChange = false;
        surveillerReseau();
        long maintenant = SystemClock.elapsedRealtime();
        long prochain = maintenant + 1000;
        long dernierOk = maintenant;
        long changementLe = 0;
        long rxPrecedent = TrafficStats.getUidRxBytes(uid);
        int echecs = 0;
        int cycleNeuve = 0;
        int neuvesEchecs = 0;
        fermerSonde();
        try {
            while (!arret) {
                if (expireLeActif > 0 && System.currentTimeMillis() >= expireLeActif) {
                    aEteConnecte = false;
                    essaisReconnexion = 0;
                    definitif = true;
                    throw new ErreurVpn("Configuration expirée le "
                            + PartageConfig.formater(expireLeActif) + ". Connexion coupée.");
                }
                if (android.os.SystemClock.elapsedRealtime() - controlePartage > 4000) {
                    controlePartage = android.os.SystemClock.elapsedRealtime();
                    android.content.Context ca = getApplicationContext();
                    if (PartageConnexion.actif(ca) && !PartageConnexion.pointAccesActif(ca)) {
                        PartageConnexion.definirActif(ca, false);
                        detail("Point d’accès Wi-Fi éteint : partage de connexion désactivé.");
                    }
                }
                if (p.waitFor(1, TimeUnit.SECONDS)) {
                    if (arret) {
                        return;
                    }
                    int sortie = p.exitValue();
                    throw new ErreurVpn("Le moteur s'est arrêté de façon inattendue (code "
                            + sortie + (sortie == 137 || sortie == 9
                            ? ") : processus tué par Android (économie d'énergie)."
                            : ")."));
                }
                if (procDnstt != null && procSsh != null
                        && (!procDnstt.isAlive() || !procSsh.isAlive())) {
                    slowEchecs++;
                    throw new ErreurVpn("Slow DNS : "
                            + (!procDnstt.isAlive() ? "dnstt" : "le client SSH")
                            + " s'est arrêté. Reconnexion automatique.");
                }
                if (reseauChange) {
                    // réseau revenu ou changé : l'ancienne connexion du ping est morte
                    reseauChange = false;
                    fermerSonde();
                    changementLe = SystemClock.elapsedRealtime();
                    prochain = changementLe + 1500;
                }
                maintenant = SystemClock.elapsedRealtime();
                if (maintenant < prochain) {
                    continue;
                }
                final long debutSonde = maintenant;
                // (le test « connexion neuve » toutes les 30 s est retiré : il passait par
                // cp.cloudflare.com et donnait de fausses alertes alors que le tunnel marchait.
                // Si la connexion gardée tombe, pingPersistant en rouvre une de toute façon.)
                long l = pingPersistant(r, delaiSonde);
                if (arret) {
                    return;
                }
                maintenant = SystemClock.elapsedRealtime();
                long rx = TrafficStats.getUidRxBytes(uid);
                boolean trafic = rxPrecedent >= 0 && rx >= 0 && rx - rxPrecedent > 20000;
                rxPrecedent = rx;
                prochain = Math.max(debutSonde + intervalle, maintenant + 1000);
                if (l >= 0) {
                    echecs = 0;
                    dernierOk = maintenant;
                    SuiviVpn.definirLatence(l);
                    Journal.definirLatence(l);
                    Journal.ping(l);
                    // test d'une connexion NEUVE (comme les applications) toutes les 3 sondes
                    cycleNeuve++;
                    if (!slowMode && cycleNeuve % 3 == 0) {
                        long f = tester(r, SONDES[0], 15000);
                        if (f < 0 && !arret && SONDES.length > 1) {
                            f = tester(r, SONDES[1], 15000);
                        }
                        if (arret) {
                            return;
                        }
                        if (f < 0) {
                            neuvesEchecs++;
                            if (neuvesEchecs >= 2) {
                                Journal.pingTimeout();
                            detail("Connexion neuve sans reponse : " + causeSonde);
                            }
                            if (neuvesEchecs >= 2 && reseauDisponible()
                                    && maintenant - derniereRelance > 90000L) {
                                derniereRelance = SystemClock.elapsedRealtime();
                                reconnexionRapide = true;
                                throw new ErreurVpn("Les nouvelles connexions ne passent plus : "
                                        + "relance silencieuse du moteur.");
                            }
                        } else {
                            neuvesEchecs = Math.max(0, neuvesEchecs - 1);
                        }
                    }
                    continue;
                }
                echecs++;
                if (echecs >= 1) {
                    Journal.pingTimeout();
                    detail("Ping sans reponse : " + causeSonde);
                }
                if (trafic && echecs < echecsAvantRelance + 2) {
                    // ping perdu mais des données circulent : le tunnel travaille sans doute
                    continue;
                }
                long depuis = maintenant - Math.max(dernierOk, changementLe);
                long limite = changementLe > dernierOk ? patienceChangement : patience;
                if (echecs >= echecsAvantRelance && depuis >= limite && reseauDisponible()
                        && maintenant - derniereRelance > 120000L) {
                    derniereRelance = maintenant;
                    reconnexionRapide = true;
                    detail("Tunnel bloque : relance automatique du moteur...");
                    throw new ErreurVpn("Le tunnel ne répond plus : relance silencieuse du moteur.");
                }
            }
        } finally {
            fermerSonde();
            arreterSurveillanceReseau();
        }
    }

    // ------------------------------------------------------------------
    // Ping sur une connexion gardée ouverte (aucune poignée de main TLS en plus)
    // ------------------------------------------------------------------

    private Socket sondeSocket;
    private InputStream sondeIn;
    private OutputStream sondeOut;
    private String sondeHote = "";

    private void fermerSonde() {
        Socket s = sondeSocket;
        sondeSocket = null;
        sondeIn = null;
        sondeOut = null;
        if (s != null) {
            try {
                s.close();
            } catch (IOException ignore) {
                // déjà fermée
            }
        }
    }

    /** Ouvre la connexion du ping : SOCKS5 local du moteur -> serveur -> hôte de test, port 80. */
    private void ouvrirSonde(GenerateurXray.Resultat r, String hote, int delaiMs)
            throws IOException {
        fermerSonde();
        Socket s = new Socket();
        try {
            s.connect(new InetSocketAddress("127.0.0.1", r.portTest), 3000);
            s.setSoTimeout(delaiMs);
            s.setTcpNoDelay(true);
            OutputStream out = s.getOutputStream();
            InputStream in = s.getInputStream();
            out.write(new byte[]{5, 1, 2});
            out.flush();
            byte[] rep = lire(in, 2);
            if (rep[0] != 5 || rep[1] != 2) {
                throw new IOException("négociation avec le moteur refusée");
            }
            byte[] u = r.utilisateurTest.getBytes(StandardCharsets.UTF_8);
            byte[] mdp = r.motDePasseTest.getBytes(StandardCharsets.UTF_8);
            ByteArrayOutputStream auth = new ByteArrayOutputStream();
            auth.write(1);
            auth.write(u.length);
            auth.write(u);
            auth.write(mdp.length);
            auth.write(mdp);
            out.write(auth.toByteArray());
            out.flush();
            rep = lire(in, 2);
            if (rep[1] != 0) {
                throw new IOException("authentification avec le moteur refusée");
            }
            byte[] h = hote.getBytes(StandardCharsets.US_ASCII);
            ByteArrayOutputStream conn = new ByteArrayOutputStream();
            conn.write(new byte[]{5, 1, 0, 3});
            conn.write(h.length);
            conn.write(h);
            conn.write(0);
            conn.write(80);
            out.write(conn.toByteArray());
            out.flush();
            rep = lire(in, 4);
            if (rep[1] != 0) {
                throw new IOException("le moteur n'a pas pu joindre le serveur (code SOCKS "
                        + rep[1] + ")");
            }
            int type = rep[3];
            int reste = type == 1 ? 4 : type == 4 ? 16 : in.read();
            lire(in, reste + 2);
            sondeSocket = s;
            sondeIn = in;
            sondeOut = out;
            sondeHote = hote;
        } catch (IOException e) {
            try {
                s.close();
            } catch (IOException ignore) {
                // rien
            }
            throw e;
        }
    }

    private static String lireLigne(InputStream in, int max) throws IOException {
        StringBuilder sb = new StringBuilder();
        int c;
        while ((c = in.read()) >= 0 && c != '\n') {
            if (sb.length() < max) {
                sb.append((char) c);
            }
        }
        if (c < 0 && sb.length() == 0) {
            throw new IOException("connexion fermée");
        }
        return sb.toString().trim();
    }

    /** Une requête HTTP sur la connexion gardée ; renvoie le temps aller-retour ou -1. */
    private long requeteSonde(int delaiMs) throws IOException {
        sondeSocket.setSoTimeout(delaiMs);
        long t = SystemClock.elapsedRealtime();
        sondeOut.write(("GET /generate_204 HTTP/1.1\r\nHost: " + sondeHote
                + "\r\nConnection: keep-alive\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
        sondeOut.flush();
        String statut = lireLigne(sondeIn, 200);
        long ms = SystemClock.elapsedRealtime() - t;
        int longueur = 0;
        boolean fermer = false;
        String ligne;
        int garde = 0;
        while (!(ligne = lireLigne(sondeIn, 400)).isEmpty() && ++garde < 60) {
            String b = ligne.toLowerCase(java.util.Locale.ROOT);
            if (b.startsWith("content-length:")) {
                try {
                    longueur = Integer.parseInt(b.substring(15).trim());
                } catch (NumberFormatException ignore) {
                    fermer = true;
                }
            } else if (b.startsWith("connection:") && b.contains("close")) {
                fermer = true;
            } else if (b.startsWith("transfer-encoding:")) {
                fermer = true;
            }
        }
        if (longueur > 0 && longueur <= 65536) {
            lire(sondeIn, longueur);
        } else if (longueur > 65536) {
            fermer = true;
        }
        if (!statut.startsWith("HTTP/") || !(statut.contains(" 204") || statut.contains(" 200"))) {
            fermerSonde();
            throw new IOException("réponse inattendue « " + statut + " »");
        }
        if (fermer) {
            fermerSonde();
        }
        return ms;
    }

    /**
     * Ping par la connexion gardée. Si elle a été fermée entre-temps (normal de temps en
     * temps), on en rouvre une seule fois avant de conclure à un échec.
     */
    private long pingPersistant(GenerateurXray.Resultat r, int delaiMs) {
        causeSonde = "";
        boolean reutilisee = sondeSocket != null;
        for (int essai = 0; essai < 2; essai++) {
            try {
                if (sondeSocket == null) {
                    reutilisee = false;
                    ouvrirSonde(r, SONDES[essai % SONDES.length], delaiMs);
                }
                return requeteSonde(delaiMs);
            } catch (java.net.SocketTimeoutException e) {
                fermerSonde();
                if (reutilisee && essai == 0) {
                    continue;
                }
                causeSonde = reutilisee
                        ? "pas de réponse du serveur en " + (delaiMs / 1000) + " s"
                        : "ouverture d'une connexion dans le tunnel trop lente";
                return -1;
            } catch (IOException e) {
                fermerSonde();
                causeSonde = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
                if (!reutilisee) {
                    return -1;
                }
                // la connexion gardée était périmée : un nouvel essai sur une connexion neuve
            }
        }
        return -1;
    }


    // ------------------------------------------------------------------
    // Certificat TLS : epinglage automatique quand le nom ne correspond pas
    // ------------------------------------------------------------------

    private GenerateurXray.Resultat epinglageAuto(Configuration c, String adresse,
                                                  GenerateurXray.Resultat r) throws ErreurVpn {
        try {
            org.json.JSONObject ss = new org.json.JSONObject(r.json)
                    .getJSONArray("outbounds").getJSONObject(0)
                    .getJSONObject("streamSettings");
            if (!"tls".equals(ss.optString("security"))) {
                return r;
            }
            org.json.JSONObject tls = ss.optJSONObject("tlsSettings");
            if (tls == null || tls.has("pinnedPeerCertSha256")) {
                return r;
            }
            String nom = tls.optString("serverName", "");
            if (nom.isEmpty()) {
                nom = c.serveur;
            }
            boolean nomEstIp = nom.matches("^[0-9.]+$") || nom.contains(":");
            if (!nomEstIp && certificatConforme(adresse, c.port, nom)) {
                return r;
            }
            String empreinte = lireEmpreinteServeur(adresse, c.port, nom);
            if (empreinte == null) {
                return r;
            }
            Journal.avertissement("Le certificat du serveur ne correspond pas au nom TLS « "
                    + nom + " ». Empreinte enregistrée pour cette configuration (SHA-256 : "
                    + empreinte.substring(0, 16) + "…). Tout autre certificat sera refusé.");
            c.pinCert = empreinte;
            new ConfigStore(this).remplacer(c);
            try {
                return GenerateurXray.generer(c, adresse);
            } catch (ErreurImport e) {
                throw new ErreurVpn(e.getMessage());
            }
        } catch (org.json.JSONException e) {
            return r;
        }
    }

    // true si la poignee de main TLS normale reussit, ou si le reseau empeche de conclure
    private boolean certificatConforme(String adresse, int port, String nom) {
        try (Socket brut = new Socket()) {
            brut.connect(new InetSocketAddress(adresse, port), 4000);
            brut.setSoTimeout(4000);
            javax.net.ssl.SSLSocket ss = (javax.net.ssl.SSLSocket)
                    ((javax.net.ssl.SSLSocketFactory) javax.net.ssl.SSLSocketFactory.getDefault())
                            .createSocket(brut, nom, port, true);
            javax.net.ssl.SSLParameters pr = ss.getSSLParameters();
            pr.setEndpointIdentificationAlgorithm("HTTPS");
            try {
                pr.setServerNames(java.util.Collections.singletonList(
                        new javax.net.ssl.SNIHostName(nom)));
            } catch (IllegalArgumentException ignore) {
                // nom non valide comme nom d'hote (adresse IP) : pas de SNI
            }
            ss.setSSLParameters(pr);
            ss.startHandshake();
            return true;
        } catch (IOException e) {
            for (Throwable t = e; t != null; t = t.getCause()) {
                if (t instanceof java.security.cert.CertificateException) {
                    return false;
                }
            }
            return true;
        } catch (RuntimeException e) {
            return true;
        }
    }

    private String lireEmpreinteServeur(String adresse, int port, String nom) {
        try {
            javax.net.ssl.SSLContext sc = javax.net.ssl.SSLContext.getInstance("TLS");
            sc.init(null, new javax.net.ssl.TrustManager[]{new javax.net.ssl.X509TrustManager() {
                public void checkClientTrusted(java.security.cert.X509Certificate[] x, String a) { }
                public void checkServerTrusted(java.security.cert.X509Certificate[] x, String a) { }
                public java.security.cert.X509Certificate[] getAcceptedIssuers() {
                    return new java.security.cert.X509Certificate[0];
                }
            }}, null);
            try (Socket brut = new Socket()) {
                brut.connect(new InetSocketAddress(adresse, port), 4000);
                brut.setSoTimeout(4000);
                javax.net.ssl.SSLSocket ss = (javax.net.ssl.SSLSocket)
                        sc.getSocketFactory().createSocket(brut, nom, port, true);
                javax.net.ssl.SSLParameters pr = ss.getSSLParameters();
                try {
                    pr.setServerNames(java.util.Collections.singletonList(
                            new javax.net.ssl.SNIHostName(nom)));
                } catch (IllegalArgumentException ignore) {
                    // pas de SNI
                }
                ss.setSSLParameters(pr);
                ss.startHandshake();
                byte[] d = java.security.MessageDigest.getInstance("SHA-256").digest(
                        ss.getSession().getPeerCertificates()[0].getEncoded());
                StringBuilder sb = new StringBuilder();
                for (byte b : d) {
                    sb.append(String.format(java.util.Locale.ROOT, "%02x", b));
                }
                return sb.toString();
            }
        } catch (Exception e) {
            detail("Lecture du certificat impossible : " + e.getMessage());
            return null;
        }
    }

    private long joindre(String adresse, int port) {
        long debut = SystemClock.elapsedRealtime();
        try (Socket s = new Socket()) {
            s.connect(new InetSocketAddress(adresse, port), 1500);
            return SystemClock.elapsedRealtime() - debut;
        } catch (IOException e) {
            return -1;
        }
    }

    private void verifierArret() throws InterruptedException {
        if (arret) {
            throw new InterruptedException("arrêt demandé");
        }
    }

    private void envoyerTun() throws ErreurVpn, IOException {
        final LocalServerSocket s = serveur;
        final ParcelFileDescriptor t = tun;
        if (s == null || t == null) {
            throw new ErreurVpn("Connexion annulée.");
        }
        Thread garde = new Thread(() -> {
            try {
                Thread.sleep(10000);
            } catch (InterruptedException e) {
                return;
            }
            try {
                s.close();
            } catch (IOException ignore) {
                // fermeture de la socket : rien à faire
            }
        }, "yiwalo-garde");
        garde.setDaemon(true);
        garde.start();

        LocalSocket client;
        try {
            client = s.accept();
        } catch (IOException e) {
            if (arret) {
                throw new ErreurVpn("Connexion annulée.");
            }
            throw new ErreurVpn("Le moteur n'a pas reçu l'interface VPN dans le délai prévu. "
                    + "Consultez les journaux.");
        } finally {
            garde.interrupt();
        }
        try {
            client.setFileDescriptorsForSend(new FileDescriptor[]{t.getFileDescriptor()});
            OutputStream sortie = client.getOutputStream();
            sortie.write(0);
            sortie.flush();
        } finally {
            client.close();
        }
    }

    // ------------------------------------------------------------------
    // Test réel du tunnel (SOCKS5 local authentifié -> serveur -> internet)
    // ------------------------------------------------------------------

    private long tester(GenerateurXray.Resultat r) {
        return tester(r, SONDES[0]);
    }

    private long tester(GenerateurXray.Resultat r, String hote) {
        return tester(r, hote, 20000);
    }

    private long tester(GenerateurXray.Resultat r, String hote, int delaiLectureMs) {
        return tester(r, hote, delaiLectureMs, true);
    }

    /** chaud=false : s'arrête à la 1re réponse (connexion rapide) ; true : mesure le vrai ping. */
    private long tester(GenerateurXray.Resultat r, String hote, int delaiLectureMs,
                        final boolean chaud) {
        causeSonde = "";
        portTest = r.portTest;
        utilisateurTest = r.utilisateurTest;
        motDePasseTest = r.motDePasseTest;
        long debut = SystemClock.elapsedRealtime();
        final String[] etape = {"connexion locale au moteur"};
        try (Socket s = new Socket()) {
            s.connect(new InetSocketAddress("127.0.0.1", r.portTest), 3000);
            s.setSoTimeout(delaiLectureMs);
            OutputStream out = s.getOutputStream();
            InputStream in = s.getInputStream();

            etape[0] = "échange avec le moteur";
            out.write(new byte[]{5, 1, 2});
            out.flush();
            byte[] rep = lire(in, 2);
            if (rep[0] != 5 || rep[1] != 2) {
                causeSonde = "négociation avec le moteur refusée";
                return -1;
            }

            byte[] u = r.utilisateurTest.getBytes(StandardCharsets.UTF_8);
            byte[] mdp = r.motDePasseTest.getBytes(StandardCharsets.UTF_8);
            ByteArrayOutputStream auth = new ByteArrayOutputStream();
            auth.write(1);
            auth.write(u.length);
            auth.write(u);
            auth.write(mdp.length);
            auth.write(mdp);
            out.write(auth.toByteArray());
            out.flush();
            rep = lire(in, 2);
            if (rep[1] != 0) {
                causeSonde = "authentification avec le moteur refusée";
                return -1;
            }

            etape[0] = "connexion au serveur distant";
            byte[] h = hote.getBytes(StandardCharsets.US_ASCII);
            ByteArrayOutputStream conn = new ByteArrayOutputStream();
            conn.write(new byte[]{5, 1, 0, 3});
            conn.write(h.length);
            conn.write(h);
            conn.write(0);
            conn.write(80);
            out.write(conn.toByteArray());
            out.flush();
            rep = lire(in, 4);
            if (rep[1] != 0) {
                causeSonde = "le serveur n'a pas pu être joint par le moteur (code SOCKS "
                        + rep[1] + ")";
                return -1;
            }
            int type = rep[3];
            int reste = type == 1 ? 4 : type == 4 ? 16 : in.read();
            lire(in, reste + 2);

            out.write(("GET /generate_204 HTTP/1.1\r\nHost: " + hote
                    + "\r\nConnection: keep-alive\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
            out.flush();

            etape[0] = "attente de la réponse du serveur";
            StringBuilder ligne = new StringBuilder();
            int octet;
            while (ligne.length() < 100 && (octet = in.read()) >= 0 && octet != '\n') {
                ligne.append((char) octet);
            }
            String reponse = ligne.toString().trim();
            if (reponse.startsWith("HTTP/") && reponse.contains(" 204")) {
                long total = SystemClock.elapsedRealtime() - debut;
                if (!chaud) {
                    return total;
                }
                try {
                    String lh;
                    int garde = 0;
                    do {
                        StringBuilder sb = new StringBuilder();
                        int c1;
                        while (sb.length() < 200 && (c1 = in.read()) >= 0 && c1 != '\n') {
                            sb.append((char) c1);
                        }
                        lh = sb.toString().trim();
                    } while (!lh.isEmpty() && ++garde < 30);
                    long t2 = SystemClock.elapsedRealtime();
                    out.write(("GET /generate_204 HTTP/1.1\r\nHost: " + hote
                            + "\r\nConnection: close\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
                    out.flush();
                    StringBuilder l2 = new StringBuilder();
                    int c2;
                    while (l2.length() < 100 && (c2 = in.read()) >= 0 && c2 != '\n') {
                        l2.append((char) c2);
                    }
                    if (l2.toString().contains(" 204")) {
                        return SystemClock.elapsedRealtime() - t2;
                    }
                } catch (IOException ignore) {
                }
                return total;
            }
            causeSonde = "réponse inattendue « " + reponse + " »";
            return -1;
        } catch (IOException e) {
            causeSonde = etape[0] + " : " + e.getClass().getSimpleName()
                    + (e.getMessage() == null ? "" : " (" + e.getMessage() + ")");
            return -1;
        }
    }

    private static byte[] lire(InputStream in, int n) throws IOException {
        byte[] b = new byte[n];
        int lu = 0;
        while (lu < n) {
            int k = in.read(b, lu, n - lu);
            if (k < 0) {
                throw new IOException("Connexion fermée par le moteur");
            }
            lu += k;
        }
        return b;
    }

    // ------------------------------------------------------------------
    // Outils
    // ------------------------------------------------------------------

    private static final java.util.Set<String> IPS_ECHEC =
            java.util.Collections.newSetFromMap(new java.util.concurrent.ConcurrentHashMap<String, Boolean>());
    private volatile String derniereAdresse = "";

    /** L'adresse utilisée n'a pas donné de tunnel : la prochaine tentative en essaie une autre. */
    private void marquerEchecAdresse() {
        String a = derniereAdresse;
        if (a != null && !a.isEmpty()) {
            IPS_ECHEC.add(a);
        }
    }

    /**
     * Comme resoudre(hote), mais quand le nom a plusieurs adresses IPv4 : teste lesquelles
     * répondent sur le port, prend la plus rapide, et évite celles qui viennent d'échouer.
     */
    private String resoudre(String hote, int port) throws ErreurVpn {
        if (IPV4.matcher(hote).matches() || hote.contains(":")) {
            return hote;
        }
        final java.util.List<String> ips = new java.util.ArrayList<>();
        try {
            for (InetAddress a : InetAddress.getAllByName(hote)) {
                if (a instanceof Inet4Address && !ips.contains(a.getHostAddress())) {
                    ips.add(a.getHostAddress());
                }
            }
        } catch (UnknownHostException e) {
            return resoudre(hote);
        }
        if (ips.size() < 2) {
            return resoudre(hote);
        }
        final long[] delais = new long[ips.size()];
        Thread[] fils = new Thread[ips.size()];
        for (int i = 0; i < ips.size(); i++) {
            final int k = i;
            delais[k] = -1;
            fils[k] = new Thread(() -> {
                long d = System.nanoTime();
                try (Socket sk = new Socket()) {
                    sk.connect(new InetSocketAddress(ips.get(k), port), 2500);
                    delais[k] = Math.max(1, (System.nanoTime() - d) / 1000000L);
                } catch (IOException ignore) {
                    delais[k] = -1;
                }
            }, "yiwalo-ip");
            fils[k].setDaemon(true);
            fils[k].start();
        }
        for (Thread f : fils) {
            try {
                f.join(3000);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            }
        }
        String choix = null;
        long meilleur = Long.MAX_VALUE;
        String secours = null;
        long meilleurSecours = Long.MAX_VALUE;
        for (int i = 0; i < ips.size(); i++) {
            if (delais[i] < 0) {
                continue;
            }
            if (!IPS_ECHEC.contains(ips.get(i)) && delais[i] < meilleur) {
                meilleur = delais[i];
                choix = ips.get(i);
            }
            if (delais[i] < meilleurSecours) {
                meilleurSecours = delais[i];
                secours = ips.get(i);
            }
        }
        if (choix == null) {
            IPS_ECHEC.clear();
            choix = secours;
        }
        if (choix == null) {
            return resoudre(hote);
        }
        detail("Adresse du serveur résolue : " + choix + " (" + ips.size()
                + " adresses, " + meilleur + " ms).");
        CACHE_IP.put(hote, choix);
        return choix;
    }

    private String resoudre(String hote) throws ErreurVpn {
        if (IPV4.matcher(hote).matches() || hote.contains(":")) {
            return hote;
        }
        try {
            InetAddress[] toutes = InetAddress.getAllByName(hote);
            InetAddress choix = toutes[0];
            for (InetAddress a : toutes) {
                if (a instanceof Inet4Address) {
                    choix = a;
                    break;
                }
            }
            detail("Adresse du serveur résolue : " + choix.getHostAddress());
            CACHE_IP.put(hote, choix.getHostAddress());
            return choix.getHostAddress();
        } catch (UnknownHostException e) {
            String ancienne = CACHE_IP.get(hote);
            if (ancienne != null) {
                detail("Résolution impossible : dernière adresse connue utilisée.");
                return ancienne;
            }
            throw new ErreurVpn("Impossible de résoudre le nom du serveur « " + hote
                    + " ». Vérifiez votre connexion internet.");
        }
    }

    private int executer(List<String> commande, int secondes)
            throws IOException, InterruptedException, ErreurVpn {
        ProcessBuilder pb = new ProcessBuilder(commande);
        pb.environment().put("XRAY_LOCATION_ASSET", getFilesDir().getPath());
        pb.redirectErrorStream(true);
        Process p = pb.start();
        lireSortie(p);
        if (!p.waitFor(secondes, TimeUnit.SECONDS)) {
            p.destroyForcibly();
            throw new ErreurVpn("Le contrôle de la configuration a dépassé le délai.");
        }
        Thread.sleep(300);
        return p.exitValue();
    }

    private void lireSortie(Process p) {
        Thread t = new Thread(() -> {
            try (BufferedReader lecteur = new BufferedReader(
                    new InputStreamReader(p.getInputStream(), StandardCharsets.UTF_8))) {
                String ligne;
                String dernier = "";
                while ((ligne = lecteur.readLine()) != null) {
                    String conseil = conseilPour(ligne);
                    if (conseil != null && indice.isEmpty()) {
                        indice = conseil;
                    }
                    boolean connecte = SuiviVpn.etat() == EtatVpn.CONNECTE;
                    boolean erreurMoteur = ligne.contains("[Error]");
                    boolean avertissement = ligne.contains("[Warning]")
                            && !ligne.contains("deprecated") && !ligne.contains("started");
                    boolean echec = ligne.contains("failed to") || ligne.contains("REALITY")
                            || ligne.contains("connection ends");
                    if (!(erreurMoteur || avertissement || echec)) {
                        continue;
                    }
                    String corps = ligne.replaceFirst("^\\S+ \\S+ ", "")
                            .replaceFirst("\\[\\d+\\] ", "");
                    if (corps.equals(dernier)) {
                        continue;
                    }
                    dernier = corps;
                    garderDiagnostic(corps);
                    if ((erreurMoteur && ligne.contains("connection was refused"))
                            || Journal.estReseau(corps) || corps.contains("common/mux")
                            || corps.contains("app/dns") || corps.contains("closed pipe")
                            || corps.contains("read/write on closed")) {
                        continue;
                    }
                    if (nbAvertissementsMoteur < 80) {
                        nbAvertissementsMoteur++;
                        if (erreurMoteur) {
                            Journal.erreur("[moteur] " + corps);
                        } else {
                            Journal.avertissement("[moteur] " + corps);
                        }
                    }
                }
            } catch (IOException ignore) {
                // flux fermé à l'arrêt du moteur
            }
        }, "yiwalo-sortie");
        t.setDaemon(true);
        t.start();
    }

    private void ecrire(File fichier, String contenu) throws IOException {
        try (FileOutputStream sortie = new FileOutputStream(fichier)) {
            sortie.write(contenu.getBytes(StandardCharsets.UTF_8));
        }
        fichier.setReadable(false, false);
        fichier.setReadable(true, true);
        fichier.setWritable(false, false);
        fichier.setWritable(true, true);
    }

    private volatile Process procDnstt, procSsh;
    private volatile boolean attenteLongue = false;
    private long controlePartage = 0;
    private static volatile int slowEchecs = 0;
    public static volatile int portTest = 0;
    public static volatile String utilisateurTest = "", motDePasseTest = "";
    public static volatile int portDnstt = 7000, portSocksSlow = 1080;

    private static int portLibreSlow() {
        try (java.net.ServerSocket s = new java.net.ServerSocket(0, 1,
                java.net.InetAddress.getByName("127.0.0.1"))) {
            return s.getLocalPort();
        } catch (java.io.IOException e) {
            return 0;
        }
    }

    /**
     * Vibration à la connexion. Quand l'appli est à l'écran, c'est l'écran lui-même qui vibre
     * (au même instant que l'affichage « CONNECTÉ ») ; ici seulement si elle est en arrière-plan.
     */
    private void vibrer() {
        if (!MainActivity.visible) {
            com.yiwalo.tunnel.Vibration.fort(this);
        }
    }

    private void lireSortieSlow(final Process p, final String nom) {
        Thread t = new Thread(() -> {
            try (java.io.BufferedReader r = new java.io.BufferedReader(
                    new java.io.InputStreamReader(p.getInputStream(),
                            java.nio.charset.StandardCharsets.UTF_8))) {
                String l;
                boolean htmlRecu = false;
                while ((l = r.readLine()) != null) {
                    if ("ssh".equals(nom) && l.startsWith("BANNIEREHTML ")) {
                        try {
                            Journal.banniere(new String(android.util.Base64.decode(
                                    l.substring(13).trim(), android.util.Base64.DEFAULT),
                                    java.nio.charset.StandardCharsets.UTF_8));
                            htmlRecu = true;
                        } catch (RuntimeException ignoreBanniere) {
                            // bannière illisible : le texte simple prend le relais
                        }
                    } else if ("ssh".equals(nom) && !l.startsWith("BANNIERE ")) {
                        detail("[ssh] " + l);
                    } else if ("ssh".equals(nom)) {
                        if (!l.trim().isEmpty()) {
                            if (!htmlRecu) {
                                Journal.info("[serveur] " + l.substring(9).trim());
                            }
                        }
                    } else {
                        detail("[" + nom + "] " + l);
                    }
                }
            } catch (java.io.IOException ignore) {
                // flux ferme
            }
        }, "yiwalo-" + nom);
        t.setDaemon(true);
        t.start();
    }

    private static void arreterProcessus(Process p) {
        if (p == null) {
            return;
        }
        p.destroy();
        try {
            if (!p.waitFor(2, java.util.concurrent.TimeUnit.SECONDS)) {
                p.destroyForcibly();
            }
        } catch (InterruptedException e) {
            p.destroyForcibly();
            Thread.currentThread().interrupt();
        }
    }

    private static String modeDns(String r) {
        if (r.startsWith("https://")) return "-doh";
        if (r.endsWith(":853")) return "-dot";
        return "-udp";
    }

    private void demarrerSlowDns(Configuration c) throws ErreurVpn, InterruptedException {
        // Ordre d'essai : réglage de la config, DNS de l'opérateur (UDP 53, rarement bloqués),
        // résolveurs publics en UDP, puis DoT et DoH (souvent coupés par les opérateurs).
        java.util.List<String> liste = new java.util.ArrayList<>();
        liste.add(null);
        liste.addAll(dnsOperateur());
        for (String x : new String[]{"1.1.1.1:53", "8.8.8.8:53", "9.9.9.9:53",
                "8.8.8.8:853", "https://dns.google/dns-query"}) {
            if (!liste.contains(x)) liste.add(x);
        }
        String premier = liste.get(slowEchecs % liste.size());
        // le dernier résolveur qui a fonctionné pour cette configuration passe en premier
        String memorise = getSharedPreferences("yiwalo_reglages", MODE_PRIVATE)
                .getString("slow_ok_" + idCourant, null);
        if (slowEchecs == 0 && memorise != null) {
            premier = memorise;
        }
        String[] secours = {premier, "1.1.1.1:53", "9.9.9.9:53", "8.8.4.4:53"};
        ErreurVpn derniere = null;
        for (String r : secours) {
            try {
                demarrerSlowDnsAvec(c, r);
                return;
            } catch (ErreurVpn e) {
                String m = e.getMessage() == null ? "" : e.getMessage();
                if (!m.contains("arrêté")) throw e;
                derniere = e;
                detail("Slow DNS : échec" + (r == null ? "" : " avec " + r)
                        + ", essai d'un autre résolveur.");
                Process a = procDnstt;
                Process b = procSsh;
                if (a != null) a.destroyForcibly();
                if (b != null) b.destroyForcibly();
                Thread.sleep(300);
            }
        }
        throw new ErreurVpn("Slow DNS : aucun résolveur n'a fonctionné. Vérifie que le compte "
                + "SSH n'a pas expiré. Dernière erreur : "
                + (derniere == null ? "" : derniere.getMessage()));
    }

    /** DNS IPv4 des réseaux réels (hors VPN), au format « ip:53 ». */
    private java.util.List<String> dnsOperateur() {
        java.util.List<String> r = new java.util.ArrayList<>();
        try {
            android.net.ConnectivityManager cm =
                    getSystemService(android.net.ConnectivityManager.class);
            if (cm == null) return r;
            for (android.net.Network n : cm.getAllNetworks()) {
                android.net.NetworkCapabilities nc = cm.getNetworkCapabilities(n);
                if (nc == null || nc.hasTransport(android.net.NetworkCapabilities.TRANSPORT_VPN)
                        || !nc.hasCapability(
                                android.net.NetworkCapabilities.NET_CAPABILITY_INTERNET)) {
                    continue;
                }
                android.net.LinkProperties lp = cm.getLinkProperties(n);
                if (lp == null) continue;
                for (java.net.InetAddress a : lp.getDnsServers()) {
                    if (a instanceof java.net.Inet4Address) {
                        String x = a.getHostAddress() + ":53";
                        if (!r.contains(x)) r.add(x);
                    }
                }
            }
        } catch (RuntimeException ignore) {
            // état réseau indisponible : on garde les résolveurs publics
        }
        return r;
    }

    private static volatile String resolveurUtilise = "";

    private void demarrerSlowDnsAvec(Configuration c, String resolveurForce) throws ErreurVpn, InterruptedException {
        String dossier = getApplicationInfo().nativeLibraryDir;
        java.io.File dnstt = new java.io.File(dossier, "libdnstt.so");
        java.io.File ssh = new java.io.File(dossier, "libyiwalossh.so");
        if (!dnstt.exists() || !ssh.exists()) {
            throw new ErreurVpn("Les moteurs Slow DNS sont absents de l'application.");
        }
        String ns = c.slowNs == null ? "" : c.slowNs.trim();
        String cle = c.slowCle == null ? "" : c.slowCle.replaceAll("\\s", "");
        String res = c.slowResolveur == null ? "" : c.slowResolveur.trim();
        String user = c.sshUser == null ? "" : c.sshUser.trim();
        if (ns.isEmpty()) {
            throw new ErreurVpn("Le domaine NS est manquant.");
        }
        if (!cle.matches("[0-9a-fA-F]{64}")) {
            throw new ErreurVpn("La clé publique doit contenir 64 caractères hexadécimaux.");
        }
        if (user.isEmpty()) {
            throw new ErreurVpn("L'utilisateur SSH est manquant.");
        }
        if (res.isEmpty()) {
            res = "8.8.8.8:53";
        }
        if (res.indexOf(':') < 0) {
            res = res + ":53";
        }
        if (resolveurForce != null) { res = resolveurForce; }
        resolveurUtilise = res;
        portDnstt = portLibreSlow();
        portSocksSlow = portLibreSlow();
        if (portDnstt == 0 || portSocksSlow == 0 || portDnstt == portSocksSlow) {
            throw new ErreurVpn("Aucun port local disponible pour Slow DNS.");
        }
        etat(EtatVpn.CONNEXION, "Démarrage de Slow DNS");
        try {
            ProcessBuilder pd = new ProcessBuilder(java.util.Arrays.asList(
                    dnstt.getPath(), modeDns(res), res, "-pubkey", cle, ns, "127.0.0.1:" + portDnstt));
            pd.directory(getFilesDir());
            pd.redirectErrorStream(true);
            Process p1 = pd.start();
            procDnstt = p1;
            lireSortieSlow(p1, "dnstt");
            Thread.sleep(1500);
            verifierArret();
            if (!p1.isAlive()) {
                throw new ErreurVpn("DNSTT s'est arrêté (code " + p1.exitValue()
                        + "). Consultez les journaux [dnstt] pour la cause.");
            }
            detail("DNSTT lancé (résolveur " + res + ").");

            ProcessBuilder ps = new ProcessBuilder(java.util.Arrays.asList(
                    ssh.getPath(), "-connect", "127.0.0.1:" + portDnstt,
                    "-listen", "127.0.0.1:" + portSocksSlow, "-user", user));
            ps.directory(getFilesDir());
            ps.environment().put("YIWALO_SSH_PASS", c.sshMdp == null ? "" : c.sshMdp);
            ps.redirectErrorStream(true);
            Process p2 = ps.start();
            procSsh = p2;
            lireSortieSlow(p2, "ssh");
            Thread.sleep(2500);
            verifierArret();
            if (!p2.isAlive()) {
                throw new ErreurVpn("Le client SSH s'est arrêté (code " + p2.exitValue()
                        + "). Vérifiez l'utilisateur, le mot de passe et le serveur.");
            }
            attenteLongue = true;
        detail("SSH lancé, SOCKS local sur 127.0.0.1:" + portSocksSlow + ".");
        } catch (java.io.IOException e) {
            throw new ErreurVpn("Impossible de lancer Slow DNS : " + e.getMessage());
        }
    }

    private void demarrerQuic(Configuration c) throws ErreurVpn, InterruptedException {
        String dossier = getApplicationInfo().nativeLibraryDir;
        java.io.File moteur = new java.io.File(dossier, "libsingbox.so");
        if (!moteur.exists()) {
            throw new ErreurVpn("Le moteur sing-box est absent de l'application (libsingbox.so).");
        }
        portSocksSlow = portLibreSlow();
        if (portSocksSlow == 0) {
            throw new ErreurVpn("Aucun port local disponible pour " + c.type.libelle + ".");
        }
        String adresseQuic = resoudre(c.serveur);
        String json;
        try {
            json = GenerateurSingBox.generer(c, adresseQuic, portSocksSlow);
        } catch (IllegalArgumentException e) {
            throw new ErreurVpn(e.getMessage());
        }
        etat(EtatVpn.CONNEXION, "Démarrage de " + c.type.libelle);
        java.io.File cfg = new java.io.File(getFilesDir(), "singbox-config.json");
        try {
            ecrire(cfg, json);
            ProcessBuilder pb = new ProcessBuilder(java.util.Arrays.asList(
                    moteur.getPath(), "run", "-c", cfg.getPath()));
            pb.directory(getFilesDir());
            pb.redirectErrorStream(true);
            Process p = pb.start();
            // procSsh est arrêté par nettoyer() : on y range aussi le processus sing-box
            procSsh = p;
            lireSortieSlow(p, "singbox");
            Thread.sleep(1500);
            verifierArret();
            if (!p.isAlive()) {
                throw new ErreurVpn("sing-box s'est arrêté (code " + p.exitValue()
                        + "). Consultez les journaux [singbox].");
            }
            detail(c.type.libelle + " lancé, SOCKS local sur 127.0.0.1:" + portSocksSlow + ".");
        } catch (java.io.IOException e) {
            throw new ErreurVpn("Impossible de lancer sing-box : " + e.getMessage());
        } finally {
            cfg.delete();
        }
    }

    private void demarrerSsh(Configuration c) throws ErreurVpn, InterruptedException {
        String dossier = getApplicationInfo().nativeLibraryDir;
        java.io.File ssh = new java.io.File(dossier, "libyiwalossh.so");
        if (!ssh.exists()) {
            throw new ErreurVpn("Le moteur SSH est absent de l'application.");
        }
        String user = c.sshUser == null ? "" : c.sshUser.trim();
        if (user.isEmpty()) {
            throw new ErreurVpn("L'utilisateur SSH est manquant.");
        }
        portSocksSlow = portLibreSlow();
        if (portSocksSlow == 0) {
            throw new ErreurVpn("Aucun port local disponible pour SSH.");
        }
        String adresseSsh = resoudre(c.serveur);
        etat(EtatVpn.CONNEXION, "Démarrage de SSH");
        try {
            ProcessBuilder ps = new ProcessBuilder(java.util.Arrays.asList(
                    ssh.getPath(), "-connect", adresseSsh + ":" + c.port,
                    "-listen", "127.0.0.1:" + portSocksSlow, "-user", user));
            ps.directory(getFilesDir());
            ps.environment().put("YIWALO_SSH_PASS", c.sshMdp == null ? "" : c.sshMdp);
            ps.redirectErrorStream(true);
            Process p2 = ps.start();
            procSsh = p2;
            lireSortieSlow(p2, "ssh");
            Thread.sleep(2500);
            verifierArret();
            if (!p2.isAlive()) {
                throw new ErreurVpn("Le client SSH s'est arrêté (code " + p2.exitValue()
                        + "). Vérifiez l'utilisateur, le mot de passe et le serveur.");
            }
            detail("SSH lancé, SOCKS local sur 127.0.0.1:" + portSocksSlow + ".");
        } catch (java.io.IOException e) {
            throw new ErreurVpn("Impossible de lancer SSH : " + e.getMessage());
        }
    }

    private void nettoyer() {
        nettoyer(false);
    }

    /** garderTun : relance du moteur seule, l'interface VPN reste ouverte pour les applications. */
    private void nettoyer(boolean garderTun) {
        synchronized (verrou) {
            try {
                if (serveur != null) {
                    serveur.close();
                }
            } catch (IOException ignore) {
                // déjà fermée
            }
            try {
                if (ecoute != null) {
                    ecoute.close();
                }
            } catch (IOException ignore) {
                // déjà fermée
            }
            serveur = null;
            ecoute = null;
            if (fichierSocket != null) {
                fichierSocket.delete();
            }
            arreterProcessus(procSsh);
        procSsh = null;
        arreterProcessus(procDnstt);
        procDnstt = null;
        Process p = processus;
            processus = null;
            if (p != null) {
                p.destroy();
                try {
                    if (!p.waitFor(2, TimeUnit.SECONDS)) {
                        p.destroyForcibly();
                    }
                } catch (InterruptedException e) {
                    p.destroyForcibly();
                    Thread.currentThread().interrupt();
                }
            }
            if (tun != null && !garderTun) {
                try {
                    tun.close();
                } catch (IOException ignore) {
                    // déjà fermé
                }
                tun = null;
            }
            if (fichierConfig != null) {
                fichierConfig.delete();
            }
        }
    }

    private void etat(EtatVpn e, String message) {
        SuiviVpn.changer(e, message);
        String ligne = "État : " + e.name() + (message.isEmpty() ? "" : " — " + message);
        if (!aEteConnecte && (e == EtatVpn.PREPARATION || e == EtatVpn.CONNEXION)
                && !message.startsWith("Nouvelle tentative")) {
            Journal.info(ligne);
        } else {
            detail(ligne);
        }
    }

    @SuppressWarnings("deprecation")
    private Notification notification(int texte, boolean avecBouton) {
        PendingIntent ouvrir = PendingIntent.getActivity(
                this, 0, new Intent(this, MainActivity.class), PendingIntent.FLAG_IMMUTABLE);
        Notification.Builder b = new Notification.Builder(this, CANAL)
                .setSmallIcon(R.drawable.ic_power)
                .setContentTitle(getString(R.string.app_name))
                .setContentText(getString(texte))
                .setContentIntent(ouvrir)
                .setOngoing(true);
        if (texte == R.string.notif_connecte) {
            // chronomètre géré par Android : le temps de connexion défile en direct dans la
            // notification, même application fermée (même durée que sur l'écran d'accueil)
            b.setUsesChronometer(true)
                    .setShowWhen(true)
                    .setWhen(System.currentTimeMillis() - SuiviVpn.dureeMs());
        }
        if (avecBouton) {
            Intent d = new Intent(this, YiwaloVpnService.class).setAction(ACTION_DECONNECTER);
            PendingIntent pd = PendingIntent.getService(this, 1, d, PendingIntent.FLAG_IMMUTABLE);
            b.addAction(R.drawable.ic_power, getString(R.string.notif_bouton_deconnecter), pd);
        }
        return b.build();
    }

    private void notifierInfo(int titre, String detail) {
        Notification.Builder b = new Notification.Builder(this, CANAL)
                .setSmallIcon(R.drawable.ic_power)
                .setContentTitle(getString(titre))
                .setAutoCancel(true)
                .setTimeoutAfter(10000);
        if (!detail.isEmpty()) {
            b.setContentText(detail);
            b.setStyle(new Notification.BigTextStyle().bigText(detail));
        }
        getSystemService(NotificationManager.class).notify(ID_INFO, b.build());
    }
}
