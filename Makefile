all: test

run: run-api

run-api: ui
	mill --no-server user-interfaces.api.run --fork-args "-Xms512m -Xmx4g"

openapi-spec:
	mill --no-server user-interfaces.api.run --just-generate-openapi-specs docs/sotohp-api-docs.json

run-face-inference:
	mill --no-server user-interfaces.cli.runMain fr.janalyse.sotohp.cli.FaceInference --fork-args "-Xms512m -Xmx4g" $(ARGS)

run-face-inference-evaluate:
	mill --no-server user-interfaces.cli.runMain fr.janalyse.sotohp.cli.FaceInferenceEvaluate --fork-args "-Xms512m -Xmx4g" $(ARGS)

# Would the faces lacking a vector be worth embedding anyway, aligned on their box by fltmia's landmark model
# (fallback_box) ? Face inference on the fallback vectors of identified and unidentified faces, nothing stored.
run-face-fallback-evaluate:
	mill --no-server user-interfaces.cli.runMain fr.janalyse.sotohp.cli.FaceFallbackEvaluate $(ARGS)

run-face-fix:
	mill user-interfaces.cli.runMain fr.janalyse.sotohp.cli.FacesFix

# Clear the inference leftovers (inferred person/confidence/timestamp/ignore) of faces identified by a human.
run-face-inferred-fields-fix:
	mill --no-server user-interfaces.cli.runMain fr.janalyse.sotohp.cli.FaceInferredFieldsFix

run-stats:
	mill --no-server user-interfaces.cli.runMain fr.janalyse.sotohp.cli.Statistics

# One-shot backfill of the whole-image feature vectors (embeddings) used for similar-photo search.
# Fills in the missing whole-image feature vectors. ARGS="--force" recomputes the stored ones too,
# ARGS="--rotated-only" restricts the pass to photos the user rotated by hand; combined
# (ARGS="--force --rotated-only") they repair vectors computed before the embedding honoured the
# effective rotation. Rebuild the clusters afterwards - they derive from these vectors.
run-compute-media-features:
	mill --no-server user-interfaces.cli.runMain fr.janalyse.sotohp.cli.ComputeMediaFeatures $(ARGS)

# (Re)build the clusters of visually similar photos. Pass e.g. ARGS="--radius=0.07 --minPts=3", or
# ARGS="--radii=0.04,0.06,0.08,0.1" to compare radii (after a change of model) without storing anything.
run-media-features-clustering:
	mill --no-server user-interfaces.cli.runMain fr.janalyse.sotohp.cli.MediaFeaturesClustering $(ARGS)

# Face embeddings with a dedicated face recognition model served by LocalAI (ArcFace, aligned on the
# face landmarks server side) instead of the historical in-process model. Needs a LocalAI server
# with a face model installed, and PHOTOS_FACE_FEATURES_ENGINE=localai (see reference.conf,
# sotohp.processors.face-features). Vectors are tagged with the model that computed them and never
# compared across models, so after switching, in this order:
#   make run-face-embedding-drift        compare both engines on your own faces (read-only)
#   make run-face-inference-evaluate     BEFORE the backfill, with the old engine: the baseline
#   make run-compute-face-features       re-embed every face (resumable, stop/relaunch at will)
#   make run-face-inference-evaluate     retune: ARGS="--max-distance=0.5 --margin=0.08 ..."
#   make run-face-inference              with the retuned values (same ARGS)
#   make run-face-features-clustering    ARGS="--radius=..."
# Stop the API server first: these write to the same LMDB environment (the drift one excepted).
# run-compute-face-features ARGS: --force, --missing, --dry-run, --since=YYYY[-MM-DD], --limit=N, --parallelism=N
run-compute-face-features:
	mill --no-server user-interfaces.cli.runMain fr.janalyse.sotohp.cli.ComputeFaceFeatures $(ARGS)

# Robustness of the face engines to head roll, sideways/upside-down photos and low resolution, on a
# sample of confirmed faces. ARGS="--engines=fltmia --persons=40 --faces-per-person=4"
run-face-embedding-drift:
	mill --no-server user-interfaces.cli.runMain fr.janalyse.sotohp.cli.FaceEmbeddingDrift $(ARGS)

# (Re)build the clusters of visually similar faces. Pass e.g. ARGS="--radius=0.27 --minPts=3" (default radius
# comes from the model's FaceMatchingProfile). ARGS="--radii=0.24,0.27,0.30" compares radii without storing
# anything, scoring purity and cohesion against the confirmed faces.
run-face-features-clustering:
	mill --no-server user-interfaces.cli.runMain fr.janalyse.sotohp.cli.FaceFeaturesClustering $(ARGS)

# Backfill image-to-text captions ("auto descriptions").    Needs `ollama serve` + a vision model
# (`ollama pull qwen3-vl:2b-instruct`) and sotohp.processors.captioner.enabled=true.
# A vision model costs seconds per photo, so the whole collection is a multi-day run - use the
# selection flags for an affordable first pass. Photos are visited oldest first.
# Stopping and relaunching is cheap: by default a photo the model has already been run on is
# skipped outright, caption or not, with no GPU time and no search-engine write.
#   (no flag)             only photos the model has never seen
#   ARGS="--retry"        those, plus the ones it saw and got nothing usable from - use after
#                         fixing a bad model or prompt; keeps the captions that already worked
#   ARGS="--recompute-before=TS"  those, plus every photo captioned before TS (successful or not) -
#                         use after switching model/prompt to redo everything from before the
#                         change and leave what you've done since alone. TS is a full ISO-8601
#                         offset date-time; a value copied straight from these logs works as-is
#                         (e.g. "2026-09-12T19:04:24.825477913+02:00", or "+02" with no minutes)
#   ARGS="--force"        every selected photo, overwriting captions that already succeeded
#   ARGS="--starred"      starred photos only
#   ARGS="--since=2020"   taken on/after that date (YYYY or YYYY-MM-DD)
#   ARGS="--limit=5000"   stop after N photos actually captioned (skipped ones do not count)
#   ARGS="--no-index"     leave the search engine alone (needs a later run-search-reindex)
# Each newly captioned photo is re-published to Elasticsearch as it goes, so the index stays in step
# with a multi-day run - no run-search-reindex needed afterwards unless --no-index was used.
run-compute-captions:
	mill --no-server user-interfaces.cli.runMain fr.janalyse.sotohp.cli.ComputeCaptions $(ARGS)

# One-shot backfill of the textual place (town/region/country) deduced from each photo's GPS point
# by offline reverse-geocoding. The GeoNames dump is downloaded automatically on first start. ARGS="--force"
# recomputes stored deductions too. Run 'make run-search-reindex' afterwards to make places searchable.
run-compute-places:
	mill --no-server user-interfaces.cli.runMain fr.janalyse.sotohp.cli.ComputePlaces $(ARGS)

run-gps-fix:
	mill --no-server user-interfaces.cli.runMain fr.janalyse.sotohp.cli.GpsLocationFix

# Refreshes the locations deduced (for photos without GPS) from a GPS reading since corrected by a
# user-defined location (wrong fix). Dry-run unless ARGS="--fix".
run-compute-locations:
	mill --no-server user-interfaces.cli.runMain fr.janalyse.sotohp.cli.ComputeLocations $(ARGS)

# Checks user-rotated photos for face data computed against the wrong rotation: boxes stuck on the
# pre-rotation frame (needs the detector, slow) and crops cut at a different rotation than the box
# they belong to (pure arithmetic on the JPEG header, instant).
# Report-only by default. ARGS="--fix" applies the repairs, ARGS="--crops-only" skips the slow box
# stage, and they combine: ARGS="--crops-only --fix".
# Stop the API server before running with --fix: both processes open the same LMDB environment, and
# writing from here while it serves is asking for trouble.
run-face-orientation-audit:
	mill --no-server user-interfaces.cli.runMain fr.janalyse.sotohp.cli.FaceOrientationAudit $(ARGS)

run-reindex:
	mill --no-server user-interfaces.cli.runMain fr.janalyse.sotohp.cli.Reindex

# Re-publish every media to Elasticsearch. Needed after a SaoMedia schema change or a bulk
# enrichment backfill (e.g. after run-compute-places). 'run-reindex' rebuilds LMDB indexes only.
run-search-reindex:
	mill --no-server user-interfaces.cli.runMain fr.janalyse.sotohp.cli.SearchReindex

run-google-photos-sync:
	mill --no-server user-interfaces.cli.runMain fr.janalyse.sotohp.cli.GooglePhotosSync

run-google-photos-sync-test:
	mill --no-server user-interfaces.cli.runMain fr.janalyse.sotohp.cli.GooglePhotosSync --portfolio="Photos de rue" --execute

run-portfolio-video:
	mill --no-server user-interfaces.cli.runMain fr.janalyse.sotohp.cli.PortfolioVideoGenerator

run-portfolio-video-test:
	mill --no-server user-interfaces.cli.runMain fr.janalyse.sotohp.cli.PortfolioVideoGenerator --portfolio="Photos de rue" --output=/tmp/sotohp-videos

check-updates:
	mill mill.javalib.Dependency/showUpdates

bsp-install:
	mill --bsp-install

api-jar:
	mill -i user-interfaces.api.jar

api-universal-stage:
	mill -i user-interfaces.api.universalStage

test: ui
	(cd $(WEB_APP_SRC) && npm test)
	export PHOTOS_ELASTIC_ENABLED=false && \
	  export PHOTOS_FILE_SYSTEM_SEARCH_LOCK_DIRECTORY="" && \
      mill __.test

docker-build: ui api-universal-stage
	nix-build docker.nix
	docker load < result
	docker tag sotohp:latest dacr/sotohp:$$(mill show user-interfaces.api.publishVersion 2>/dev/null | tr -d '"' | tr "-" "_")
	docker tag sotohp:latest dacr/sotohp:latest

docker-demo-build: ui api-universal-stage
	nix-build docker_demo.nix
	docker load < result
	docker tag sotohp_demo:latest dacr/sotohp_demo:$$(mill show user-interfaces.api.publishVersion 2>/dev/null | tr -d '"' | tr "-" "_")
	docker tag sotohp_demo:latest dacr/sotohp_demo:latest

docker-push: docker-build
	docker push -a dacr/sotohp

docker-demo-push: docker-demo-build
	docker push -a dacr/sotohp_demo

docker-run-demo: docker-demo-build
	docker run --rm -it -p 8888:8080 --name sotohp_demo dacr/sotohp_demo:latest


docker-run-demo-maker: docker-build
	docker run --rm -it -p 8888:8080 -v "${PWD}/demo/ALBUMS:/data/ALBUMS" --name sotohp dacr/sotohp:latest

docker-run-demo-maker-update: docker-build
	docker run --rm -it -p 8888:8080 \
		-v "${PWD}/demo/ALBUMS:/data/ALBUMS" \
		-v "${PWD}/demo/SOTOHP:/data/SOTOHP" \
		--name sotohp \
		dacr/sotohp:latest

keycloak-local:
	docker compose up -d keycloak


# -----------------------------------------------------------------------------
# Publishing helpers
# -----------------------------------------------------------------------------

publish: ui
	@echo "[Sonatype] Uploading bundle and releasing via Central Portal"
	mill mill.javalib.SonatypeCentralPublishModule/

# -----------------------------------------------------------------------------
# Frontend UI build
# Two interfaces, built/copied into frontend-user-interface-dist which is served by the API :
#   web-app                  the one for every device, from phones to big displays, at the root path /
#   frontend-user-interface  the classic one, for desktop browsers, at /old/
# -----------------------------------------------------------------------------

UI_SRC := frontend-user-interface
WEB_APP_SRC := web-app
UI_DIST := frontend-user-interface-dist

.PHONY: ui ui-classic ui-web-app ui-openapi ui-clean

ui: ui-classic ui-web-app
	@echo "[UI] Done. Serve at http://127.0.0.1:8080/ and http://127.0.0.1:8080/old/ (after 'make api')"

# The UI is a Next.js app (static export, output: 'export' — see next.config.ts): `npm run build`
# regenerates lib/api-types.ts from the OpenAPI spec (prebuild hook) and emits plain HTML/JS/CSS
# into $(UI_SRC)/out, which is then copied verbatim into $(UI_DIST)/old for the API to serve.
ui-classic: ui-openapi
	@echo "[UI] Building Next.js static export"
	(cd $(UI_SRC) && npm ci --silent || npm install --silent)
	(cd $(UI_SRC) && npm run build)
	@echo "[UI] Copying into $(UI_DIST)/old"
	rm -rf $(UI_DIST)/old
	mkdir -p $(UI_DIST)
	cp -r $(UI_SRC)/out $(UI_DIST)/old

# The web app (Vite, see web-app/vite.config.ts), `npm run build` generates its API types too.
ui-web-app: ui-openapi
	@echo "[UI] Building the web app"
	(cd $(WEB_APP_SRC) && npm ci --silent || npm install --silent)
	(cd $(WEB_APP_SRC) && npm run build)
	@echo "[UI] Copying into $(UI_DIST)"
	mkdir -p $(UI_DIST)
	find $(UI_DIST) -mindepth 1 -maxdepth 1 ! -name old -exec rm -rf {} +
	cp -r $(WEB_APP_SRC)/dist/. $(UI_DIST)/

ui-openapi: openapi-spec
	@echo "[UI] OpenAPI spec generated (docs/sotohp-api-docs.json)"

ui-clean:
	rm -rf $(UI_DIST) $(UI_SRC)/out $(UI_SRC)/.next $(WEB_APP_SRC)/dist

