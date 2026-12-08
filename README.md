# Assistant Java API

Serveur Java 25 / Spring Boot 4 pour
[Assistant](https://github.com/tiogars/assistant-react-backend), avec stockage
PostgreSQL et accès limité au compte défini par l'exploitant.

[Dépôt](https://github.com/tiogars/assistant-java-api) ·
[Spécifications](https://docs.assistant.tiogars.fr/)

## Démarrer avec l'image GitHub

L'image `ghcr.io/tiogars/assistant-java-api` se déploie avec Docker Compose et
PostgreSQL. Le paramétrage Docker (`docker-compose.yml`, `.env.example`,
commandes d'exploitation et de sauvegarde) est isolé dans le dépôt privé
[`assistant-docker`](https://github.com/tiogars/assistant-docker).

Le serveur exige `APP_ADMIN_USERNAME`, `APP_ADMIN_PASSWORD`, `APP_JWT_SECRET`
et `SPRING_DATASOURCE_PASSWORD`, sans valeur par défaut. Un fichier `.env` local
reste utilisable pour le lancement depuis VS Code ; il est ignoré par Git et
exclu de l'image.

## Brancher l'interface

L'image API n'embarque pas l'interface React. Dans le dépôt
[`assistant-react-backend`](https://github.com/tiogars/assistant-react-backend),
activer le mode connecté et le proxy local :

```powershell
$env:VITE_API_BASE_URL = '/api/v1'
$env:API_PROXY_TARGET = 'http://127.0.0.1:8080'
pnpm dev
```

Ouvrir `http://localhost:5173/`. Le mode connecté exige
une connexion avant d'afficher les données métier. Il n'enregistre ni mot de
passe ni jeton dans `localStorage`. Les écritures sont confirmées après
persistance ; les conflits entre onglets ne sont pas écrasés silencieusement.

Le client est connecté et exige une authentification par défaut. Une API absente
produit une erreur, jamais un repli automatique sur des données locales. Le mode
autonome est réservé à une compilation explicitement marquée
`VITE_DEMO_MODE=true` : il n'accède pas au serveur et ne doit pas servir de
déploiement métier. Un site GitHub Pages HTTPS ne peut pas utiliser directement
une API HTTP locale. Pour une installation distante, servir le client et `/api`
sous la même origine HTTPS via un reverse proxy et activer les cookies
sécurisés.

Si l'interface et l'API utilisent des origines distinctes, renseigner l'origine
exacte de l'interface dans `APP_CORS_ALLOWED_ORIGINS`. Les prérequêtes CORS
autorisent notamment `PATCH`, utilisé pour les préférences IA du compte et de
l'espace, avec les en-têtes `If-Match` et `X-CSRF-Token`.

## Périmètre et contrat

Le serveur expose désormais l'API par ressource des spécifications, dans une
installation **mono-utilisateur**. Les espaces, relations, révisions, travaux
asynchrones et fichiers sont persistés dans PostgreSQL. Les migrations Flyway
versionnent le schéma `assistant` ; les tables historiques restent dans `public`.

`W` désigne `/api/v1/workspaces/{workspaceId}`. Les listes paginées utilisent
`?limit=20&cursor=…` (maximum 100), avec `{items,next_cursor}` ; le curseur est
signé et lié à l'espace et aux filtres.

| Ressources | Routes principales |
| ---------- | ------------------ |
| Compte | `GET/PATCH /api/v1/me`, `GET /api/v1/me/security-settings` |
| Mistral | `GET/PUT/DELETE /api/v1/me/ai/mistral`, `POST …/test` |
| Sessions | `GET /api/v1/me/sessions`, `DELETE /api/v1/me/sessions/{id}` |
| Espaces | `GET/POST /api/v1/workspaces`, `GET/PATCH W`, `GET W/usage` |
| Membres, consentements | `GET W/members`, `PATCH/DELETE W/members/{id}`, `GET/POST W/consents` |
| Projets | `GET/POST W/projects`, `GET/PATCH/DELETE W/projects/{id}` ; archivage via `PATCH` |
| Classements | `GET/POST W/categories` et `W/tags`, `GET/PATCH/DELETE …/{id}` |
| Notes | `GET/POST W/notes`, `GET/PATCH/DELETE W/notes/{id}`, `GET …/revisions`, `GET …/revisions/{version}`, `POST …/restore-revision` |
| Corbeille, recherche | `GET W/trash`, `POST W/trash/{type}/{id}/restore`, `GET W/search` |
| Discussions | `GET/POST W/conversations`, `GET/PATCH/DELETE W/conversations/{id}`, `GET/POST …/messages` |
| Contexte et citations | `PATCH W/conversations/{id}` avec `context_project_ids`, `GET W/messages/{id}/sources/{index}` |
| Actions rapides, voix | `POST W/messages/{id}/quick-actions`, `GET/POST W/transcriptions`, `DELETE W/transcriptions/{id}` |
| Tâches | `GET/POST W/tasks`, `GET/PATCH/DELETE W/tasks/{id}`, prévisualisation de calendrier et lancement immédiat |
| Exécutions | `GET W/executions`, `GET W/executions/{id}`, flux `GET …/events`, commandes `POST …/cancel` et `…/retry` |
| Propositions | Génération, liste, lecture avec diff, acceptation, rejet, régénération et annulation sous `W/proposals` |
| Notifications | Liste, marquage lu, marquage global et suppression sous `W/notifications` |
| Fichiers | `GET/POST W/files`, `GET/DELETE W/files/{id}`, `PUT …/upload?token=…`, `POST …/complete`, `GET …/content` |
| Artefacts | `GET W/artifacts`, `GET W/artifacts/{id}`, `GET …/download` |
| Confidentialité | `GET/POST /api/v1/me/privacy-requests` et `W/privacy-requests`, `GET …/{id}`, `GET …/{id}/download` |

Les créations et commandes POST métier exigent `Idempotency-Key` : même clé et
même corps pendant 24 h rejouent le résultat, après contrôle des droits ; un
corps différent produit `409 IDEMPOTENCY_CONFLICT`. Les modifications versionnées
exigent `If-Match: "1"` et retournent un nouvel `ETag` : absence `428`,
conflit `412 VERSION_CONFLICT`. Les champs inconnus sont refusés (`422`).
Les erreurs utilisent `application/problem+json` avec `code` et `request_id`.
Un objet absent ou situé dans un autre espace retourne `404`.

Les opérations asynchrones répondent `202` et donnent l'URL de l'exécution
dans `Location`. Consulter son état ou le flux SSE ; `failed` n'est jamais un
résultat simulé. Les événements SSE utilisent `Last-Event-ID` et expirent après
15 minutes (`409 EVENT_CURSOR_EXPIRED`). Une tâche récurrente utilise un fuseau
IANA ; les transitions saisonnières et le rattrapage sont gérés côté serveur.

Le client connecté utilise les ressources relationnelles pour les projets,
notes, révisions, classements et tâches. La reprise de l'ancien état JSON
est explicite : prévisualisation, sélection des espaces cibles et confirmation.
L'import est transactionnel, versionné et rejouable ; les anciennes préparations
restent non envoyées, les tâches importées suspendues. L'état historique est
conservé et ses écritures sont bloquées après import, sans synchronisation parallèle.

Les panneaux web raccordés exposent maintenant les espaces/projets serveur,
la consommation et les membres, les fichiers privés, les propositions et les
exécutions. Les rappels manuels ou planifiés, leurs notifications, les sessions
et l’export du compte sont également utilisables. Voir la
[matrice de conformité et la recette](https://docs.assistant.tiogars.fr/realisation/integration/).

### Session

| Route                      | Résultat                                                                      |
| -------------------------- | ----------------------------------------------------------------------------- |
| `GET /api/v1/auth/csrf`    | Jeton `csrf_token` pour démarrer la connexion                                 |
| `POST /api/v1/auth/login`  | JSON `{username,password}` + `X-CSRF-Token` ; réponse `{username,csrf_token}` |
| `GET /api/v1/me`           | Compte connecté et jeton CSRF courant                                         |
| `POST /api/v1/auth/logout` | `X-CSRF-Token` ; révocation, réponse `204`                                    |
| `POST /api/v1/auth/reauthenticate` | JSON `{password}` ; confirmation récente des opérations sensibles |

Le cookie de session est `HttpOnly`, `SameSite=Lax` et `Secure` sous HTTPS. La
session est stockée dans PostgreSQL, expire après 12 heures d'inactivité ou 7
jours absolus et devient invalide si les identifiants paramétrés changent. Les
JWT des anciennes versions ne donnent plus accès à l'API. Accès anonyme : `401`,
CSRF invalide : `403`, tentatives de connexion limitées : `429`. Le navigateur
doit utiliser `credentials: include` et le jeton de la session courante pour
toute écriture. Le changement d'identifiants demande de recréer le conteneur API
; il ne supprime pas les données métier.

Le client affiche l’identité et une déconnexion textuelle sur desktop/mobile.
La page du compte liste les appareils et permet de révoquer un autre appareil.
Le libellé d’appareil est enregistré à la connexion, pas pendant une lecture de
session : des lectures concurrentes ne doivent pas créer d’attributs JDBC.

Changer le nom du compte crée une nouvelle identité métier ; cela ne transfère
pas les anciens espaces. Pour une simple rotation, changer le mot de passe et
conserver le nom.

L'authentification par identifiant/mot de passe est une dérogation explicite à
la conception OIDC, demandée pour cette installation. Le compte paramétré est le
seul compte de connexion ; les espaces ne sont pas une gestion multi-compte ou
une société avec invitations et rôles.

Une exportation ou suppression sensible exige une connexion ou confirmation du
mot de passe datant de moins de 5 minutes (`403 REAUTHENTICATION_REQUIRED`).

### Activer les discussions Mistral

Le starter `spring-ai-starter-model-mistral-ai` est utilisé par les traitements
textuels. Le serveur construit un `MistralAiChatModel` avec la clé du compte
demandeur (compte d'exécution pour les tâches), au point d'utilisation. Il
n'existe pas de clé Mistral globale ni de repli sur l'ancien fournisseur texte.
La transcription conserve son fournisseur compatible OpenAI séparé.

1. Fournir `APP_AI_ENCRYPTION_KEY` au serveur : Base64 de **32 octets
   aléatoires**, distincte de `APP_JWT_SECRET`, conservée hors de PostgreSQL,
   idéalement dans un coffre de secrets. Sans elle, aucun secret n'est stocké
   en clair ; les discussions IA restent indisponibles.
2. Déployer l'API et le client. Flyway ajoute `mistral_credential` dans le schéma
   `assistant` ; préserver le volume PostgreSQL.
3. Dans **Paramètres → Compte Mistral**, saisir clé et modèle, enregistrer puis
   tester. Le modèle initial est `mistral-small-latest`. Le test liste les
   modèles : il ne transmet aucun message et ne garantit pas les crédits.
4. Activer l'IA pour le compte, l'autoriser dans l'espace serveur et consentir
   à la politique courante. Utiliser **Discussions → Discuter avec Mistral**.
   Les préparations importées restent en lecture seule et ne sont jamais envoyées automatiquement.

Le chat utilise des outils Spring AI bornés, pas un accès SQL fourni au modèle :
recherche et lecture des notes, tâches, messages terminés et PDF associés à ces
notes/messages. Chaque appel revérifie espace, projets, droits, consentement,
budget et annulation. Le projet de la discussion est inclus ; `context_project_ids`
autorise au maximum cinq projets supplémentaires du même espace. Un changement
incrémente `context_version`, annule le travail en cours et rend les propositions
antérieures obsolètes. Les anciens échanges restent visibles mais ne sont plus
transmis, même par recherche dans une autre discussion.

Les citations sont conservées sur le message et rouvertes après contrôle des
droits actuels. Les outils préparent uniquement les opérations `create_note`,
`update_note`, `trash_note`, `create_task` et `update_task`. L'acceptation explicite
réutilise les services métier, versions, révisions et audits ; une tâche créée
reste suspendue. Un travail échoué/annulé ne peut pas faire appliquer sa proposition.
Les documents et métadonnées sont traités comme des données non fiables.

Limites par réponse : 20 messages du contexte courant, six tours, douze appels
d'outils, 96 000 caractères de contexte et 180 secondes au total. Les recherches
renvoient 20 résultats paginés, les lectures 6 000 caractères.
Les blocs complets d'une note ne sont fournis que si leur JSON tient dans
6 000 caractères ; sinon le chat peut lire les extraits mais doit refuser de
remplacer les blocs depuis une lecture incomplète.
L'indexation PDF est locale (workers actifs), sans OCR ni téléchargement d'URL externe :
10 Mio, 200 pages, 500 000 caractères par fichier et 6 000 caractères par page.
Les PDF chiffrés, illisibles, sans texte ou dépassant ces limites produisent une
erreur explicite. Le délai d'extraction est contrôlé entre les pages ; ce n'est
pas une isolation de processus du parseur. Les extraits nécessaires sont envoyés
à Mistral seulement lors d'une demande de chat autorisée.

La clé est chiffrée en AES-256-GCM, avec nonce aléatoire et intégrité liée au
compte. Elle ne figure ni dans les lectures, ni dans les exports applicatifs,
ni dans les audits. `GET /api/v1/me/ai/mistral` expose uniquement les métadonnées.
`PUT` (`{api_key,model}`) et `DELETE` sur la même route exigent `If-Match`,
CSRF et une connexion/confirmation du mot de passe de moins de cinq minutes.
`POST /api/v1/me/ai/mistral/test` exige aussi CSRF et authentification récente.
La version survit à la suppression pour refuser les écritures obsolètes.

Le stockage en base est acceptable **sous ces conditions**, mais un coffre reste
préférable en production. Il ne protège pas contre un serveur applicatif
compromis. Supprimer la clé ici ne la révoque pas chez Mistral ; un appel déjà
engagé peut terminer. Sauvegarder la base et les protections **séparément**.
La rotation contrôlée accepte temporairement l'ancienne protection via
`APP_AI_PREVIOUS_ENCRYPTION_KEY` ; réenregistrer les clés avant de la retirer.
Ne pas changer simplement la protection sans procédure de rotation.

Voir la [spécification](https://docs.assistant.tiogars.fr/produit/specification/mistral/spec/)
et le [guide utilisateur, API et exploitation](https://docs.assistant.tiogars.fr/realisation/mistral/)
pour les données transmises, erreurs, rotation, restauration et limites.

Sans fournisseur, aucune réponse IA n'est inventée. Une requête sans autorisation
ou consentement retourne `403 AI_DISABLED` ; après consentement mais sans
fournisseur, `503 DEPENDENCY_UNAVAILABLE`. Configurer au runtime :

| Variable                         | Usage / défaut                                                                  |
| -------------------------------- | ------------------------------------------------------------------------------- |
| `APP_AI_ENCRYPTION_KEY`          | Protection active des clés Mistral en base ; Base64 de 32 octets aléatoires     |
| `APP_AI_PREVIOUS_ENCRYPTION_KEY` | Ancienne protection, uniquement pendant une rotation                            |
| `APP_AI_BASE_URL`                | URL de base du fournisseur de transcription compatible OpenAI ; vide par défaut |
| `APP_AI_API_KEY`                 | Clé du fournisseur de transcription ; ne jamais la committer                    |
| `APP_AI_TRANSCRIPTION_MODEL`     | Modèle de transcription                                                         |
| `APP_AI_TIMEOUT_SECONDS`         | Délai fournisseur, 120 secondes                                                 |
| `APP_AI_POLICY_VERSION`          | Version du consentement exigée, `2026-01`                                       |
| `APP_WORKERS_ENABLED`            | Worker, calendrier et rétention, `true`                                         |
| `APP_WORKERS_POLL_MILLIS`        | Intervalle de prise de travaux, 1000 ms                                         |
| `APP_WORKERS_SCHEDULER_MILLIS`   | Intervalle calendrier, 30000 ms                                                 |
| `APP_WORKERS_RETENTION_MILLIS`   | Intervalle de purge, 3600000 ms                                                 |
| `APP_PUBLIC_BASE_URL`            | Origine publique du serveur, `http://localhost:8080`                            |

Activer `ai_allowed` dans l'espace, `ai_enabled` dans le compte et enregistrer
un consentement à la version courante (`ai_processing` ou `voice_processing`)
via `POST W/consents`. Les plafonds sont `ai_daily_token_budget` et
`voice_daily_seconds_budget`. Leur dépassement retourne `429 AI_BUDGET_EXCEEDED`
avec `Retry-After`. Le worker vérifie à nouveau les préconditions avant l'appel.

`APP_AI_MODEL` n'est plus utilisé. Les auto-configurations globales chat,
embedding, moderation et OCR du starter sont désactivées ; les modèles Mistral
sont construits explicitement avec le paramétrage du demandeur.

### Fichiers, export et limites connues

Déclarer un fichier, transférer son contenu brut à l'`upload_url` (relative,
token valable 5 minutes, session et CSRF requis), puis appeler `complete`.
Les contenus restent inaccessibles avant validation ; les téléchargements
utilisent `nosniff`, une CSP `sandbox` et `Content-Disposition`. Les fichiers
sont stockés en base, donc inclus dans la sauvegarde PostgreSQL.

- L'installation remplace OIDC/MFA par le compte paramétré ; les invitations
  sont refusées (`409 INVALID_STATE`), le dernier propriétaire est protégé.
  Il n'y a pas de RLS PostgreSQL ; l'isolation est contrôlée par les services.
- La validation synchrone de fichier vérifie le format/signature, **pas les
  virus**. Un antivirus et une recette de fichiers malveillants sont nécessaires
  avant une ouverture à des téléversements non fiables.
- La durée vocale n'est pas mesurée : le quota de secondes est estimé depuis
  la taille. La limite de 120 secondes n'est pas certifiée côté serveur.
- Les fichiers supprimés consomment le quota jusqu'à la purge ; pas de
  restauration de fichier. Un fichier référencé par un artefact ne se supprime
  pas directement (`409 FILE_IN_USE`). Fichier/export expiré : `410 EXPIRED`.
- La suppression de compte anonymise le compte et révoque les sessions ; celle
  d'espace supprime l'accès et les contenus de fichiers, puis la rétention
  intervient. Aucun canal de notification OIDC n'est disponible.
- L'export de compte inclut les données personnelles et les références aux
  contributions partagées, pas l'ensemble des données des autres espaces.
- La recherche est paginée par date, pas par score de pertinence ; les fusions
  de classements ne sont pas proposées. La restauration de corbeille retourne
  une confirmation ; les tâches restaurées restent désactivées.
- Les exécutions de tâche ont le type `task` (leur résultat porte le type métier) ;
  la génération de proposition utilise `note_improvement`. Les occurrences
  manquées sont conservées comme erreurs `OCCURRENCE_MISSED`. Les nouvelles
  tentatives sont explicites, jamais automatiques.

La rétention s'exécute périodiquement : corbeille 30 jours, propositions
expirées après 7 jours et purgées après 30 jours, exports/voix/téléversements
abandonnés 24 heures, exécutions 90 jours, notifications 30 jours, audit
180 jours, clés d'idempotence 24 heures et événements SSE 15 minutes.

Les objectifs de charge, la recette avec fournisseur IA réel et la conformité
multi-utilisateur ne sont pas certifiés par les tests locaux. L'export JSON
du client n'est pas une sauvegarde de la base.

## Construire et publier

```powershell
mvn -B -ntp verify
docker build -t assistant-api:local .
```

Les tests de persistance utilisent PostgreSQL via Testcontainers : Docker doit
être disponible. La suppression de la dépendance privée `fr.tiogars:core` est
respectée ; aucune authentification Maven GitHub Packages n'est nécessaire. Le
Dockerfile multi-stage compile depuis les sources et n'embarque qu'un JRE, le
JAR et un utilisateur non privilégié.

Pour tester le navigateur contre cette API et une base isolée, exécuter
`pnpm test:integration` depuis le dépôt web voisin. La commande construit
l’image depuis ces sources et couvre connexion/révocation, sauvegarde et
conflits, ressources privées, rappels/notifications et exports réellement
traités par le worker. Elle n’utilise ni compte de production ni clé fournisseur.

Le [workflow Docker](.github/workflows/docker-publish.yml) :

1. vérifie le projet et les tests PostgreSQL ;
2. construit les pull requests sans publication ni secret ;
3. publie après validation sur `main`, tag `v*` ou déclenchement manuel.

Image : `ghcr.io/tiogars/assistant-java-api`. Tags : `latest` sur la branche par
défaut, `sha-…` par commit et version pour les tags semver. Les actions sont
épinglées ; seul le job de publication possède `packages: write`. Le
`GITHUB_TOKEN` suffit ; aucun secret applicatif n'entre dans la compilation.
Autoriser GitHub Actions dans les paramètres du dépôt et vérifier les droits du
paquet GHCR.

Le workflow ne sera actif qu'après publication de ces fichiers sur GitHub. La
configuration locale ne publie pas automatiquement une image.

## Sauvegarde et sécurité d'exploitation

Avant une mise à jour, sauvegarder PostgreSQL avec `pg_dump` (procédure Compose
dans [`assistant-docker`](https://github.com/tiogars/assistant-docker)).
Conserver la sauvegarde chiffrée hors machine et tester sa restauration dans un
projet Compose isolé. Une sauvegarde contient des données privées : ne pas la
committer. Le schéma métier est migré par Flyway ; les anciennes tables utilisent
encore Hibernate `ddl-auto=update`. Ni l'un ni l'autre ne garantit un retour
automatique vers une ancienne version. Restaurer la sauvegarde si une évolution
du schéma est incompatible.

En production : HTTPS obligatoire, cookies sécurisés, secrets fournis au runtime
par un coffre, accès réseau restreint, sauvegardes et journaux protégés. Ne pas
exposer le port PostgreSQL ni utiliser le serveur de développement Vite comme
serveur de production.
