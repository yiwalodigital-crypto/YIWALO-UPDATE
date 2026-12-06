package com.yiwalo.tunnel.vpn;

import com.yiwalo.tunnel.Journal;

import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;

import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.TrustManager;
import javax.net.ssl.X509TrustManager;

/** Relais local : le moteur parle en clair à 127.0.0.1, ce relais ouvre le TLS vers le serveur sans vérifier le certificat. */
public final class RelaisTls {

    private static ServerSocket serveur;
    private static volatile SSLContext contexte;
    private static volatile int generation = 0;
    private static volatile long dernierJournal = 0;
    private static volatile int reussites = 0;
    private static volatile int echecs = 0;
    private static volatile int suite = 0;
    private static final Semaphore SLOTS = new Semaphore(64, true);
    private static final Semaphore POIGNEES = new Semaphore(4, true);
    private static volatile long pauseJusqua = 0;
    private static final CopyOnWriteArrayList<Socket> OUVERTS = new CopyOnWriteArrayList<>();
    private static volatile int acceptes = 0;
    private static volatile Thread accepteurFil = null;
    private static volatile long derniereErreurAccept = 0;

    private RelaisTls() {
    }

    public static synchronized int demarrer(final String ip, final int port, final String sni) throws Exception {
        arreter();
        if (contexte == null) {
            SSLContext c = SSLContext.getInstance("TLS");
            c.init(null, new TrustManager[]{new X509TrustManager() {
                public void checkClientTrusted(java.security.cert.X509Certificate[] a, String t) { }
                public void checkServerTrusted(java.security.cert.X509Certificate[] a, String t) { }
                public java.security.cert.X509Certificate[] getAcceptedIssuers() {
                    return new java.security.cert.X509Certificate[0];
                }
            }}, null);
            contexte = c;
        }
        final int gen = ++generation;
        suite = 0;
        reussites = 0;
        echecs = 0;
        dernierJournal = 0;
        final ServerSocket ss = new ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"));
        serveur = ss;
        Thread accepteur = new Thread(() -> {
            while (!ss.isClosed()) {
                try {
                    final Socket client = ss.accept();
                    acceptes++;
                    final int g = generation;
                    Thread t = new Thread(() -> relayer(client, ip, port, sni, g), "relais-tls");
                    t.setDaemon(true);
                    t.start();
                } catch (Throwable e) {
                    if (ss.isClosed()) {
                        break;
                    }
                    long t1 = System.currentTimeMillis();
                    if (t1 - derniereErreurAccept > 10000) {
                        derniereErreurAccept = t1;
                        Journal.avertissement("Relais TLS : erreur d'acceptation ("
                                + e.getClass().getSimpleName() + " : " + e.getMessage() + "), il continue.");
                    }
                    try {
                        Thread.sleep(200);
                    } catch (InterruptedException ie) {
                        break;
                    }
                }
            }
        }, "relais-tls-accept");
        accepteur.setDaemon(true);
        accepteur.start();
        accepteurFil = accepteur;
        return ss.getLocalPort();
    }

    /** Coupe toutes les connexions en cours (même les poignées de main bloquées) sans arrêter le relais. */
    public static void purger() {
        generation++;
        for (Socket s : OUVERTS) {
            fermer(s);
        }
        
    }

    public static synchronized void arreter() {
        generation++;
        try {
            if (serveur != null) {
                serveur.close();
            }
        } catch (Exception ignore) {
        }
        serveur = null;
        for (Socket s : OUVERTS) {
            fermer(s);
        }
        OUVERTS.clear();
    }

    private static volatile java.util.List<String> ipsServeur = java.util.Collections.emptyList();
    private static volatile String ipBonne = null;

    /** Le nom du serveur peut avoir plusieurs adresses : on les connait toutes pour changer si l'une se fige. */
    public static void definirHote(final String hote, final String ipChoisie) {
        ipBonne = ipChoisie;
        ipsServeur = java.util.Collections.singletonList(ipChoisie);
        if (hote == null || hote.isEmpty() || hote.contains(":") || hote.matches("[0-9.]+")) {
            return;
        }
        Thread t = new Thread(() -> {
            try {
                java.util.List<String> l = new java.util.ArrayList<>();
                l.add(ipChoisie);
                for (java.net.InetAddress a : java.net.InetAddress.getAllByName(hote)) {
                    if (a instanceof java.net.Inet4Address && !l.contains(a.getHostAddress())) {
                        l.add(a.getHostAddress());
                    }
                }
                ipsServeur = l;
                
            } catch (Exception ignore) {
                // on garde l'adresse choisie
            }
        }, "relais-dns");
        t.setDaemon(true);
        t.start();
    }

    private static String choisirIp(String defaut, int n) {
        java.util.List<String> l = ipsServeur;
        if (l.size() < 2) {
            return defaut;
        }
        int base = l.indexOf(ipBonne);
        if (base < 0) {
            base = 0;
        }
        return l.get((base + n) % l.size());
    }

    private static volatile Exception derniereErreurTls = null;

    /**
     * Ouvre le TLS vers le serveur. CORRECTIF COUPURES : avant, si la poignée de main traînait
     * plus de 1,2 s, une 2e puis une 3e partaient EN PARALLÈLE, et les perdantes étaient fermées
     * juste après leur poignée de main TLS, sans requête Trojan. Vu du serveur (fail2ban,
     * pare-feu, panneau x-ui…), une rafale de connexions TLS vides ressemble à une attaque :
     * l'adresse est bloquée une minute environ, d'où les coupures régulières.
     * Maintenant : un seul essai à la fois, un second (adresse suivante s'il y en a) si le
     * premier échoue vraiment.
     */
    private static SSLSocket ouvrirTls(String ip, int port, String sni, int gen) {
        boolean pris = false;
        try {
            long attente = pauseJusqua - System.currentTimeMillis();
            if (attente > 0) {
                Thread.sleep(Math.min(attente, 3000));
            }
            pris = POIGNEES.tryAcquire(20, java.util.concurrent.TimeUnit.SECONDS);
            SSLSocket t = ouvrirTlsBrut(ip, port, sni, gen);
            if (t == null) {
                pauseJusqua = System.currentTimeMillis() + 1500;
            }
            return t;
        } catch (InterruptedException e) {
            return null;
        } finally {
            if (pris) {
                POIGNEES.release();
            }
        }
    }

    private static SSLSocket ouvrirTlsBrut(String ip, int port, String sni, int gen) {
        derniereErreurTls = null;
        for (int n = 0; n < 2 && gen == generation; n++) {
            String cible = choisirIp(ip, n);
            Socket brut = null;
            try {
                brut = new Socket();
                OUVERTS.add(brut);
                brut.setTcpNoDelay(true);
                brut.setKeepAlive(true);
                brut.connect(new InetSocketAddress(cible, port), 8000);
                optionsReseau(brut);
                SSLSocket t = (SSLSocket) contexte.getSocketFactory().createSocket(brut, sni, port, true);
                t.setSoTimeout(12000);
                t.startHandshake();
                t.setSoTimeout(0);
                OUVERTS.remove(brut);
                if (gen != generation) {
                    fermer(t);
                    return null;
                }
                ipBonne = cible;
                return t;
            } catch (Exception e) {
                fermer(brut);
                derniereErreurTls = e;
                try {
                    Thread.sleep(800);
                } catch (InterruptedException ie) {
                    return null;
                }
            }
        }
        return null;
    }

    private static void relayer(Socket client, String ip, int port, String sni, int gen) {
        SSLSocket tls = ouvrirTls(ip, port, sni, gen);
        Exception derniere = derniereErreurTls;
        if (tls == null || gen != generation) {
            if (tls == null && gen == generation) {
                echecs++;
                suite++;
                signaler(derniere);
            }
            fermer(client);
            fermer(tls);
            return;
        }
        reussites++;
        suite = 0;
        final SSLSocket serveurTls = tls;
        try {
            client.setTcpNoDelay(true);
            OUVERTS.add(client);
            OUVERTS.add(serveurTls);
            Thread aller = new Thread(() -> pomper(client, serveurTls), "relais-aller");
            aller.setDaemon(true);
            aller.start();
            pomper(serveurTls, client);
        } catch (Exception e) {
            fermer(client);
            fermer(serveurTls);
        }
    }

    public static String etat() {
        Thread a = accepteurFil;
        return "accepteur " + (a != null && a.isAlive() ? "actif" : "ARRETE")
                + ", acceptees " + acceptes + ", ouvertes " + OUVERTS.size()
                + ", reussites " + reussites + ", echecs " + echecs;
    }

    /** Connexion vers le serveur : détecte vite une liaison morte (keepalive 30/10/3 s, coupure à 45 s sans réponse). */
    private static void optionsReseau(Socket s) {
        try {
            android.os.ParcelFileDescriptor pfd = android.os.ParcelFileDescriptor.fromSocket(s);
            try {
                java.io.FileDescriptor fd = pfd.getFileDescriptor();
                int tcp = android.system.OsConstants.IPPROTO_TCP;
                android.system.Os.setsockoptInt(fd, tcp, 4, 30);
                android.system.Os.setsockoptInt(fd, tcp, 5, 10);
                android.system.Os.setsockoptInt(fd, tcp, 6, 3);
                android.system.Os.setsockoptInt(fd, tcp, 18, 45000);
            } finally {
                pfd.close();
            }
        } catch (Throwable ignore) {
            // options facultatives
        }
    }

    private static void signaler(Exception e) {
        long maintenant = System.currentTimeMillis();
        if (maintenant - dernierJournal < 30000) {
            return;
        }
        dernierJournal = maintenant;
        String texte = "Relais TLS : serveur injoignable (" + suite + " échecs de suite). Dernière erreur : "
                + (e == null ? "?" : e.getClass().getSimpleName() + " : " + e.getMessage());
        // diagnostic : la vraie cause des coupures doit apparaître dans le journal
        if (suite >= 2) Journal.avertissement(texte);
    }

    private static void pomper(Socket de, Socket vers) {
        byte[] tampon = new byte[16384];
        try {
            InputStream in = de.getInputStream();
            OutputStream out = vers.getOutputStream();
            int n;
            while ((n = in.read(tampon)) >= 0) {
                out.write(tampon, 0, n);
                out.flush();
            }
        } catch (Exception ignore) {
        } finally {
            fermer(de);
            fermer(vers);
        }
    }

    private static void fermer(Socket s) {
        if (s == null) {
            return;
        }
        OUVERTS.remove(s);
        try {
            s.close();
        } catch (Exception ignore) {
        }
    }
}
