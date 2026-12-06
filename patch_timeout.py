import re, shutil, sys
f = "app/src/main/java/com/yiwalo/tunnel/vpn/YiwaloVpnService.java"
s = open(f, encoding="utf-8").read()

def sub(pat, rep, label):
    global s
    s, n = re.subn(pat, rep, s)
    if n != 1:
        sys.exit("ECHEC " + label + " : " + str(n) + " correspondance(s), rien modifié")

sub(r"slowMode \? 20000 : 6000",
    "slowMode ? 20000 : 9000", "delai")
sub(r"long f = tester\(r, SONDES\[0\], 8000\);",
    "long f = tester(r, SONDES[0], 9000);\n"
    "                        if (f < 0 && !arret && SONDES.length > 1) {\n"
    "                            f = tester(r, SONDES[1], 9000);\n"
    "                        }", "neuve")
sub(r"neuvesEchecs\+\+;\s*Journal\.pingTimeout\(causeSonde\);",
    "neuvesEchecs++;\n"
    "                            if (neuvesEchecs >= 2) {\n"
    "                                Journal.pingTimeout(causeSonde);\n"
    "                            }", "journal-neuve")
sub(r"(?<![A-Za-z])echecs\+\+;\s*Journal\.pingTimeout\(causeSonde\);",
    "echecs++;\n"
    "                if (echecs >= 2) {\n"
    "                    Journal.pingTimeout(causeSonde);\n"
    "                }", "journal-ping")
sub(r"(catch \(java\.net\.SocketTimeoutException e\) \{\s*fermerSonde\(\);)",
    r"\1\n                if (reutilisee && essai == 0) {\n"
    r"                    continue;\n                }", "reessai")

shutil.copy(f, f + ".avant_timeout")
open(f, "w", encoding="utf-8").write(s)
print("OK : patch appliqué (sauvegarde .avant_timeout)")
