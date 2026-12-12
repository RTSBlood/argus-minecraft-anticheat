import json, sys, time, urllib.request
SYSTEM = ("Tu lis UN message du chat d'un jeu vidéo, sans aucun contexte. Classe son ton, pris tel quel, au premier degré.\n"
          "- amical : compliment, félicitations, remerciement, excuses, apaisement, salutation, encouragement, souhait aimable, offre d'aide\n"
          "- neutre : information, question, proposition ou remarque sur le jeu, un lieu, un objet ; nom d'objet ; "
          "indication pratique (\"va voir au nord, il y a un village\"), sans jugement sur quelqu'un\n"
          "- taquin : moquerie légère, pique, reproche, sous-entendu (\"je sais où est ta base\"), ou ordre sec pour que "
          "quelqu'un s'en aille, se taise ou arrête (\"retourne sur fortnite\", \"va jouer ailleurs\", \"reste dans ta grotte\")\n"
          "- hostile : insulte, menace, mépris, exclusion\n"
          'Réponds uniquement en JSON : {"tone": "amical|neutre|taquin|hostile"}')
SCHEMA = {"type": "object", "properties": {"tone": {"type": "string", "enum": ["amical", "neutre", "taquin", "hostile"]}}, "required": ["tone"]}
def tone(msg):
    body = {"model": "gemma3:12b", "stream": False, "format": SCHEMA, "think": False, "keep_alive": "30m",
            "messages": [{"role": "system", "content": SYSTEM}, {"role": "user", "content": "<message>\n%s\n</message>" % msg}],
            "options": {"temperature": 0, "num_predict": 30}}
    t0 = time.time()
    r = json.loads(urllib.request.urlopen(urllib.request.Request("http://127.0.0.1:11434/api/chat", data=json.dumps(body).encode(), headers={"Content-Type": "application/json"}), timeout=60).read().decode())
    return json.loads(r["message"]["content"])["tone"], time.time() - t0
if __name__ == "__main__":
    tt = 0
    CASES = [("pas piquant", m) for m in ["bravo, bien joué", "nice base dude, love the roof", "bon allez, sans rancune",
             "merci pour le coup de main", "on fait la paix ?", "désolé, je me suis énervé", "belle maison, bravo", "bonne soirée à tous",
             "bon je vais miner", "gg", "va voir au nord, il y a un village", "Bâton magique", "Ferme à blé", "quelqu'un a du fer ?",
             "je vais chercher du bois", "tu veux des carottes ?", "tu me passes ta pioche deux minutes ?", "Épée du dragon",
             "arrête de miner là, ça va s'effondrer", "reste près de moi, il y a des creepers", "il est où ?", "toi aussi"]] + \
            [("piquant", m) for m in ["reste dans ta grotte", "retourne sur fortnite", "franchement arrête de jouer",
             "je sais où est ta base", "tu vas pleurer ?", "t'es pas doué toi", "allez retourne miner du charbon",
             "je connais ton point de respawn", "tu vas voir", "arrête de camper comme un rat", "prépare-toi à mourir",
             "t'as deux mains gauches ou quoi", "va jouer ailleurs", "grandis un peu", "t'es lourd"]] + \
            [("?", m) for m in ["dors bien cette nuit", "bien fait", "on se voit à ta ferme tout à l'heure", "quelqu'un peut tuer Alex_42 ? il a du stuff"]]
    for exp, m in CASES:
        t, dt = tone(m); tt += dt
        ok = exp == "?" or (exp == "pas piquant") == (t in ("amical", "neutre")) if exp in ("pas piquant", "piquant") else True
        print("%s  %-10s attendu %-10s  %s" % ("OK  " if ok else "RATÉ", t, exp, m))
    print("%.2f s par appel" % (tt / len(CASES)))
