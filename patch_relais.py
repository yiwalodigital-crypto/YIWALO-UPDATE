import re, shutil, sys
f = "app/src/main/java/com/yiwalo/tunnel/vpn/RelaisTls.java"
s = open(f, encoding="utf-8").read()

def sub(pat, rep, label):
    global s
    s, n = re.subn(pat, lambda m: rep, s)
    if n != 1:
        sys.exit("ECHEC " + label + " : " + str(n) + " correspondance(s), rien modifié")

sub(r"private static final Semaphore SLOTS = new Semaphore\(64, true\);",
    "private static final Semaphore SLOTS = new Semaphore(64, true);\n"
    "    private static final Semaphore POIGNEES = new Semaphore(4, true);\n"
    "    private static volatile long pauseJusqua = 0;", "champs")

sub(r"private static SSLSocket ouvrirTls\(String ip, int port, String sni, int gen\) \{",
    "private static SSLSocket ouvrirTls(String ip, int port, String sni, int gen) {\n"
    "        boolean pris = false;\n"
    "        try {\n"
    "            long attente = pauseJusqua - System.currentTimeMillis();\n"
    "            if (attente > 0) {\n"
    "                Thread.sleep(Math.min(attente, 3000));\n"
    "            }\n"
    "            pris = POIGNEES.tryAcquire(20, java.util.concurrent.TimeUnit.SECONDS);\n"
    "            SSLSocket t = ouvrirTlsBrut(ip, port, sni, gen);\n"
    "            if (t == null) {\n"
    "                pauseJusqua = System.currentTimeMillis() + 1500;\n"
    "            }\n"
    "            return t;\n"
    "        } catch (InterruptedException e) {\n"
    "            return null;\n"
    "        } finally {\n"
    "            if (pris) {\n"
    "                POIGNEES.release();\n"
    "            }\n"
    "        }\n"
    "    }\n\n"
    "    private static SSLSocket ouvrirTlsBrut(String ip, int port, String sni, int gen) {",
    "wrapper")

sub(r"derniereErreurTls = e;",
    "derniereErreurTls = e;\n"
    "                try {\n"
    "                    Thread.sleep(800);\n"
    "                } catch (InterruptedException ie) {\n"
    "                    return null;\n"
    "                }", "pause-essai")

shutil.copy(f, f + ".avant_pause")
open(f, "w", encoding="utf-8").write(s)
print("OK : patch appliqué (sauvegarde .avant_pause)")
