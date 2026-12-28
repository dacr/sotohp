# SOTOHP [![][sotohpImg]][sotohpLnk]

A software to easily and quickly manage, annotate and search a huge number of photos.

Why? Just because those past 123 years 😉 we have to deal with more than :
- **150,000 photos** 
- **2,300 family events**
- **240,000 faces**
- **310 identified persons**

My favorite features are, of course, the diaporama, but also **people face identification**, **location fix**, **AI captioning**,...

![](docs/screenshots/00-diaporama.png)

Once again this project has first started as just [a "small" script][photosc], first published on Dec 19, 2021!

## Principles

- The photo referential is always your photos directories as you organize them,
    - Continue to use your favorite file manager for that task,
    - Keep your directory tree unchanged
    - Add new directories and new files
    - Use, for convenience, such a pattern for your storage `2025/2025-10-11 event label/photo.jpg`
- Your photos directories are left unchanged, only read operations are done,
- Cache is used for pre-computed photos, miniatures, people's faces, detected objects, ...
- A database is used to manage all your added metadata such as description, keywords, fixed location, fixed dates,
  stars, ... and also to keep track of all people detected faces, detected objects, image classifications, ...

## Current status

- Released first as a docker application, [see below for more details](#docker-container-quick-start),
- comes with a [REST API](docs/sotohp-api-docs.json) and a **web user interface** providing:
    - fast visualization,
    - photos diaporama,
    - timeline mosaic browsing,
    - customizing locations, dates, keywords, descriptions, ...
    - people faces management and identification, 
    - managing events,
    - managing owners and storage directories,
    - synchronize originals from multiple storage directories,
    - ...
- ⚠️ keep in mind that this software is currently designed for use in **private home network**,
  do not expose it directly to the internet without configuring a secured reverse proxy, know
  what you do!
  - **Note:** Basic Role-Based Access Control (RBAC) via Keycloak is now supported but disabled by default. See `docs/SECURITY_PLAN.md`.
- automated face recognition, face and photo clustering are started on demand from the settings
  (or the CLI : `make run-face-inference`, `make run-face-features-clustering`, `make run-media-features-clustering`),
  see [FaceInference](modules/service/src/main/scala/fr/janalyse/sotohp/service/FaceInference.scala)
  and [FeaturesClustering](modules/service/src/main/scala/fr/janalyse/sotohp/service/FeaturesClustering.scala)

## User interfaces

Two web user interfaces, with behind the scene the same REST API :
- the **web app**, at `/app/` : for phones, tablets, desktops and big displays, by touch, mouse or keyboard.
  Add it to the home screen of a phone to use it as an application,
- the **classic interface**, at `/` : for desktop browsers, shown below.

### The viewer
![](docs/screenshots/10-viewer.png)

### The viewer with faces and names enabled
![](docs/screenshots/13-viewer-with-faces-and-names.png)

### The viewer editing capabilities
![](docs/screenshots/15-viewer-edit.png)

### The timeline mosaic
![](docs/screenshots/30-mosaic.png)

### The events management
![](docs/screenshots/40-events.png)

### The events editing capabilities
![](docs/screenshots/45-events-edit.png)

### Viewing photos on a zoomable world map
![](docs/screenshots/60-maps.png)

### The people management
![](docs/screenshots/63-persons.png)

### The people faces management
![](docs/screenshots/64-person-faces.png)

### The people faces validation
![](docs/screenshots/65-person-faces-validating.png)

### The people faces editing capabilities
![](docs/screenshots/66-person-face-edit.png)

### The settings
![](docs/screenshots/70-settings.png)

### The REST API
![](docs/screenshots/80-openapi.png)

### The dashboard when opensearch is enabled
![](docs/screenshots/99-dashboard.png)

## Configuration

User configuration is done through environment variables, the main ones are:

| variable                                   | description                                                     | default value           |
|--------------------------------------------|-----------------------------------------------------------------|-------------------------|
| `PHOTOS_CACHE_DIRECTORY`                   | Cache for optimized, miniatures, faces, ... images              | `.sotohp` (current dir) |
|                                            |                                                                 |                         |
| `PHOTOS_DATABASE_PATH`                     | Database storage directory ([LMDB][lmdb])                       | `.lmdb` (current dir)   |
|                                            |                                                                 |                         |
| `PHOTOS_FILE_SYSTEM_SEARCH_LOCK_DIRECTORY` | Media originals store prison location base                      | `/data/ALBUMS`          |
| `PHOTOS_FILE_SYSTEM_SEARCH_MAX_DEPTH`      | Media originals max search depth                                | `10`                    |
| `PHOTOS_FILE_SYSTEM_SEARCH_FOLLOW_LINKS`   | Media originals Search can follow symbolic links                | `false`                 |
|                                            |                                                                 |                         |
| `PHOTOS_ELASTIC_ENABLED`                   | Enable optional Elasticsearch/Opensearch search engine          | `true`                  |
| `PHOTOS_ELASTIC_URL`                       | Elasticsearch/Opensearch : Connection URL                       | `http://127.0.0.1:9200` |
| `PHOTOS_ELASTIC_URL_TRUST_SELF_SIGNED`     | Elasticsearch/Opensearch : Allowing self signed SSL certificate | `false`                 |
| `PHOTOS_ELASTIC_USERNAME`                  | Elasticsearch/Opensearch : username                             |                         |
| `PHOTOS_ELASTIC_PASSWORD`                  | Elasticsearch/Opensearch : password                             |                         |
|                                            |                                                                 |                         |
| `PHOTOS_LISTENING_PORT`                    | Web server and API listening port                               | `8080`                  |
|                                            |                                                                 |                         |
| `PHOTOS_WRITE_LOCK_ENABLED`                | Write operations locked by the PIN code                         | `true`                  |
| `PHOTOS_WRITE_TOKEN_TTL_HOURS`             | How long an unlock lasts                                        | `12`                    |
| `PHOTOS_WRITE_MAX_FAILURES`                | Wrong PIN codes in a row before unlocks are refused for a while | `5`                     |
| `PHOTOS_WRITE_LOCKOUT_MINUTES`             | How long unlocks are then refused                               | `15`                    |
| `PHOTOS_WRITE_ATTEMPTS_PER_MINUTE`         | PIN code attempts accepted in a minute, right or wrong          | `10`                    |
| `PHOTOS_WRITE_STATE_FILE`                  | PIN code (hashed) and key signing the unlocks                   | next to the database    |

## Write lock

Every write operation of the API (`POST`, `PUT`, `DELETE`, synchronizations included) is refused (`423 Locked`) until
the browser or the script is unlocked with the PIN code, for a fixed time, on top of the authentication when it is
enabled. Reading stays open.

- In the web interface, the 🔒 button of the header unlocks (🔓 until when, click to lock again), and a refused
  modification asks for the PIN code by itself, then is made again.
- `POST /api/unlock` with `{"pin": "..."}` gives the unlock : an HttpOnly cookie for browsers, and a `token` that
  scripts send back in the `X-Sotohp-Unlock` header. `POST /api/lock` ends it, `GET /api/lock` tells the current state.
- The PIN code is `0000` at first start : the *PIN code* section of the settings changes it (`PUT /api/lock/pin` with
  `{"current": "...", "next": "..."}`), and says so while it is still `0000`. It is kept hashed (PBKDF2-SHA256, salted)
  in `PHOTOS_WRITE_STATE_FILE`, with the key signing the unlocks. A change locks every other browser again.
- An unlock is signed (HMAC) with that key, given to one user and expires : nothing is kept between the requests.
  Deleting the state file brings `0000` back and locks every browser, for a forgotten PIN code.
- The attempts are limited : a wrong PIN code is answered after a second, at most 10 attempts are accepted in a minute,
  and 5 wrong ones in a row stop them all for 15 minutes.

## NixOS service

`nix build` gives the API with its web user interface, `nixosModules.default` runs it as a service :

```nix
imports = [ inputs.sotohp.nixosModules.default ];
services.sotohp = {
  enable = true;
  user = "me";                            # it reads the photos
  dataDirectory = "/var/lib/sotohp";      # lmdb/ (database) and cache/ (miniatures, normalized...)
  environment.PHOTOS_AUTH_ENABLED = "false";
  environmentFile = "/run/secrets/sotohp"; # PHOTOS_ELASTIC_PASSWORD, PHOTOS_ERAHS_TOKEN...
};
```

The libraries of the build are fetched once with a fixed hash : after a change of `build.mill`, `nix build .#deps`
prints the new `outputHash`, and after one of `package-lock.json`, `nix build .#ui` the new `npmDepsHash`, to set in
[flake.nix](flake.nix).

## Docker demo container quick start

```
docker run --rm -it -p 8888:8080 dacr/sotohp_demo:latest
```
And then visit http://localhost:8888/ for a preinitialized sotohp instance :  
![](docs/screenshots/sotohp-demo-container.png)

## Docker container start
[dacr/sotohp docker images information](https://hub.docker.com/r/dacr/sotohp)
```
docker run \
  -p 8888:8080 \
  -v "/my/path/to/my/albums:/data/ALBUMS" \
  -v "/where/to/keep/sotohp/data:/data/SOTOHP" \
  --name sotohp \
  dacr/sotohp:latest
```

[photosc]: https://gist.github.com/dacr/46718666ae96ebac300b27c80ed7bec3

[lmdb]: https://github.com/dacr/zio-lmdb

[sotohp]:    https://github.com/dacr/sotohp

[sotohpImg]: https://img.shields.io/maven-central/v/fr.janalyse/sotohp-model_3.svg

[sotohpLnk]: https://mvnrepository.com/artifact/fr.janalyse/sotohp-model
