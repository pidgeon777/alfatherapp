# Ricerca nel drawer — integrazione Android

Il tap esplicito sulla lente dà focus e apre la tastiera una volta. Back dai pannelli conserva il campo e la query ma non il focus. Le undici viste condividono `rememberLoadedResults`, la ricerca remota cancellabile e il catalogo filtrato. Lente distingue i conteggi della finestra locale e delle chat remote; l’anteprima remota non è una posizione nel testo.

La selezione locale verifica proprietario, profilo, sessione, generazione, ruolo, ID riga e testo, poi posiziona la parola già in memoria. I prefissi fisici dello storico sono condivisi con l’ancoraggio del prepend; il salto non richiede pagine né riapre la chat. I figli storici restano in sola lettura anche se individuati da una ricerca.

## Contratto verificato

Agent `b200f5bc60e31588ba2cb60e288029c4a54ba5fa`, `hermes_cli/web_routers/sessions.py:286–463,790–847`. `/api/sessions/search` deduplica per lineage, restituisce la sessione navigabile, il profilo e metadati/spezzone. `role` distingue il ramo FTS da titolo/ID; il testo marcato da solo non prova una riga. Non ci sono `message_id`, intervallo o cursore per quel match. `messages/around` accetta solo un **prompt** con ID verificato: non è una ricerca di occorrenze. L'app non chiama `around`, timeline o scansioni delle pagine per risolvere snippet. Il profilo remoto è quello interrogato; la lista dei titoli può aggregare più profili.

Target locali: fino a 80 risultati sui soli messaggi già in memoria, da 2 unità UTF-16 dopo trim. Testo utente e paragrafi Markdown ordinari, con la stessa libreria usata dal renderer; al momento del disegno si ricontrolla il testo annotato prima di colorare il range semiaperto. URL non resi, markup, tool, parti speciali (tabelle, codice a blocchi, immagini, formule) e identità ambigue non sono destinazioni promesse. Il salto usa la misura della parola, non il primo match della bolla, e un'evidenziazione statica breve senza animazioni. Stato lettura locale e preferiti restano di proprietà del catalogo esistente.
