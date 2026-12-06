package com.yiwalo.tunnel;

import android.content.Context;
import android.content.SharedPreferences;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.RandomAccessFile;
import java.security.MessageDigest;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicLongArray;

/**
 * Moteur de téléchargement de la mise à jour : reprend toujours là où il s'est arrêté
 * (coupure réseau, application fermée, redémarrage), garde le fichier terminé jusqu'à
 * l'installation, et partage son état avec la fenêtre de progression et la notification.
 */
final class TelechargementMaj {
    static final int INACTIF = 0;
    static final int EN_COURS = 1;
    static final int ATTENTE = 2;   // réseau coupé : reprise automatique
    static final int TERMINE = 3;
    static final int ERREUR = 4;

    /** Fichier final, servi à l'installateur par ApkProvider. */
    static final String NOM_FINAL = "YIWALO-Update.apk";

    private static final String PREFS = "yiwalo_maj";
    private static final int ECHECS_MAX = 40; // ~ 10 minutes sans aucun octet reçu
    private static final int NB_SEGMENTS = 6;                      // connexions en parallèle
    private static final long TAILLE_MIN_SEGMENTS = 1024 * 1024;   // en dessous : une seule connexion
    private static final long ABANDON_MS = 10 * 60 * 1000;         // sans aucun octet : on s'arrête

    static volatile int etat = INACTIF;
    static volatile long deja = 0;
    static volatile long total = -1;
    static volatile double vitesse = 0;
    static volatile String nomVersion = "";
    static volatile String message = "";
    private static volatile boolean annule = false;

    private static final List<Runnable> ECOUTEURS = new CopyOnWriteArrayList<>();
    private static final Handler PRINCIPAL = new Handler(Looper.getMainLooper());

    private TelechargementMaj() { }

    // ------------------------------------------------------------------ Fichiers

    static File dossier(Context c) {
        File d = new File(c.getFilesDir(), "maj");
        if (!d.exists()) d.mkdirs();
        return d;
    }

    static File finale(Context c) {
        return new File(dossier(c), NOM_FINAL);
    }

    private static File partiel(Context c) {
        return new File(dossier(c), "update.part");
    }

    static String signature(String url, String sha, long vc) {
        return url + "|" + (sha == null ? "" : sha.trim().toLowerCase(Locale.ROOT)) + "|" + vc;
    }

    /** Vrai si cette version est entièrement téléchargée, vérifiée et prête à être installée. */
    static boolean estPrete(Context c, long versionCode) {
        SharedPreferences p = c.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        File f = finale(c);
        return p.getLong("pret_vc", 0) == versionCode && f.exists()
                && f.length() == p.getLong("pret_taille", -1);
    }

    /** Octets déjà reçus pour cette version (0 si rien ou si c'est une autre version). */
    static long octetsPartiels(Context c, String url, String sha, long vc) {
        SharedPreferences p = c.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        if (!signature(url, sha, vc).equals(p.getString("dl_sig", ""))) return 0;
        long enregistre = p.getLong("dl_deja", -1);
        if (enregistre >= 0) return enregistre; // téléchargement en plusieurs morceaux
        File f = partiel(c);
        return f.exists() ? f.length() : 0;
    }

    /** Efface le fichier téléchargé une fois la nouvelle version installée. */
    static void nettoyerSiInstallee(Context c, long versionLocale) {
        SharedPreferences p = c.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        long vc = p.getLong("pret_vc", 0);
        if (vc > 0 && versionLocale >= vc && !enCours()) {
            effacer(c);
        }
    }

    private static void effacer(Context c) {
        partiel(c).delete();
        finale(c).delete();
        c.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
                .remove("dl_sig").remove("pret_vc").remove("pret_taille")
                .remove("seg_done").remove("seg_n").remove("seg_total").remove("dl_deja").apply();
    }

    // ------------------------------------------------------------------ État partagé

    static boolean enCours() {
        return etat == EN_COURS || etat == ATTENTE;
    }

    static void ajouterEcouteur(Runnable r) {
        ECOUTEURS.add(r);
    }

    static void retirerEcouteur(Runnable r) {
        ECOUTEURS.remove(r);
    }

    private static void publier(Runnable surProgres) {
        for (Runnable r : ECOUTEURS) PRINCIPAL.post(r);
        if (surProgres != null) surProgres.run();
    }

    /** Appelé tout de suite quand on touche « Mettre à jour », avant le démarrage du service. */
    static void preparer(String nom, long dejaInitial) {
        annule = false;
        nomVersion = nom;
        deja = dejaInitial;
        total = -1;
        vitesse = 0;
        message = "";
        etat = EN_COURS;
    }

    static void annuler() {
        annule = true;
    }

    /** Annulation demandée alors qu'aucun téléchargement ne tourne : on repart de zéro. */
    static void abandonner(Context c) {
        annule = true;
        if (!enCours()) {
            effacer(c);
            etat = INACTIF;
            publier(null);
        }
    }

    private static void attendre(long ms) throws InterruptedException {
        long fin = SystemClock.elapsedRealtime() + ms;
        while (!annule && SystemClock.elapsedRealtime() < fin) Thread.sleep(250);
    }

    // ------------------------------------------------------------------ Téléchargement

    /** Bloque jusqu'à la fin (réussite, erreur définitive ou annulation). */
    static void executer(Context c, String url, String sha, long vc, String nom,
                         Runnable surProgres) {
        preparer(nom, 0);
        SharedPreferences p = c.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        File part = partiel(c);
        File fin = finale(c);
        String sig = signature(url, sha, vc);
        try {
            if (estPrete(c, vc)) {
                etat = TERMINE;
                publier(surProgres);
                return;
            }
            // un morceau d'une autre version ne sert à rien : on repart de zéro
            if (!sig.equals(p.getString("dl_sig", ""))) {
                part.delete();
                fin.delete();
                p.edit().putString("dl_sig", sig).remove("pret_vc").remove("pret_taille").apply();
            }
            deja = p.contains("dl_deja") ? p.getLong("dl_deja", 0) : (part.exists() ? part.length() : 0);
            publier(surProgres);

            int sansProgres = 0;
            boolean fini = false;
            long dernierPoint = SystemClock.elapsedRealtime();
            long octetsPoint = deja;

            // Plusieurs connexions en parallèle quand le serveur accepte les plages d'octets
            long totalSonde = -1;
            for (int essai = 0; essai < 3 && !annule; essai++) {
                try {
                    totalSonde = sonder(url);
                    break;
                } catch (IOException e) {
                    attendre(2000);
                }
            }
            if (totalSonde >= TAILLE_MIN_SEGMENTS) {
                int res = segmente(p, url, part, totalSonde, surProgres);
                if (res == 2) return;      // erreur : message déjà publié, le fichier partiel est gardé
                fini = (res == 0);
            } else if (p.contains("seg_done")) {
                // reste d'un téléchargement en morceaux : on ne peut plus le réutiliser en une seule fois
                part.delete();
                p.edit().remove("seg_done").remove("seg_n").remove("seg_total").remove("dl_deja").apply();
                deja = 0;
                octetsPoint = 0;
            }

            while (!annule && !fini) {
                long avant = deja;
                try {
                    MiseAJour.Reponse r = MiseAJour.ouvrir(url, 0, deja);
                    if (r.debut != deja) deja = 0; // le serveur a ignoré la reprise : on recommence
                    if (r.longueur > 0) total = r.longueur;
                    etat = EN_COURS;
                    message = "";
                    publier(surProgres);
                    try (InputStream in = r.corps;
                         OutputStream os = new FileOutputStream(part, deja > 0)) {
                        byte[] buf = new byte[65536];
                        int n;
                        while (!annule && (n = in.read(buf)) > 0) {
                            os.write(buf, 0, n);
                            deja += n;
                            long now = SystemClock.elapsedRealtime();
                            if (now - dernierPoint >= 500) {
                                double v = (deja - octetsPoint) * 1000.0 / (now - dernierPoint);
                                vitesse = vitesse <= 0 ? v : vitesse * 0.7 + v * 0.3;
                                dernierPoint = now;
                                octetsPoint = deja;
                                publier(surProgres);
                            }
                        }
                    } finally {
                        r.fermer();
                    }
                    if (annule) break;
                    if (total <= 0 || deja >= total) {
                        fini = true;
                        break;
                    }
                    throw new IOException("flux interrompu à " + deja + "/" + total);
                } catch (IOException e) {
                    String m = e.getMessage() == null ? "" : e.getMessage();
                    if (m.contains("ENOSPC") || m.contains("No space")) {
                        etat = ERREUR;
                        message = "Espace de stockage insuffisant";
                        publier(surProgres);
                        return;
                    }
                    if (m.equals("HTTP 416") && deja > 0) { // tout est déjà reçu
                        fini = true;
                        break;
                    }
                }
                sansProgres = deja > avant ? 0 : sansProgres + 1;
                if (sansProgres >= ECHECS_MAX) {
                    etat = ERREUR;
                    message = "Réseau indisponible. Touche METTRE À JOUR pour reprendre.";
                    publier(surProgres);
                    return;
                }
                etat = ATTENTE;
                message = "Connexion instable, reprise automatique…";
                vitesse = 0;
                dernierPoint = SystemClock.elapsedRealtime();
                octetsPoint = deja;
                publier(surProgres);
                attendre(Math.min(15000L, 2000L * (1 + sansProgres)));
                dernierPoint = SystemClock.elapsedRealtime();
                octetsPoint = deja;
            }

            if (annule) {
                effacer(c);
                etat = INACTIF;
                publier(surProgres);
                return;
            }
            if (!fini || part.length() < 100 * 1024) {
                effacer(c);
                etat = ERREUR;
                message = "Fichier reçu invalide";
                publier(surProgres);
                return;
            }
            String attendu = sha == null ? "" : sha.trim().toLowerCase(Locale.ROOT);
            if (!attendu.isEmpty() && !sha256(part).equals(attendu)) {
                effacer(c);
                etat = ERREUR;
                message = "Fichier corrompu, réessaie plus tard";
                publier(surProgres);
                return;
            }
            fin.delete();
            if (!part.renameTo(fin)) throw new IOException("impossible d'enregistrer le fichier");
            p.edit().putLong("pret_vc", vc).putLong("pret_taille", fin.length())
                    .remove("seg_done").remove("seg_n").remove("seg_total").remove("dl_deja").apply();
            deja = fin.length();
            total = fin.length();
            etat = TERMINE;
            publier(surProgres);
        } catch (Exception e) {
            etat = ERREUR;
            String d = e.getMessage() == null ? "" : ": " + e.getMessage();
            if (d.length() > 80) d = d.substring(0, 80);
            message = "Échec du téléchargement (" + e.getClass().getSimpleName() + d + ")";
            publier(surProgres);
        }
    }

    // ------------------------------------------------------------------ Plusieurs connexions

    /** Taille totale du fichier si le serveur accepte les plages d'octets, sinon -1. */
    private static long sonder(String url) throws IOException {
        MiseAJour.Reponse r = MiseAJour.ouvrir(url, 0, 0, 0);
        try {
            return (r.partiel && r.longueur > 0) ? r.longueur : -1;
        } finally {
            r.fermer();
        }
    }

    private static long borne(long v, long min, long max) {
        return Math.max(min, Math.min(max, v));
    }

    private static void sauver(SharedPreferences p, AtomicLongArray fait, int n, long totalFichier) {
        StringBuilder sb = new StringBuilder();
        long somme = 0;
        for (int i = 0; i < n; i++) {
            if (i > 0) sb.append(',');
            sb.append(fait.get(i));
            somme += fait.get(i);
        }
        p.edit().putString("seg_done", sb.toString()).putInt("seg_n", n)
                .putLong("seg_total", totalFichier).putLong("dl_deja", somme).apply();
    }

    /**
     * Télécharge le fichier en NB_SEGMENTS morceaux en parallèle.
     * Retourne 0 = terminé, 1 = annulé, 2 = erreur (état et message déjà publiés).
     * La progression de chaque morceau est enregistrée : la reprise se fait morceau par morceau.
     */
    private static int segmente(SharedPreferences p, String url, File part, long totalFichier,
                                Runnable surProgres) throws Exception {
        final int n = NB_SEGMENTS;
        final long taille = (totalFichier + n - 1) / n;
        final long[] debut = new long[n];
        final long[] longueur = new long[n];
        for (int i = 0; i < n; i++) {
            debut[i] = i * taille;
            longueur[i] = Math.max(0, Math.min(taille, totalFichier - debut[i]));
        }
        final AtomicLongArray fait = new AtomicLongArray(n);

        // reprise : même découpage -> on reprend chaque morceau ; sinon un ancien fichier reçu d'un
        // seul bloc est complet jusqu'à sa taille
        String sauve = p.getString("seg_done", "");
        boolean memeDecoupe = p.getLong("seg_total", -1) == totalFichier
                && p.getInt("seg_n", -1) == n && !sauve.isEmpty();
        if (memeDecoupe) {
            String[] t = sauve.split(",");
            if (t.length == n) {
                for (int i = 0; i < n; i++) {
                    long v;
                    try {
                        v = Long.parseLong(t[i].trim());
                    } catch (NumberFormatException e) {
                        v = 0;
                    }
                    fait.set(i, borne(v, 0, longueur[i]));
                }
            } else {
                memeDecoupe = false;
            }
        }
        if (!memeDecoupe) {
            if (p.contains("seg_done")) part.delete(); // autre découpage : on repart de zéro
            long l = part.exists() ? part.length() : 0;
            for (int i = 0; i < n; i++) fait.set(i, borne(l - debut[i], 0, longueur[i]));
        }
        try (RandomAccessFile raf = new RandomAccessFile(part, "rw")) {
            if (raf.length() != totalFichier) raf.setLength(totalFichier);
        } catch (IOException e) {
            etat = ERREUR;
            String m = e.getMessage() == null ? "" : e.getMessage();
            message = (m.contains("ENOSPC") || m.contains("No space"))
                    ? "Espace de stockage insuffisant" : "Impossible de préparer le fichier";
            publier(surProgres);
            return 2;
        }

        total = totalFichier;
        final AtomicLong dernierOctet = new AtomicLong(SystemClock.elapsedRealtime());
        final String[] erreur = new String[1];
        Thread[] fils = new Thread[n];
        for (int i = 0; i < n; i++) {
            final int k = i;
            fils[i] = new Thread(() -> segment(url, part, debut[k], longueur[k], fait, k,
                    dernierOctet, erreur), "maj-seg-" + i);
            fils[i].start();
        }

        long dernierPoint = SystemClock.elapsedRealtime();
        long dernierSauve = dernierPoint;
        long octetsPoint = 0;
        for (int i = 0; i < n; i++) octetsPoint += fait.get(i);
        try {
            while (true) {
                boolean vivants = false;
                for (Thread t : fils) if (t.isAlive()) vivants = true;
                long somme = 0;
                for (int i = 0; i < n; i++) somme += fait.get(i);
                deja = somme;
                long now = SystemClock.elapsedRealtime();
                if (now - dernierPoint >= 500) {
                    double v = (somme - octetsPoint) * 1000.0 / (now - dernierPoint);
                    vitesse = vitesse <= 0 ? v : vitesse * 0.7 + v * 0.3;
                    dernierPoint = now;
                    octetsPoint = somme;
                    publier(surProgres);
                }
                if (now - dernierSauve >= 2000) {
                    sauver(p, fait, n, totalFichier);
                    dernierSauve = now;
                }
                long sansOctet = now - dernierOctet.get();
                if (sansOctet > 6000 && etat == EN_COURS) {
                    etat = ATTENTE;
                    message = "Connexion instable, reprise automatique…";
                    vitesse = 0;
                    publier(surProgres);
                } else if (sansOctet <= 6000 && etat == ATTENTE) {
                    etat = EN_COURS;
                    message = "";
                    publier(surProgres);
                }
                if (sansOctet > ABANDON_MS && erreur[0] == null) {
                    erreur[0] = "Réseau indisponible. Touche METTRE À JOUR pour reprendre.";
                }
                if (annule || erreur[0] != null || !vivants) break;
                Thread.sleep(250);
            }
        } finally {
            sauver(p, fait, n, totalFichier);
        }
        for (Thread t : fils) t.join(5000);

        if (annule) return 1;
        if (erreur[0] != null) {
            etat = ERREUR;
            message = erreur[0];
            publier(surProgres);
            return 2;
        }
        long somme = 0;
        for (int i = 0; i < n; i++) somme += fait.get(i);
        deja = somme;
        if (somme < totalFichier) {
            etat = ERREUR;
            message = "Téléchargement incomplet, réessaie";
            publier(surProgres);
            return 2;
        }
        return 0;
    }

    /** Télécharge un morceau [debut, debut+longueur) ; se reconnecte seul tant qu'il manque des octets. */
    private static void segment(String url, File part, long debut, long longueur,
                                AtomicLongArray fait, int i, AtomicLong dernierOctet,
                                String[] erreur) {
        byte[] buf = new byte[65536];
        int echecs = 0;
        while (!annule && erreur[0] == null && fait.get(i) < longueur) {
            long avant = fait.get(i);
            long pos = debut + avant;
            try {
                MiseAJour.Reponse r = MiseAJour.ouvrir(url, 0, pos, debut + longueur - 1);
                try (InputStream in = r.corps;
                     RandomAccessFile raf = new RandomAccessFile(part, "rw")) {
                    if (!r.partiel || r.debut != pos) throw new IOException("plage refusée par le serveur");
                    raf.seek(pos);
                    int lu;
                    while (!annule && erreur[0] == null && fait.get(i) < longueur
                            && (lu = in.read(buf, 0, (int) Math.min(buf.length, longueur - fait.get(i)))) > 0) {
                        raf.write(buf, 0, lu);
                        fait.addAndGet(i, lu);
                        dernierOctet.set(SystemClock.elapsedRealtime());
                    }
                } finally {
                    r.fermer();
                }
            } catch (IOException | RuntimeException e) {
                String m = e.getMessage() == null ? "" : e.getMessage();
                if (m.contains("ENOSPC") || m.contains("No space")) {
                    erreur[0] = "Espace de stockage insuffisant";
                    return;
                }
            }
            if (fait.get(i) > avant) {
                echecs = 0;
            } else {
                echecs++;
                try {
                    attendre(Math.min(10000L, 1500L * echecs));
                } catch (InterruptedException ie) {
                    return;
                }
            }
        }
    }

    private static String sha256(File f) throws Exception {
        MessageDigest md = MessageDigest.getInstance("SHA-256");
        try (InputStream in = new FileInputStream(f)) {
            byte[] buf = new byte[65536];
            int n;
            while ((n = in.read(buf)) > 0) md.update(buf, 0, n);
        }
        StringBuilder hex = new StringBuilder();
        for (byte x : md.digest()) hex.append(String.format("%02x", x));
        return hex.toString();
    }
}
