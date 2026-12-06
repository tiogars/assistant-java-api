# Assistant Java API

Serveur Java 25 / Spring Boot 4 pour
[Assistant](https://github.com/tiogars/assistant-react-backend), avec stockage
PostgreSQL et accès limité au compte défini par l'exploitant.

[Dépôt](https://github.com/tiogars/assistant-java-api) ·
[Spécifications](https://docs.assistant.tiogars.fr/)

## Démarrer avec l'image GitHub

Prérequis : Docker Engine et Docker Compose v2. Aucune compilation Java locale
n'est nécessaire.

```powershell
Copy-Item .env.example .env
```

Renseigner dans `.env` :

| Variable                     | Usage                                                                    |
| ---------------------------- | ------------------------------------------------------------------------ |
| `APP_ADMIN_USERNAME`         | Identifiant unique autorisé                                              |
| `APP_ADMIN_PASSWORD`         | Mot de passe fort, propre à cette application                            |
| `POSTGRES_PASSWORD`          | Mot de passe distinct pour PostgreSQL                                    |
| `APP_JWT_SECRET`             | Secret aléatoire d'au moins 32 octets pour curseurs, liens et routes historiques |
| `ASSISTANT_API_IMAGE`        | Image GHCR ; préférer un tag `sha-…` ou un digest pour figer une version |
| `APP_SECURITY_SECURE_COOKIE` | `false` uniquement pour HTTP local ; `true` derrière HTTPS               |
| `APP_CORS_ALLOWED_ORIGINS`   | Origines exactes autorisées ; jamais `*`                                 |

Pour générer un secret, sans le placer dans l'historique du terminal :

```powershell
[Convert]::ToBase64String([System.Security.Cryptography.RandomNumberGenerator]::GetBytes(48))
```

Le fichier `.env` est ignoré par Git et exclu de l'image. Ne pas partager ses
valeurs. Il n'existe pas de compte ni de mot de passe implicite.

Si le paquet GHCR est privé, authentifier Docker avec un jeton disposant de
`read:packages`, conservé par votre gestionnaire de secrets :

```powershell
$env:GHCR_TOKEN | docker login ghcr.io -u VOTRE_IDENTIFIANT --password-stdin
docker compose pull
docker compose up -d
docker compose ps
curl.exe --fail http://127.0.0.1:8080/actuator/health
```

Le service API est lié à l'interface locale, pas au réseau public. PostgreSQL
n'expose aucun port hôte. Le volume `postgres-data` conserve les informations
entre redémarrages ; `docker compose down` ne l'efface pas. **Ne pas utiliser
`docker compose down -v` pour une mise à jour.**

```powershell
docker compose logs --tail 100 api
docker compose pull api
docker compose up -d api
docker compose down
```

Un changement de `POSTGRES_PASSWORD` dans `.env` ne modifie pas le mot de passe
d'une base déjà initialisée : effectuer sa rotation dans PostgreSQL, puis
recréer l'API avec la nouvelle valeur.

## Brancher l'interface

L'image API n'embarque pas l'interface React. Dans le dépôt
[`assistant-react-backend`](https://github.com/tiogars/assistant-react-backend),
activer le mode connecté et le proxy local :

```powershell
$env:VITE_API_BASE_URL = '/api/v1'
pnpm dev
```

Ouvrir `http://localhost:5173/assistant-react-backend/`. Le mode connecté exige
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

Le contrat historique `GET/PUT /api/v1/assistant/state` est conservé pour l'UX
actuelle, avec session, CSRF et verrouillage par version globale. **Il reste
distinct des ressources relationnelles** : ce n'est ni un pont de migration ni
une synchronisation automatique entre les deux modèles. Le client actuel
n'expose donc pas encore tous les parcours de la nouvelle API.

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
   Les anciens messages préparés ne sont jamais importés ni envoyés automatiquement.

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

Avant une mise à jour, sauvegarder PostgreSQL avec `pg_dump` vers un fichier
binaire du conteneur, puis le copier, pour éviter toute altération par les
redirections texte PowerShell :

```powershell
docker compose exec -T postgres sh -c 'pg_dump -U "$POSTGRES_USER" -d "$POSTGRES_DB" -Fc -f /tmp/assistant.dump'
docker compose cp postgres:/tmp/assistant.dump .\assistant.dump
docker compose exec -T postgres rm /tmp/assistant.dump
```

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
