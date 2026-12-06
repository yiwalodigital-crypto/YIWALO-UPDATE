import re, shutil, sys
f = "app/src/main/java/com/yiwalo/tunnel/vpn/YiwaloVpnService.java"
s = open(f, encoding="utf-8").read()

def sub(pat, rep, label):
    global s
    s, n = re.subn(pat, rep, s)
    if n != 1:
        sys.exit("ECHEC " + label + " : " + str(n) + " correspondance(s), rien modifié")

sub(r"slowMode \? 20000 : 9000", "slowMode ? 40000 : 20000", "delai")
sub(r"slowMode \? 60000L : 15000L", "slowMode ? 90000L : 40000L", "patience")
sub(r"slowMode \? 45000L : 8000L", "slowMode ? 60000L : 20000L", "patience-chgt")
sub(r"tester\(r, SONDES\[0\], 9000\)", "tester(r, SONDES[0], 15000)", "neuve0")
sub(r"tester\(r, SONDES\[1\], 9000\)", "tester(r, SONDES[1], 15000)", "neuve1")
sub(r"if \(echecs >= 2\) \{", "if (echecs >= 1) {", "journal")

shutil.copy(f, f + ".avant_timeout2")
open(f, "w", encoding="utf-8").write(s)
print("OK : patch appliqué (sauvegarde .avant_timeout2)")
