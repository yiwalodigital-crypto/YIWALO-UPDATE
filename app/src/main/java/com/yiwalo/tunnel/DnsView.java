package com.yiwalo.tunnel;

import android.content.Context;
import android.net.ConnectivityManager;
import android.net.LinkProperties;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.RouteInfo;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.view.ViewGroup;
import android.widget.LinearLayout;
import android.widget.TextView;

import java.net.InetAddress;
import java.util.ArrayList;
import java.util.List;
import java.util.TreeSet;

/** Test de fuite DNS : compare le résolveur utilisé avec celui de l'opérateur. */
final class DnsView extends LinearLayout {
    private final Context ctx;
    private final Handler h = new Handler(Looper.getMainLooper());
    private volatile int gen;
    private boolean enCours;

    private final TextView bouton;
    private final TextView verdict;
    private final TextView explication;
    private final LinearLayout liste;

    DnsView(Context ctx, Runnable retour) {
        super(ctx);
        this.ctx = ctx;
        setOrientation(VERTICAL);
        setPadding(Ui.dp(ctx, 16), Ui.dp(ctx, 8), Ui.dp(ctx, 16), Ui.dp(ctx, 24));
        addView(Ui.entete(ctx, "Test de fuite DNS", retour));

        LinearLayout saisie = Ui.carte(ctx);
        saisie.setPadding(Ui.dp(ctx, 16), Ui.dp(ctx, 14), Ui.dp(ctx, 16), Ui.dp(ctx, 16));
        saisie.addView(Ui.texte(ctx,
                "Vérifie que tes requêtes DNS passent bien par le tunnel et non par le "
                        + "serveur DNS de ton opérateur. Le résultat est immédiat.",
                13f, Ui.DISCRET, false));
        bouton = Ui.bouton(ctx, "Relancer le test", Ui.BLEU, this::basculer);
        saisie.addView(bouton);
        ViewGroup.LayoutParams bl = bouton.getLayoutParams();
        if (bl instanceof ViewGroup.MarginLayoutParams) {
            ((ViewGroup.MarginLayoutParams) bl).topMargin = Ui.dp(ctx, 14);
        }
        addView(saisie);

        LinearLayout res = Ui.carte(ctx);
        LinearLayout.LayoutParams rp = (LinearLayout.LayoutParams) res.getLayoutParams();
        rp.topMargin = Ui.dp(ctx, 12);
        res.setPadding(Ui.dp(ctx, 16), Ui.dp(ctx, 16), Ui.dp(ctx, 16), Ui.dp(ctx, 12));
        verdict = Ui.texte(ctx, "—", 24f, Ui.TEXTE, true);
        res.addView(verdict);
        explication = Ui.texte(ctx, "", 13f, Ui.DISCRET, false);
        res.addView(explication, marge(6));
        liste = new LinearLayout(ctx);
        liste.setOrientation(VERTICAL);
        res.addView(liste, marge(8));
        addView(res);
        h.post(this::lancer);
    }

    private LinearLayout.LayoutParams marge(int haut) {
        LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        p.topMargin = Ui.dp(ctx, haut);
        return p;
    }

    private void basculer() {
        if (!enCours) lancer();
    }

    private void lancer() {
        final int g = ++gen;
        enCours = true;
        liste.removeAllViews();
        verdict.setText("Analyse…");
        verdict.setTextColor(Ui.TEXTE);
        explication.setText("");
        bouton.setText("Analyse en cours…");
        bouton.setBackground(Ui.fond(ctx, 0xFF475569, 12, 0));
        new Thread(() -> analyser(g), "yiwalo-dns").start();
    }

    /**
     * Lit la configuration réelle du réseau : DNS imposés par le tunnel, DNS des réseaux de
     * l'opérateur, route par défaut. Aucun accès Internet : résultat immédiat et fiable, même
     * si l'application elle-même est exclue du tunnel.
     */
    private void analyser(final int g) {
        String v;
        int c;
        String e;
        final List<String[]> lignes = new ArrayList<>();
        try {
            final boolean vpn = "CONNECTE".equals(SuiviVpn.etat().name());
            ConnectivityManager cm = (ConnectivityManager) ctx.getSystemService(
                    Context.CONNECTIVITY_SERVICE);

            LinkProperties lpVpn = null;
            TreeSet<String> dnsVpn = new TreeSet<>();
            TreeSet<String> dnsOperateur = new TreeSet<>();
            boolean routeDefaut = false;
            boolean dnsPrive = false;
            for (Network n : cm.getAllNetworks()) {
                NetworkCapabilities nc = cm.getNetworkCapabilities(n);
                LinkProperties lp = cm.getLinkProperties(n);
                if (nc == null || lp == null) continue;
                if (nc.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) {
                    lpVpn = lp;
                    for (InetAddress d : lp.getDnsServers()) dnsVpn.add(d.getHostAddress());
                    for (RouteInfo r : lp.getRoutes()) {
                        if (r.isDefaultRoute()) routeDefaut = true;
                    }
                } else if (nc.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)) {
                    for (InetAddress d : lp.getDnsServers()) dnsOperateur.add(d.getHostAddress());
                }
            }
            if (lpVpn != null && Build.VERSION.SDK_INT >= 28) {
                dnsPrive = lpVpn.isPrivateDnsActive();
            }
            if (g != gen) return;

            lignes.add(new String[]{"Tunnel", vpn ? "Connecté" : "Non connecté"});
            if (lpVpn != null) {
                lignes.add(new String[]{"DNS utilisés par tes applications",
                        dnsVpn.isEmpty() ? "Aucun (DNS de l’opérateur)" : decrire(dnsVpn)});
            }
            if (!dnsOperateur.isEmpty()) {
                lignes.add(new String[]{"DNS de l’opérateur", decrire(dnsOperateur)});
            }
            if (lpVpn != null) {
                lignes.add(new String[]{"Trafic",
                        routeDefaut ? "Entièrement dans le tunnel" : "Partiellement hors tunnel"});
                if (dnsPrive) lignes.add(new String[]{"DNS privé", "Actif"});
            }

            boolean commun = false;
            for (String r : dnsVpn) {
                if (dnsOperateur.contains(r)) commun = true;
            }

            if (!vpn || lpVpn == null) {
                v = "Tunnel non connecté";
                c = Ui.ORANGE;
                e = "Connecte le tunnel puis relance le test. Pour l’instant, tes requêtes DNS "
                        + "passent par ton opérateur.";
            } else if (dnsVpn.isEmpty() || commun) {
                v = "Fuite DNS détectée";
                c = Ui.ROUGE;
                e = "Tes requêtes DNS passent par le serveur de ton opérateur au lieu du tunnel.";
            } else if (!routeDefaut) {
                v = "Protection partielle";
                c = Ui.ORANGE;
                e = "Une partie du trafic ne passe pas par le tunnel : des requêtes DNS "
                        + "peuvent en sortir.";
            } else {
                v = "DNS protégé";
                c = Ui.VERT;
                e = "Tes requêtes DNS passent par le tunnel et n’utilisent pas le serveur de "
                        + "ton opérateur.";
            }
        } catch (RuntimeException ex) {
            v = "Test impossible";
            c = Ui.ORANGE;
            e = "L’état du réseau n’a pas pu être lu.";
        }
        final String vF = v;
        final String eF = e;
        final int cF = c;
        h.post(() -> {
            if (g != gen) return;
            enCours = false;
            verdict.setText(vF);
            verdict.setTextColor(cF);
            explication.setText(eF);
            afficher(lignes);
            bouton.setText("Relancer le test");
            bouton.setBackground(Ui.fond(ctx, Ui.BLEU, 12, 0));
        });
    }

    private static String decrire(TreeSet<String> ips) {
        StringBuilder sb = new StringBuilder();
        int n = 0;
        for (String ip : ips) {
            if (n++ >= 3) break;
            if (sb.length() > 0) sb.append("\n");
            sb.append(ip);
            String nom = fournisseur(ip);
            if (!nom.isEmpty()) sb.append(" (").append(nom).append(")");
        }
        return sb.toString();
    }

    private static String fournisseur(String ip) {
        if (ip.equals("1.1.1.1") || ip.equals("1.0.0.1")) return "Cloudflare";
        if (ip.equals("8.8.8.8") || ip.equals("8.8.4.4")) return "Google";
        if (ip.equals("9.9.9.9") || ip.equals("149.112.112.112")) return "Quad9";
        if (ip.startsWith("208.67.222.") || ip.startsWith("208.67.220.")) return "OpenDNS";
        return "";
    }

    private void afficher(List<String[]> lignes) {
        liste.removeAllViews();
        for (int i = 0; i < lignes.size(); i++) {
            LinearLayout bloc = new LinearLayout(ctx);
            bloc.setOrientation(VERTICAL);
            bloc.setPadding(0, Ui.dp(ctx, 10), 0, Ui.dp(ctx, 10));
            bloc.addView(Ui.texte(ctx, lignes.get(i)[0], 12f, Ui.DISCRET, false));
            bloc.addView(Ui.texte(ctx, lignes.get(i)[1], 15f, Ui.TEXTE, true));
            if (i > 0) liste.addView(Ui.separateur(ctx));
            liste.addView(bloc);
        }
    }

    @Override protected void onDetachedFromWindow() {
        gen++;
        super.onDetachedFromWindow();
    }
}
