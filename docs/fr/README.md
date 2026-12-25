<div align="center">

<img src="../images/logo.svg" width="112" alt="Logo de Chud Music">

# Chud Music More

**Chud Music pour Android.**

[![Dernière version](https://img.shields.io/github/v/release/BigFatDeuce/Chud-Music-More?label=version&color=c6ff2e&labelColor=101216)](https://github.com/BigFatDeuce/Chud-Music-More/releases/latest)
![Android](https://img.shields.io/badge/Android-8.0%2B-3ddc84?labelColor=101216)
[![GPL-3.0](https://img.shields.io/badge/licence-GPL--3.0--or--later-ffb21f?labelColor=101216)](../../LICENSE)

[**Télécharger**](https://github.com/BigFatDeuce/Chud-Music-More/releases/latest) · [English](../../README.md) · [PC : Chud Music](https://github.com/BigFatDeuce/Chud-Music)

</div>

Le lecteur de musique Chud Music, version téléphone. Il lit votre musique là où elle est :

- **sur le téléphone** : MP3, FLAC, M4A/AAC, OGG/Opus, WAV ;
- **sur le réseau local** : partages **SMB** (PC Windows, NAS, Samba) et **WebDAV** (Nextcloud…), lus à distance, sans copie ;
  un bouton **Chercher sur le réseau** trouve les serveurs et liste leurs partages, ou collez l'adresse (`\\nas\Musique`, `smb://…`) ;
- **sur YouTube Music**, sans publicité et sans compte Google ;
- **à la radio** : des milliers de radios en ligne (annuaire libre Radio Browser).

Les playlists s'échangent dans les deux sens avec **[Chud Music pour PC](https://github.com/BigFatDeuce/Chud-Music)**
(Windows et Linux ; JSON, M3U, M3U8).

> Chud Music ne modifie ni ne supprime jamais vos fichiers musicaux, sur le téléphone comme sur le réseau.

## Fonctions

- Accueil : écoutés récemment, **Au hasard** (un tirage que l'on peut relancer), playlists, ajouts récents ; chaque section se masque, un morceau ou un album s'en retire.
- Bibliothèque : titres, albums, artistes, recherche.
- Lecteur : file d'attente, aléatoire, répétition, égaliseur 10 bandes avec préréglages, spectre animé, paroles synchronisées (celles de vos fichiers d'abord, sinon LRCLIB).
- Fiche du morceau : format, débit, vos écoutes, et des liens sur l'artiste (YouTube Music, Wikipedia, Grokipedia, Last.fm, Discogs).
- Playlists : recherche, tri, doublons (la meilleure copie reste), remplacement des morceaux YouTube Music par vos fichiers.
- Pochettes manquantes trouvées sur Deezer et iTunes, gardées dans l'application, jamais écrites dans vos fichiers.
- Playlists intelligentes : jamais écoutés, redécouverte, ajouts récents, les plus écoutés, ou vos règles, exclusions, ordre et taille.
- Albums sans blanc, fondu enchaîné, normalisation du volume (ReplayGain, R128 ou mesure) et minuterie d'endormissement.
- Plusieurs partages à la fois, très grandes bibliothèques, lecture et analyse qui reprennent seules après une coupure.
- Votre image sur une playlist.
- Les fichiers déplacés sur un partage, ou renumérotés par Android sur un nouveau téléphone, gardent leur place dans les playlists et leur nombre d'écoutes.
- Analyse en pause pour un partage réseau qui n'a pas changé.
- YouTube Music : recherche avec suggestions, pages album et artiste, « Démarrer le mix », partage d'un lien YouTube vers l'application.
- Radio : populaires, genres, pays, favoris, écoutées récemment.
- Statistiques d'écoute : temps, séries, heures et jours, morceaux, artistes, albums et radios préférés.
- Deux skins : **Chud Nocturne** (sombre) et **Platine** (clair), ou selon le thème du téléphone.
- Interface en français (anglais disponible ; prête pour d'autres langues).
- Mises à jour depuis l'application, avec votre accord.
- Contrôles dans la notification, sur l'écran verrouillé, au casque Bluetooth ; navigation pour Android Auto.
- À la voix : comprend « joue … sur Chud Music », dans votre bibliothèque d'abord, sinon sur YouTube Music.

## Installation

Android 8.0 ou plus récent. Téléchargez `ChudMusic-<version>.apk` sur la
[page des versions](https://github.com/BigFatDeuce/Chud-Music-More/releases), ouvrez-le et
autorisez l'installation quand Android le demande. Les versions suivantes s'installent depuis
**Paramètres › Mises à jour**.

## Documentation

- [Guide d'utilisation](GUIDE.md)
- [Échanger les playlists avec le PC](ECHANGE-PC.md)
- [Compiler, signer et publier une version](COMPILER-ET-PUBLIER.md)
- [Tests effectués et limites connues](TESTS.md)

## Licence

© 2026 BigFatDeuce. Le code est un logiciel libre sous licence **GPL-3.0 ou ultérieure**
(GPL-3.0-or-later, voir [LICENSE](../../LICENSE)). Les composants tiers gardent leur propre licence :
leurs textes se trouvent dans [licenses/](../../licenses/) et dans l'application
(**Paramètres › Licences**).

Ce dépôt contient le code source complet. Chaque version porte aussi le code source de cette version,
sous la forme `ChudMusic-<version>-sources.zip`.

Chud Music n'est affilié ni à YouTube ni à Google. Les morceaux de YouTube Music sont lus en
direct, jamais téléchargés.
