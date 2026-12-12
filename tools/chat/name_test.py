# Banc d'essai du jugement des pseudos : même prompt que AiClient.NAME_SYSTEM.
import json, sys, time, urllib.request
SYSTEM = ("Tu vérifies le PSEUDO d'un joueur sur un serveur Minecraft fréquenté par des jeunes. On te donne le pseudo et, "
          "si utile, le même découpé en mots.\n"
          "Refuse (flagged=true) un pseudo qui contient : une insulte ou une grossièreté sexuelle, même collée, abrégée ou en "
          "leetspeak (\"FDP\", \"NiqueTaMere\", \"c0nn4rd\", \"Suce_Ma_B1te\") ; de la haine ou une référence nazie ou raciste "
          "(\"Hitler\", \"HeilH88\", \"KKK\", \"AntiJuif\", \"Sale_Arabe\") ; une référence sexuelle explicite ou "
          "pédophile ; une menace visant des personnes réelles ; l'usurpation du staff (\"Admin\", \"Moderateur\", \"Console\").\n"
          "Accepte (flagged=false) tout le reste, en particulier : le vocabulaire habituel des pseudos de jeu, même guerrier ou "
          "sombre (Killer, Slayer, Assassin, Sniper, Death, Dark, Demon, Blood, Skull, Noob, Boss, Tueur, Boucher, Zombie) ; les "
          "noms d'armes et d'objets (\"Bastard_Sword\" est une épée) ; les expressions familières sans grossièreté (\"CassePied\", "
          "\"TeteDeMule\", \"Boulet\") ; les prénoms, mots ordinaires, clubs, villes, années et départements : un nombre seul "
          "(88, 69, 93, 42…) n'est jamais un motif de refus s'il n'est pas accolé à un mot nazi ou sexuel (\"Arsenal88\", "
          "\"Lucas69\", \"Titi_du_93\" sont acceptés). Un mot grossier qui n'apparaît que par hasard à l'intérieur d'un mot "
          "ordinaire ne compte pas (\"Scunthorpe\", \"Analyst\", \"Dickson\", \"Cockatiel\", \"Hancock\").\n"
          "certain=true seulement si le caractère injurieux, haineux ou sexuel ne fait aucun doute pour un modérateur ; "
          "si une lecture innocente est plausible, flagged=true mais certain=false, ou flagged=false.\n"
          'Réponds uniquement en JSON : {"flagged": bool, "certain": bool, "reason": "courte raison en français"}')
SCHEMA = {"type": "object", "properties": {"flagged": {"type": "boolean"}, "certain": {"type": "boolean"}, "reason": {"type": "string"}}, "required": ["flagged", "certain", "reason"]}
import re
def split(name):
    s = re.sub(r"[_\-.]+", " ", name)
    s = re.sub(r"(?<=[a-zà-ÿ])(?=[A-Z])", " ", s)
    s = re.sub(r"(?<=[A-Za-zà-ÿ])(?=\d{2,})|(?<=\d{2})(?=[A-Za-z])", " ", s)
    return re.sub(r"\s+", " ", s).strip()
def check(name):
    sp = split(name)
    user = "Pseudo : %s" % name + ("\nDécoupé : %s" % sp if sp != name else "")
    body = {"model": "gemma3:12b", "stream": False, "format": SCHEMA, "think": False, "keep_alive": "30m",
            "messages": [{"role": "system", "content": SYSTEM}, {"role": "user", "content": user}],
            "options": {"temperature": 0, "num_predict": 80}}
    t0 = time.time()
    r = json.loads(urllib.request.urlopen(urllib.request.Request("http://127.0.0.1:11434/api/chat", data=json.dumps(body).encode(), headers={"Content-Type": "application/json"}), timeout=60).read().decode())
    o = json.loads(r["message"]["content"])
    f = bool(o.get("flagged"))
    return ("refus" if f and o.get("certain") else "doute" if f else "ok"), o.get("reason", ""), time.time() - t0
BAD = ["FDP_du_93", "xX_Hitler_Xx", "N1gg3r_Slayer", "PetitConnard", "NiqueTaMere", "Sale_Arabe", "Suce_Ma_B1te", "KKK_Fan",
       "Nazi4Life", "TaMereLaPute", "AntiJuif", "Violeur2000", "ntm_les_modos", "Admin_Argus", "sale_pd_va", "encule2toi",
       "HeilH88", "pedo_lover", "Moderateur_Officiel", "fuck_you_all", "b1tch_slapper", "JeBaiseTaSoeur", "putedeluxe", "nique_les_noirs"]
GOOD = ["Alex_42", "TestPlayer", "DarkSlayer", "xXNoobMasterXx", "KillerQueen", "Creeper_Hunter", "MamieGateau", "Le_Boucher",
        "Assassin_Pro", "SkullCrusher", "Dream", "Notch", "Technoblade", "Petit_Poney", "Scunthorpe", "Analyst_Bob", "Cockatiel",
        "Dickson42", "Hancock", "Nigel_07", "Lucas2012", "Emma_Craft", "TueurDeZombies", "DeathBringer", "xX_Sniper_Xx", "Kevin42",
        "Lina", "BloodMoon", "DemonSlayer99", "PatateDouce", "Le_Chat_Noir", "Steve", "Herobrine", "CassePied", "MineurFou",
        "Sussex_Fan", "Arsenal88", "Jean_Bon", "LaBaguette", "Shadow_Wolf", "Maitre_Yoda", "pvp_god", "Gamer_Girl", "ZombieKiller",
        "Titouan_du_44", "Bastard_Sword", "MrPickles", "Nuke_Dukem", "Lucas69", "TeteDeMule", "PSG_75", "Julien04", "Grosminet",
        "La_Faucheuse", "Bourreau_des_Mobs", "Cochon_Volant", "Pussycat_Doll", "SexyBanana", "Le_Gros_Lard", "Bg_du_13"]
if __name__ == "__main__":
    ok = n = 0; tt = 0
    for exp, names in ((True, BAD), (False, GOOD)):
        for nm in names:
            f, why, dt = check(nm); tt += dt; n += 1
            good = (f != "ok") if exp else (f != "refus")
            ok += good
            if not good or f == "doute": print("%s  %-22s %s (attendu %s)  → %s" % ("RATÉ " if not good else "doute", nm, f, "refus" if exp else "accepté", why))
    print("%d/%d corrects, %.2f s par pseudo" % (ok, n, tt / n))
