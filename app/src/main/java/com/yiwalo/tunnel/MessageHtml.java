package com.yiwalo.tunnel;

import android.app.AlertDialog;
import android.content.Context;
import android.text.Html;
import android.text.Spanned;
import android.text.method.LinkMovementMethod;
import android.widget.ScrollView;
import android.widget.TextView;

/**
 * Affiche le « message pour les utilisateurs » d'une configuration partagée.
 * Le message peut contenir du HTML (b, i, u, a, br, p, h1-h6, font, ul/li, span...).
 */
public final class MessageHtml {

    private MessageHtml() {
    }

    /** Convertit le message (texte ou HTML) en texte stylé. */
    public static Spanned versSpanned(String message) {
        String m = message == null ? "" : message.trim();
        // pas d'images distantes : on les retire
        m = m.replaceAll("(?is)<img[^>]*>", "");
        // un message sans balise de structure garde ses retours à la ligne
        if (!m.matches("(?is).*<\\s*(br|p|div|li|ul|ol|h[1-6])[\\s/>].*")) {
            m = m.replace("\r\n", "\n").replace("\n", "<br>");
        }
        return Html.fromHtml(m, Html.FROM_HTML_MODE_COMPACT);
    }

    /** Durée au format « 29j 12h 48min 20s » (les unités vides en tête sont omises). */
    public static String duree(long ms) {
        long s = Math.max(0, ms / 1000L);
        long j = s / 86400L, h = (s % 86400L) / 3600L, m = (s % 3600L) / 60L, sec = s % 60L;
        StringBuilder b = new StringBuilder();
        if (j > 0) b.append(j).append("j ");
        if (j > 0 || h > 0) b.append(h).append("h ");
        if (j > 0 || h > 0 || m > 0) b.append(m).append("min ");
        b.append(sec).append("s");
        return b.toString();
    }

    /** Bloc « temps restant » : grand et en couleur (vert > 3 j, orange > 24 h, rouge ensuite). */
    public static String blocTemps(long expireLe, boolean essai) {
        if (expireLe <= 0) return "";
        long reste = expireLe - System.currentTimeMillis();
        String titre = essai ? "ESSAI GRATUIT" : "ABONNEMENT";
        if (reste <= 0) {
            return "<b><font color=\"#F87171\">" + titre + " EXPIRÉ</font></b><br>"
                    + "<small>Expiré le " + PartageConfig.formater(expireLe) + "</small><br><br>";
        }
        String couleur = reste > 3 * 86400000L ? "#4ADE80"
                : reste > 86400000L ? "#FBBF24" : "#F87171";
        return "<small>" + titre + " · TEMPS RESTANT</small><br>"
                + "<big><big><b><font color=\"" + couleur + "\">" + duree(reste)
                + "</font></b></big></big><br>"
                + "<small>Expire le " + PartageConfig.formater(expireLe) + "</small><br><br>";
    }

    /** Bloc de temps coloré suivi du message de la configuration. */
    public static Spanned composer(long expireLe, boolean essai, String message) {
        android.text.SpannableStringBuilder sb = new android.text.SpannableStringBuilder();
        if (expireLe > 0) {
            sb.append(Html.fromHtml(blocTemps(expireLe, essai), Html.FROM_HTML_MODE_COMPACT));
        }
        if (message != null && !message.trim().isEmpty()) {
            sb.append(versSpanned(message));
        }
        return sb;
    }

    public static void afficher(Context ctx, String titre, String info, String message,
            int texteBouton) {
        afficher(ctx, titre, info, message, texteBouton, 0, false);
    }

    /**
     * Boîte de dialogue : une ligne d'info (texte brut, traduit), le temps restant en couleur
     * (si la configuration expire), puis le message en HTML. Les liens sont cliquables.
     */
    public static void afficher(Context ctx, String titre, String info, String message,
            int texteBouton, long expireLe, boolean essai) {
        TextView tv = new TextView(ctx);
        int pad = Math.round(20 * ctx.getResources().getDisplayMetrics().density);
        tv.setPadding(pad, pad / 2, pad, 0);
        tv.setTextSize(15f);
        tv.setLinksClickable(true);
        tv.setMovementMethod(LinkMovementMethod.getInstance());

        android.text.SpannableStringBuilder sb = new android.text.SpannableStringBuilder();
        if (info != null && !info.isEmpty()) sb.append(T.t(info));
        if (expireLe > 0) {
            if (sb.length() > 0) sb.append("\n\n");
            sb.append(Html.fromHtml(blocTemps(expireLe, essai), Html.FROM_HTML_MODE_COMPACT));
        }
        if (message != null && !message.trim().isEmpty()) {
            if (sb.length() > 0 && expireLe <= 0) sb.append("\n\n");
            sb.append(versSpanned(message));
        }
        tv.setText(sb);

        ScrollView sv = new ScrollView(ctx);
        sv.addView(tv);
        T.dialogue(new AlertDialog.Builder(ctx)
                .setTitle(T.t(titre))
                .setView(sv)
                .setPositiveButton(texteBouton, null)
                .show());
    }
}
