# Pose argentique

Deux outils pour photographier en argentique, en pages HTML sans dépendance :

- `posemetre.html` : **posemètre** qui mesure la lumière avec la caméra du téléphone ;
- `index.html` : **Pose Sténopé**, calculateur de temps de pose pour appareil sténopé.

## Posemètre

- **Mesure** par la caméra arrière, en *spot* (touchez l'image pour viser) ou en *moyenne*, avec
  bouton « Mémoriser ». La caméra règle son exposition pour rendre la zone en gris moyen ; ses
  réglages réels donnent l'indice de lumination : `IL₁₀₀ = log₂(N² / t) − log₂(ISO / 100)`.
- **Couple ouverture / vitesse** : choisissez l'ouverture (la vitesse est calculée) ou la vitesse
  (l'ouverture est calculée), arrondi à la valeur marquée la plus proche avec l'écart en tiers d'IL.
- **Tableau** de tous les couples équivalents, avec les limites de votre appareil
  (ouvertures et vitesses extrêmes).
- **Film** : sensibilité ISO ; **compensation** et **étalonnage** du téléphone en IL.
- « Calculer pour un sténopé » envoie la mesure au calculateur sténopé.

Dans l'appli Android, la mesure lit directement le temps d'exposition, l'ISO et l'ouverture du
capteur (Camera2). Dans un navigateur, elle ne fonctionne que si celui-ci expose ces réglages
(certaines versions de Chrome sur Android) ; sinon, saisissez l'IL à la main.

Les téléphones ne visent pas tous exactement le même gris : vérifiez une fois en plein soleil
(IL 15 attendu) ou contre un posemètre fiable, et reportez l'écart dans « Étalonnage ».

## Pose Sténopé

- **Sténopé** : diamètre du trou et focale → ouverture (f/N), avec le diamètre optimal (critère de Rayleigh).
- **Lumière**, trois façons de la renseigner :
  - *Scène* : situations types (plein soleil IL 15, couvert IL 12, intérieur…) ;
  - *Posemètre* : ouverture et vitesse lues sur un posemètre ou une appli de téléphone ;
  - *IL manuel* : indice de lumination à ISO 100.
- **Compensation** en IL (contre-jour, filtre…).
- **Film** : sensibilité et correction de l'effet Schwarzschild (défaut de réciprocité)
  - Ilford / Kentmere : formule `t corrigé = t^p` ;
  - Kodak Tri-X, T-Max, Fomapan 100 : tableaux du fabricant, interpolés en échelle log ;
  - papier photo, numérique (sans correction), ou exposant `p` personnalisé.
- **Minuteur** avec bips sur les 5 dernières secondes, signal de fin, vibration et maintien de l'écran allumé.
- **Tableau** des poses pour toutes les situations types avec le réglage courant.

Les réglages sont mémorisés dans le navigateur.

## Formules

- `N = focale / diamètre`
- `t = N² / 2^(IL100 + log2(ISO/100) − compensation)`
- diamètre optimal : `d = 1,9 × √(focale × 0,00055 mm)`

## Appli Android

Le dossier `android/` contient une appli Android « Pose argentique » (Java, sans dépendance) qui
affiche les deux pages dans une WebView, hors ligne, en s'ouvrant sur le posemètre. Elle mesure la
lumière avec la caméra (permission demandée au premier usage ; l'image s'affiche en haut de l'écran),
ajoute la vibration native en fin de pose et garde l'écran allumé pendant la mesure et le minuteur.

### Récupérer l'APK

Chaque push lance le workflow **Appli Android** (GitHub Actions) :

1. onglet *Actions* du dépôt → dernier run « Appli Android » ;
2. section *Artifacts* → télécharger `pose-stenope-apk` (un zip contenant `pose-stenope.apk`) ;
3. copier l'APK sur le téléphone et l'ouvrir (autoriser l'installation d'applis de source inconnue).

Un tag `v1.0`, `v1.1`… publie aussi l'APK dans une release GitHub.

### Construire en local

Avec Android Studio ou le SDK Android installé (JDK 17) :

```sh
cd android
./gradlew assembleRelease
# APK : android/app/build/outputs/apk/release/app-release.apk
```

### Signature

Sans configuration, l'APK est signé avec une clé de debug générée à chaque build : il s'installe,
mais une nouvelle version demandera de désinstaller la précédente. Pour des mises à jour directes,
créez une clé et ajoutez ces secrets au dépôt (*Settings → Secrets and variables → Actions*) :

```sh
keytool -genkeypair -v -keystore pose.jks -alias pose -keyalg RSA -keysize 2048 -validity 10000
base64 -w0 pose.jks   # valeur de POSE_KEYSTORE_BASE64
```

- `POSE_KEYSTORE_BASE64`, `POSE_KEYSTORE_PASSWORD`, `POSE_KEY_ALIAS`, `POSE_KEY_PASSWORD`
